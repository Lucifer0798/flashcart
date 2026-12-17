# 0083 — The clock starts when you can see it

**Status:** Accepted · **Date:** 2026-12-10 · **Phase:** post-roadmap · **Closes a gap named in [ADR 0078](0078-the-queue-decides-who-gets-it.md)** · **Corrected by [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md)**

## Context

When a sold-out SKU comes back, the oldest waiters are told and each gets one unit held for ten minutes
([ADR 0045](0045-told-means-yours.md)). All of it happens in the transaction that brought the units back: the queue
is claimed, the units taken, the holds written and the notices put in the outbox, together or not at all.

Each hold's clock started at the claim, at the start of that transaction. Nobody can see a hold until the transaction
commits, though. Their place in the queue still says waiting, and the notice is still unsent. So every second the
transaction took came off every hold, before anyone could use it.

[ADR 0078](0078-the-queue-decides-who-gets-it.md) left this open. At 3,000 waiters and 1,000 units, nobody was told
until at least 27 seconds after the restock. With a one-minute hold, 94 shoppers who came back lost their unit to it.

Timed against the test database on this machine, a delivery that tells 1,000 waiters took between 6 and 20 seconds
on `main`, depending on what else the machine was doing.

## Decision

**A hold runs its full time from the moment the transaction that made it commits.**

The hold is still written with the claim's clock, so it is never without an expiry. Then, as the transaction's last
act before it commits, a synchronization in `WaitlistService` gives every hold it made `holdTtl` from then.
`ReservationRepository.holdUntil` does it. The update only ever lengthens a hold, and only one that is still `HELD`.
What is left between the restart and the commit is the commit itself.

**The notice keeps the earlier time.** `BackInStock.heldUntil` is written into the outbox earlier in the
transaction, before the restart. So the email says the claim's time, and the hold outlasts it by the seconds the
transaction took. A promise kept with time to spare is the right way round. The shopper's own view of the queue,
`GET /waitlist/mine`, reads the hold itself and shows the time they actually have.

### The first attempt locked shoppers out of their own holds

The first version restarted the clocks just *after* the commit, in a transaction of its own. The integration tests
passed, and the hold's clock was right. The live run below found what they could not: that second transaction locked
every hold it had just made, at the very moment their shoppers saw they had been told and came to check out. Checkout
finds a shopper's hold with `for update skip locked` ([ADR 0045](0045-told-means-yours.md)), so it does not wait for
a locked hold, it passes it by. It found nothing else free, and the order was cancelled. 174 of the 1,000 shoppers
who came back lost their unit that way, against none on `main`.

Before the commit, the rows are the transaction's own and nobody else can see them, so the restart locks nothing
anyone is waiting for. It is also all or nothing with the delivery, so there is no moment after the commit when a
hold shows the shorter time. `WaitlistIT` now reads the hold from another connection at the first moment the
delivery is visible, before anything it arranged for afterwards has run, and requires the final expiry already.
Moving the restart back after the commit fails it.

**And the transaction is shorter.** The units for everyone told are now taken from stock in one statement, not one
statement per shopper. The stock row is locked until the transaction commits, so every buyer of that SKU waits
behind a large delivery. If the units cannot all be taken at once, which should never happen, each is tried alone as
before. Timed the same way:

| waiters told | 250 | 500 | 1,000 |
|---|---|---|---|
| receive took, before | 1.3–3.9 s | 3.1–6.1 s | 6.2–6.8 s |
| receive took, after, restart included | 0.6–0.8 s | 1.3–1.4 s | 2.3–3.3 s |

Each column is two deliveries, before and after timed back to back on the same machine.

That shortens the wait. The restart is what makes the wait no longer matter.

### Why not start the clock when the email is sent

That is when most shoppers learn of it. But the email is another service's work and has its own rate
([ADR 0078](0078-the-queue-decides-who-gets-it.md)). A hold waiting on a reply from the user service would never
lapse if the reply never came. The commit is the first moment a shopper can see the hold, and inventory knows it
without asking anyone.

## Verified

- **`WaitlistIT`, two new tests.**
  - A delivery that takes 1.5 s to commit leaves its hold running `holdTtl` from the commit. Another connection
    reading the hold at the first moment the delivery is visible already sees that expiry. The outbox's
    `heldUntil` is at least 1.5 s earlier, and `GET /waitlist/mine` shows the real one.
  - `holdUntil` never shortens a hold and never touches one that has lapsed.
- **Mutation testing, 8 mutants, 7 killed.**
  - Killed: no restart; restarting from the claim; a lapsed hold revived; a hold shortened; units held without being
    taken from stock; the restart moved after the commit; and the first design itself, rebuilt as a mutant (after
    the commit, in its own transaction). Only the first-seen read kills that last one. The tests that passed the
    first design did not.
  - Survived: removing an explicit flush before the restart. Hibernate already flushes before a native query, so the
    flush was taken out.
- **Live, `load/waitlist.sh 1500 1000 10 200` with a one-minute hold**, all three on the same Docker VM within two
  hours:

| | `main` | first attempt (restart after commit) | this change |
|---|---|---|---|
| hold left when told, min / median | 49.1 s / 50.3 s | 47.4 s / 59.1 s | **58.1 s / 59.0 s** |
| first told after the restock | 9.1 s | 13.5 s | **4.2 s** |
| told, came back, checkout cancelled | 0 | **174** | 0 |
| holds lapsed / told shoppers who never came back | 106 / 106 | 310 / 134 | 114 / 114 |
| shipped, oversold, strangers served | 1,000, no, 0 | 1,000, no, 0 | 1,000, no, 0 |
| books | disagree: hold-left check only | disagree | **agree** |

  On `main`, the 1,000 shoppers told first lost ten seconds of their minute before they could see it. With this
  change, nobody lost more than two.
- **The 3,000-waiter run of [ADR 0078](0078-the-queue-decides-who-gets-it.md) no longer fits this machine.** On
  `main` itself it failed its books: swap full, the gateway restarting, 1,800 sign-ins failing. Once the Docker engine
  hung outright. The runs above are at the size the machine now carries.

## Consequences

- A hold now lasts `holdTtl` from the commit, so a unit can be held a little longer than `holdTtl` after the claim.
  At ten minutes, that is the transaction's few seconds.
- The email can say a hold ends some seconds before it does. Shoppers who go by the email lose nothing.
- `load/waitlist.sh` reports how much of the hold each told shopper had left when they asked the look that first
  showed it. The books fail if anyone had more than five seconds less than the whole hold. A waiter looks two seconds
  after the last answer, so the hold can have started up to that long before they asked.
  It is measured from the asking, not the answer: a first version measured from the answer, and on an overloaded stack
  a slow gateway made the fix look as bad as the bug.

## What this leaves open

- **The back-in-stock email has a rate**, still not measured at the real ten-minute hold
  ([ADR 0078](0078-the-queue-decides-who-gets-it.md)). A shopper who goes by the email learns of the hold when it
  arrives, and that can be later than the commit.
- **Why the 3,000-waiter run stopped fitting** is not known. It passed on 2026-11-23 and fails on `main` now, with
  Zipkin unhealthy under the traces and Docker's 8 GB VM out of swap.
- **Each hold is still several inserts**: the reservation, its line and a ledger entry. They are batched, but a
  delivery to thousands of waiters is still seconds of work in one transaction.
