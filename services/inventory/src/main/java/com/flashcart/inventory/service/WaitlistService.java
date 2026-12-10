package com.flashcart.inventory.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.flashcart.common.error.BadRequestException;
import com.flashcart.common.error.ConflictException;
import com.flashcart.common.error.ResourceNotFoundException;
import com.flashcart.common.error.UnauthenticatedException;
import com.flashcart.common.event.EventMetadata;
import com.flashcart.common.event.EventPublisher;
import com.flashcart.common.event.Topics;
import com.flashcart.common.event.message.BackInStock;
import com.flashcart.inventory.domain.Reservation;
import com.flashcart.inventory.domain.ReservationLine;
import com.flashcart.inventory.domain.ReservationStatus;
import com.flashcart.inventory.domain.StockItem;
import com.flashcart.inventory.domain.WaitlistEntry;
import com.flashcart.inventory.domain.WaitlistStatus;
import com.flashcart.inventory.repository.ReservationRepository;
import com.flashcart.inventory.repository.StockItemRepository;
import com.flashcart.inventory.repository.WaitlistRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The queue for sold-out SKUs. See ADR 0044.
 *
 * <h2>Who is told</h2>
 *
 * When {@code n} units of a SKU become available, the {@code n} oldest waiters are told, and nobody
 * else. Not everybody: telling five hundred people about three units rewards whoever checks out
 * fastest, which is the opposite of what queueing for something means. Each waiter is told at most
 * once, and a waiter who was told and missed the unit joins again at the back.
 *
 * <h2>Being told means a unit is held</h2>
 *
 * Each shopper told also gets one unit reserved in their name for {@code holdTtl}, as a reservation
 * keyed {@code waitlist:<entry id>}. Their own checkout for the SKU adopts it in
 * {@link ReservationService} instead of taking fresh stock, so the order service never has to know it
 * exists. Unused, it expires like any hold, the units come back through the ledger, and the next
 * waiter is told and held for in turn. See ADR 0045.
 *
 * <h2>A hold's clock starts when its shopper can know</h2>
 *
 * Telling a thousand waiters, and holding a unit for each, is one transaction, and it takes seconds.
 * Nobody can see their hold until it commits, so a clock started at the claim would spend those seconds
 * before anyone could use them -- most for whoever the delivery was largest for. Each hold is written
 * running from the claim, then restarted as the transaction's last act, just before it commits. The
 * notice still says the earlier time: the hold lasts at least as long as the email promises, never less.
 * See ADR 0083.
 *
 * <h2>Where it is triggered from</h2>
 *
 * {@link MovementRecorder}, the one place every quantity change already goes through. Units come back
 * five ways -- received, adjusted up, a hold released, a hold expired, a sale returned -- and hooking
 * each would leave the sixth, whenever it is written, telling nobody. The ledger entry's own deltas say
 * how many units became available, and the claim runs in the transaction that freed them.
 */
@Service
public class WaitlistService {

	private static final Logger log = LoggerFactory.getLogger(WaitlistService.class);

	/** Marks a reservation as a waitlist hold: owned by no order, and adoptable by its customer's. */
	public static final String HOLD_KEY_PREFIX = "waitlist:";

	/** Holds restarted per statement, well inside Postgres's limit on bind parameters. */
	private static final int RESTART_CHUNK = 1_000;

	public static String holdKey(UUID entryId) {
		return HOLD_KEY_PREFIX + entryId;
	}

	public static boolean isHold(String reservationKey) {
		return reservationKey != null && reservationKey.startsWith(HOLD_KEY_PREFIX);
	}

	private final WaitlistRepository waitlist;
	private final StockItemRepository stockItems;
	private final ReservationRepository reservations;
	private final MovementRecorder movements;
	private final EventPublisher events;
	private final Clock clock;
	private final Duration holdTtl;
	private final ClosedAccounts closedAccounts;
	private final TransactionTemplate fresh;
	private final Counter notified;

	/**
	 * @param movements {@code @Lazy}, because the dependency runs both ways: the recorder calls this
	 *                  service when units come back, and a hold made here is itself a movement the
	 *                  recorder writes. The proxy resolves on first use, long after both exist.
	 */
	public WaitlistService(WaitlistRepository waitlist, StockItemRepository stockItems,
			ReservationRepository reservations, @Lazy MovementRecorder movements, EventPublisher events,
			Clock clock, @Value("${flashcart.inventory.waitlist.hold-ttl:PT10M}") Duration holdTtl,
			PlatformTransactionManager transactionManager, MeterRegistry meters, ClosedAccounts closedAccounts) {
		this.closedAccounts = closedAccounts;
		this.waitlist = waitlist;
		this.stockItems = stockItems;
		this.reservations = reservations;
		this.movements = movements;
		this.events = events;
		this.clock = clock;
		this.holdTtl = holdTtl;
		this.fresh = new TransactionTemplate(transactionManager);
		this.notified = Counter.builder("flashcart.inventory.waitlist.notified")
				.description("Shoppers told a SKU they were waiting for is available again")
				.register(meters);
	}

	/**
	 * A place in a queue: how many are ahead while it is waiting, and until when a unit is held for it
	 * once it has been told -- null when there is no live hold.
	 */
	public record Place(WaitlistEntry entry, Long ahead, boolean created, Instant heldUntil) {

		public Place(WaitlistEntry entry, Long ahead, boolean created) {
			this(entry, ahead, created, null);
		}
	}

	/**
	 * Join the queue for a sold-out SKU. Idempotent: joining again while waiting returns the same place.
	 *
	 * @throws ResourceNotFoundException when the SKU is not stocked at all
	 * @throws ConflictException         {@code IN_STOCK} when there are units to buy right now. Joining
	 *                                   would put the shopper behind a notice that already happened, so
	 *                                   they would wait for the next one instead of buying this one
	 * @throws UnauthenticatedException  for an account its holder has closed, whose token is still valid
	 *                                   until it expires (ADR 0054)
	 */
	public Place join(String customerId, String sku) {
		if (closedAccounts.isClosed(customerId)) {
			throw closed();
		}
		String normalized = normalise(sku);
		StockItem item = stockItems.findBySku(normalized)
				.orElseThrow(() -> ResourceNotFoundException.of("Stock for SKU", normalized));
		if (item.available() > 0) {
			throw new ConflictException("IN_STOCK",
					"%s has %d available now; there is nothing to wait for".formatted(normalized, item.available()));
		}

		WaitlistEntry existing = waitlist.findBySkuAndCustomerIdAndStatus(normalized, customerId,
				WaitlistStatus.WAITING).orElse(null);
		if (existing != null) {
			return new Place(existing, waitlist.countAhead(normalized, existing.getCreatedAt(), existing.getId()),
					false);
		}

		try {
			WaitlistEntry entry = fresh.execute(status -> {
				// Checked again under the customer's lock, which the closure also takes: the check above
				// cannot see a closure still in flight, and a place inserted after it had cancelled this
				// customer's places would never be cleaned up.
				closedAccounts.lock(customerId);
				if (closedAccounts.isClosed(customerId)) {
					throw closed();
				}
				return waitlist.saveAndFlush(new WaitlistEntry(UUID.randomUUID(), normalized, customerId, clock.instant()));
			});
			return new Place(entry, waitlist.countAhead(normalized, entry.getCreatedAt(), entry.getId()), true);
		}
		catch (DataIntegrityViolationException ex) {
			// Two joins from the same shopper at once; the unique index let exactly one through.
			WaitlistEntry winner = waitlist.findBySkuAndCustomerIdAndStatus(normalized, customerId,
					WaitlistStatus.WAITING).orElseThrow(() -> ex);
			return new Place(winner, waitlist.countAhead(normalized, winner.getCreatedAt(), winner.getId()), false);
		}
	}

	private static UnauthenticatedException closed() {
		return new UnauthenticatedException("This account has been closed");
	}

	/** Every queue this shopper has joined, newest first, with a position for the ones still waiting. */
	@Transactional(readOnly = true)
	public List<Place> mine(String customerId) {
		Instant now = clock.instant();
		return waitlist.findByCustomerIdOrderByCreatedAtDesc(customerId).stream()
				.map(entry -> switch (entry.getStatus()) {
					case WAITING -> new Place(entry,
							waitlist.countAhead(entry.getSku(), entry.getCreatedAt(), entry.getId()), false);
					case NOTIFIED -> new Place(entry, null, false, liveHoldUntil(entry, now));
					case CANCELLED -> new Place(entry, null, false);
				})
				.toList();
	}

	private Instant liveHoldUntil(WaitlistEntry entry, Instant now) {
		return reservations.findByReservationKey(holdKey(entry.getId()))
				.filter(hold -> hold.getStatus() == ReservationStatus.HELD && hold.getExpiresAt().isAfter(now))
				.map(Reservation::getExpiresAt)
				.orElse(null);
	}

	/**
	 * Leave a queue. Leaving twice is harmless; leaving after being told is refused, because the
	 * notice has already happened and cannot be taken back.
	 *
	 * @throws ResourceNotFoundException for an entry that does not exist <em>or belongs to somebody
	 *                                   else</em> -- the same answer for both, so entry ids cannot be
	 *                                   probed for other shoppers' queues
	 */
	@Transactional
	public WaitlistEntry leave(String customerId, UUID entryId) {
		WaitlistEntry entry = waitlist.findById(entryId)
				.filter(found -> found.getCustomerId().equals(customerId))
				.orElseThrow(() -> ResourceNotFoundException.of("Waitlist entry", entryId));
		switch (entry.getStatus()) {
			case WAITING -> entry.cancel(clock.instant());
			case CANCELLED -> { }
			case NOTIFIED -> throw new ConflictException("ALREADY_NOTIFIED",
					"This place in the queue was already told the SKU is back");
		}
		return entry;
	}

	/**
	 * {@code quantity} units of {@code sku} just became available: tell that many of the oldest waiters.
	 *
	 * <p>Joins the caller's transaction on purpose, and must have one. The notice, the stock change
	 * that caused it and the outbox row that announces it commit together or not at all -- a released
	 * hold that rolls back must not leave somebody told about units that never came back.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int unitsAvailable(String sku, int quantity) {
		if (quantity <= 0) {
			return 0;
		}
		Instant at = clock.instant();
		List<WaitlistEntry> told = waitlist.claimOldest(sku, quantity, at).stream()
				// RETURNING promises no order; the queue order is the one worth logging and publishing in.
				.sorted(Comparator.comparing(WaitlistEntry::getCreatedAt).thenComparing(WaitlistEntry::getId))
				.toList();
		// The units for every shopper told are taken in one statement, not one each: the stock row is
		// locked until this transaction commits, so every update saved here is time a buyer of the SKU
		// is not waiting. If they cannot all be taken at once, each is tried alone, as before.
		boolean takenTogether = !told.isEmpty() && stockItems.tryReserve(sku, told.size()) == 1;
		List<UUID> holds = new ArrayList<>(told.size());
		for (WaitlistEntry entry : told) {
			Reservation hold = takenTogether ? hold(entry, at) : holdFor(entry, at);
			Instant heldUntil = hold == null ? null : hold.getExpiresAt();
			if (hold != null) {
				holds.add(hold.getId());
			}
			events.publish(Topics.INVENTORY_EVENTS, new BackInStock(
					EventMetadata.of(BackInStock.TYPE, entry.getId()),
					entry.getId().toString(), entry.getSku(), entry.getCustomerId(), at, heldUntil));
		}
		if (!told.isEmpty()) {
			notified.increment(told.size());
			log.info("{} unit(s) of {} available again; told {} waiting shopper(s)", quantity, sku, told.size());
		}
		startClocksAtCommit(sku, holds, at);
		return told.size();
	}

	/**
	 * As the transaction that made these holds is about to commit -- the moment before their shoppers can
	 * first see them -- give each its full {@code holdTtl} from then.
	 *
	 * <p>Before the commit, in the same transaction, and not after it in one of its own. These rows are
	 * still this transaction's alone, so restarting them locks nothing anybody else is waiting for. A
	 * restart after the commit locked every hold just as their shoppers began checking out, and checkout
	 * skips a locked hold rather than wait for it: 174 of 1,000 lost their unit that way. See ADR 0083.
	 */
	private void startClocksAtCommit(String sku, List<UUID> holds, Instant claimedAt) {
		if (holds.isEmpty()) {
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void beforeCommit(boolean readOnly) {
				Instant committing = clock.instant();
				int restarted = 0;
				for (int from = 0; from < holds.size(); from += RESTART_CHUNK) {
					restarted += reservations.holdUntil(holds.subList(from, Math.min(from + RESTART_CHUNK,
							holds.size())), committing.plus(holdTtl));
				}
				log.info("Restarted {} of {} hold(s) on {} at the commit, {} ms after the claim", restarted,
						holds.size(), sku, Duration.between(claimedAt, committing).toMillis());
			}
		});
	}

	/**
	 * Reserve one unit for the shopper just told, as a reservation their checkout can adopt.
	 *
	 * <p>It should always succeed: this runs in the transaction that just made at least as many units
	 * available as shoppers are being told, and that transaction holds the stock row, so nobody else can
	 * have taken them in between. If it ever does not, the shopper is still told -- without a hold -- and
	 * the stock change that caused it is not rolled back, because refusing a warehouse delivery over a
	 * courtesy hold would be the wrong way round.
	 *
	 * @return the hold, or null if no unit could be held
	 */
	private Reservation holdFor(WaitlistEntry entry, Instant at) {
		if (stockItems.tryReserve(entry.getSku(), 1) == 0) {
			log.warn("Told {} that {} is back but could not hold a unit for them", entry.getCustomerId(),
					entry.getSku());
			return null;
		}
		return hold(entry, at);
	}

	/** The hold itself, for a unit already taken out of available stock. */
	private Reservation hold(WaitlistEntry entry, Instant at) {
		Instant until = at.plus(holdTtl);
		Reservation hold = new Reservation(UUID.randomUUID(), holdKey(entry.getId()), entry.getCustomerId(),
				null, until);
		hold.addLine(new ReservationLine(UUID.randomUUID(), entry.getSku(), 1));
		reservations.save(hold);
		movements.reserved(entry.getSku(), 1, hold.getId(), null);
		return hold;
	}

	private static String normalise(String sku) {
		if (sku == null || sku.isBlank()) {
			throw new BadRequestException("SKU must not be blank");
		}
		return sku.trim().toUpperCase(Locale.ROOT);
	}
}
