# FlashCart architecture

The reference for how the pieces fit, and why each piece is shaped the way it is. Written alongside
the build rather than after it, so where a decision turned out to be wrong the document says so
instead of quietly describing the version that survived.

Every diagram here is drawn from the system as built. The one in the README was redrawn in Phase 12
because the original sketch put Redis behind catalog, and building it moved the contention somewhere
the sketch had not expected.

---

## The problem being designed around

A flash sale is not "an e-commerce site with a discount". It is a deliberate thundering herd: a
known instant at which traffic jumps by two or three orders of magnitude, aimed at a stock count
small enough that most requests must be refused. Every design decision in this repo is downstream of
three consequences of that.

**1. Overselling is the only unacceptable failure.** A shopper who is told "sold out" is
disappointed. A shopper who is told "confirmed" and then told "actually, no" costs a refund, a
support ticket, and trust. So the system is allowed to be slow, and allowed to refuse, but never
allowed to promise stock it does not have.

**2. The correct answer is usually "no".** Optimising the happy path is the wrong instinct; the
rejection path is the hot path. Refusals must be cheap, and must not consume the same resources the
successful orders need.

**3. Nothing can hold a lock across a human.** Between "add to cart" and "payment confirmed" sits a
person typing a card number and a payment provider taking seconds to answer. Holding a database row
lock across that is how a flash sale takes the database down. Hence reservations with expiry, and a
saga rather than a distributed transaction.

---

## Service boundaries

The split is drawn along **who owns which fact**, not along who reads it.

```
catalog      what a product IS, and what a sale OFFERS      (definitions)
inventory    how many units are LEFT                        (the contended number)
order        what a customer COMMITTED to                   (the aggregate + state machine)
payment      whether money MOVED                            (external, slow, unreliable)
shipping     where the goods ARE
user         who the customer IS
```

The important line is between **catalog** and **inventory**. Catalog says a flash sale allocates 500
units of `AUD-HP-001` at £179. It does not, and must not, track how many of those 500 remain — that
number is written thousands of times a second under contention, and giving it two owners is the
mechanism by which platforms oversell. Catalog's `allocated_units` is a *statement of intent*;
inventory is what enforces it.

### What the gateway is and is not

It routes, and it stamps a correlation ID. That is all, on purpose. It is not a place for business
logic, and it holds no state, so it can be scaled horizontally without coordination.

It runs on WebFlux while every domain service runs on Spring MVC. That asymmetry is deliberate: the
gateway does nothing but wait on downstream I/O, which is exactly the workload a non-blocking stack
wins at, whereas the domain services do blocking JDBC work where a thread-per-request model is
simpler and no slower.

### Database per service

Six databases in one PostgreSQL instance locally, six instances in production. Separate databases
rather than separate schemas because the point of the split is that no service *can* reach into
another's tables — a shared database makes that a matter of discipline instead of permissions.

Every service's database is created on day one, including the five whose schemas arrive in later
phases, so bringing a service to life is a code change and never an infrastructure change.

---

## The order state machine

Lives in `flashcart-common` (`OrderStatus`, `OrderStateMachine`) rather than inside the order
service, because the state names travel on the event bus: inventory, payment and shipping all react
to transitions they do not own.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> CREATED

    CREATED --> RESERVED: stock held
    RESERVED --> PAYMENT_PENDING: payment requested
    PAYMENT_PENDING --> PAID: provider approved
    PAID --> FULFILLING: shipment created
    FULFILLING --> SHIPPED: carrier has it
    SHIPPED --> DISPATCHED: parcel left the warehouse
    DISPATCHED --> DELIVERED
    SHIPPED --> DELIVERED: delivery applied before its dispatch
    DELIVERED --> [*]

    SHIPPED --> CANCELLATION_REQUESTED: customer cancels
    CANCELLATION_REQUESTED --> CANCELLED: consignment stopped, capture refunded
    CANCELLATION_REQUESTED --> DISPATCHED: refused, the parcel had left

    CREATED --> CANCELLED: sold out
    RESERVED --> RESERVATION_EXPIRED: hold lapsed
    PAYMENT_PENDING --> PAYMENT_FAILED: provider declined
    PAYMENT_PENDING --> PAYMENT_TIMEOUT: provider silent

    RESERVATION_EXPIRED --> CANCELLED: units returned
    PAYMENT_FAILED --> CANCELLED: units returned

    PAYMENT_TIMEOUT --> PAID: reconciliation finds the charge
    PAYMENT_TIMEOUT --> CANCELLED: reconciliation finds none

    CANCELLED --> [*]

    note right of PAYMENT_TIMEOUT
        Two legal exits. A decline is an answer;
        silence is not, and the charge may still land.
    end note

    note right of CANCELLATION_REQUESTED
        Two legal exits, and this service
        chooses neither. Only shipping knows
        whether the parcel has left.
    end note
```

Three properties are worth stating explicitly, because each is a bug the table prevents:

**Every write consults the table first.** At-least-once delivery is a certainty, not a risk. A
payment callback arriving twice finds the order already `PAID`, and `PAID → PAID` is not a legal
edge — so the duplicate is rejected by the state machine rather than corrupting the order.

**A timeout is not a failure.** `PAYMENT_FAILED` means the provider said no, and releasing the stock
is safe. `PAYMENT_TIMEOUT` means the provider said nothing, and the charge may still land. Auto-
releasing there is how you sell the same unit twice and then have to refund one of them. It goes to
reconciliation, which can settle it either way — hence `PAYMENT_TIMEOUT` is the only state with two
legal exits.

**Compensation is a state, not a side effect.** `PAYMENT_FAILED` and `RESERVATION_EXPIRED` are real,
persisted states that funnel into `CANCELLED` only once the stock is actually back. An order is
never quietly cancelled with its reservation still held.

**Cancelling after payment is a request, not a decision.** `PAID → CANCELLED` and
`FULFILLING → CANCELLED` used to be edges, and taking either compensated nothing — the capture stayed
with the platform and the committed units did not come back, so the customer lost both. Both are
gone. A paid order is cancelled from `SHIPPED`, which means a consignment exists and not that it has
moved, and `CANCELLATION_REQUESTED` is where the order waits while shipping answers the one question
the order service cannot: has the parcel left?
[ADR 0030](adr/0030-cancelling-a-paid-order.md) has the argument, including what is deliberately not
given back.

`OrderStateMachine.releasesInventory(state)` is the single predicate the compensation logic asks.


---

## A checkout, end to end

Drawn from a real trace: 27 spans across five services. The shaded band is the part that surprises
people — the buyer's request ends at a database write, and everything after it happens later, on
other threads, driven by a relay.

```mermaid
sequenceDiagram
    autonumber
    actor Buyer
    participant GW as gateway
    participant O as order
    participant C as catalog
    participant DB as order db
    participant R as relay
    participant K as Kafka
    participant I as inventory
    participant P as payment
    participant S as shipping

    Buyer->>GW: POST /api/v1/orders
    GW->>O: route
    O->>C: price the SKUs (sync)
    C-->>O: prices
    rect rgb(240, 245, 255)
        note over O,DB: One transaction: the order and the intent to publish
        O->>DB: INSERT order (CREATED)
        O->>DB: INSERT outbox (ReserveInventory)
    end
    O-->>Buyer: 202 Accepted — CREATED

    note over R,K: Everything below runs after the buyer has gone
    R->>DB: claim unpublished (FOR UPDATE SKIP LOCKED)
    R->>K: ReserveInventory + replayed traceparent
    K->>I: consume
    I->>I: gate may refuse · conditional UPDATE decides
    I->>K: InventoryReserved
    K->>O: consume → RESERVED → PAYMENT_PENDING
    O->>K: RequestPayment
    K->>P: consume
    P->>K: PaymentCompleted
    K->>O: consume → PAID
    O->>K: CreateShipment
    K->>S: consume
    S->>K: ShipmentCreated
    K->>O: consume → FULFILLING → SHIPPED
```

**Steps 5 and 6 are where the platform's guarantee lives.** The order and the message that will
reserve its stock commit in one transaction, together or not at all, so no crash can leave an order
that nothing was ever told about. Everything below step 7 can fail, retry, or arrive twice without
losing anything, because none of it is where the message was created.

**Every consumer claims the event before acting.** Redelivery is certain, so `processed_events`
decides whether a message has already been applied rather than the state machine inferring it from
"that transition is not legal right now" ([ADR 0017](adr/0017-outbox-and-processed-events.md)).

The relay replays the buyer's `traceparent`, which is what makes all of this a single trace despite
the gap in the middle ([ADR 0020](adr/0020-a-trace-must-survive-the-outbox.md)).
---

## Event flow

```
OrderCreated
     ↓
InventoryReserved
     ↓
PaymentRequested
     ↓
PaymentCompleted
     ↓
OrderConfirmed
     ↓
ShipmentCreated
```

Topics are per-aggregate, named `flashcart.<aggregate>.events` (`Topics` in `flashcart-common`), so
a new consumer can subscribe without the producer changing.

Three fields carry the design (`DomainEvent`):

- **`eventId`** makes consumers idempotent. Every consumer records the IDs it has applied, because
  at-least-once redelivery is guaranteed to happen, not merely possible.
- **`aggregateId`** is the partition key. Kafka orders messages *within a partition only*, so every
  event for one order must key on that order or the order service will see them out of sequence.
- **`correlationId`** carries the originating request's ID across the async hop — the only thing
  that keeps a checkout traceable once it stops being a single HTTP call.

Contracts are declared in Phase 1; producers and consumers arrived in Phase 5, and Phase 8 backed
publication with a transactional outbox, so an event can never be published for a transaction that
rolled back — nor lost by a transaction that committed.

---

## Cross-cutting concerns in `flashcart-common`

A shared library, not a shared service. It holds contracts and plumbing, never business logic.

| Piece | Why it is shared |
|---|---|
| `OrderStatus` / `OrderStateMachine` | The state names are on the wire; the rules must not fork |
| `DomainEvent` / `Topics` | A producer and its consumers cannot drift apart if the names live once |
| `ApiError` / `PageResponse` | One error and pagination shape across every service |
| `FlashCartException` hierarchy | Stable machine-readable `code`s, independent of HTTP status |
| `CorrelationIdFilter` | One request ID across seven services |

The servlet-side web plumbing is registered by **auto-configuration** guarded on
`@ConditionalOnWebApplication(SERVLET)`, not by component scanning. Each service scans only its own
package, and the reactive gateway depends on the same module and silently skips all of it rather
than failing on a missing `DispatcherServlet`.

---

## Catalog design notes (Phase 2)

### Flash-sale phase is derived, never stored

A sale row stores an admin's *intent* — `DRAFT`, `SCHEDULED`, `CANCELLED` — and nothing about
whether it is live. Live-ness is computed from the window on every read:

```
CANCELLED               → CANCELLED
DRAFT                   → DRAFT
now <  startsAt         → UPCOMING
startsAt ≤ now < endsAt → ACTIVE
now ≥ endsAt            → ENDED
```

The alternative is a stored flag flipped by a scheduler, and every second that scheduler is late is
a second the storefront sells at the wrong price. Deriving it also makes "is this live" a pure
function of the row and the clock, which is what will make it trivially cacheable in Phase 7.

The window is **half-open** (`startsAt` inclusive, `endsAt` exclusive) so two back-to-back sales on
the same product can never both be live for the instant they touch.

### Pricing resolves in one place

`PricingService` is the only thing that answers "what does this cost right now", and it batches:
one query prices a whole page. Pricing 50 rows one at a time is the N+1 that makes a listing slowest
exactly when a sale makes it busiest.

Responses carry a computed `effectivePrice` and `discountPercent`. Clients render those and never
recompute, so the grid and the checkout cannot disagree, and every surface shows the same `-40%`
badge instead of each rounding its own way.

### Concurrency, at catalog's modest scale (Phase 2)

Catalog writes are rare and human-driven, so it uses **optimistic** locking: a JPA `@Version` on
`Product`, plus an explicit `expectedVersion` precondition so a stale editor gets a clear 409 up
front rather than at flush time. Uniqueness is defended by database constraints with the
`exists`-checks as a courtesy — two concurrent creates can both pass the check, and the
`DataIntegrityViolationException` is translated into a 409 rather than surfacing as a 500.

The genuinely contended concurrency problem is inventory's, and it is a different problem needing
different tools (atomic Redis operations, pessimistic locks, reservation expiry). That is Phases 3
and 7.

---

## Inventory design notes (Phase 3)

This is the service the platform is really about. Everything else can be slow, or wrong for a
moment, and be forgiven. This one cannot promise a unit it does not have.

### The one statement that does the work

```sql
update stock_items
   set reserved = reserved + :quantity
 where sku = :sku
   and on_hand - reserved >= :quantity
```

The check and the write are the same statement, so there is no window between them for a concurrent
buyer to slip through. Zero rows affected means someone else won the unit — during a sale, the
ordinary outcome rather than an error. Full reasoning, and why optimistic and pessimistic locking
were both rejected for this path, in [ADR 0006](adr/0006-conditional-update-prevents-overselling.md).

Behind it, `CHECK (reserved <= on_hand)` in the schema. If the application logic were ever wrong,
PostgreSQL refuses rather than sells the unit twice.

### The decision, drawn

Every reservation in the platform takes this path. It is worth a picture because the asymmetry is the
entire anti-oversell argument, and it is easy to misread as "Redis decides".

```mermaid
flowchart TD
    req([reserve N units of SKU]) --> gate{"Redis gate<br/>tryAdmit"}

    gate -->|REFUSED| no["409 sold out<br/><i>no connection taken</i>"]:::refuse
    gate -->|"UNKNOWN<br/>(cold key, or Redis down)"| db
    gate -->|ADMITTED| db

    db["PostgreSQL<br/>UPDATE ... WHERE available >= N"]:::decide

    db -->|"0 rows"| rollback["409 sold out<br/>+ hand units back to the gate"]:::refuse
    db -->|"1 row"| ok["201 held"]:::grant

    classDef refuse fill:#fdecea,stroke:#d93025,color:#111
    classDef grant fill:#e6f4ea,stroke:#188038,color:#111
    classDef decide fill:#fff4e5,stroke:#f9a825,stroke-width:3px,color:#111
```

**Two of the gate's three answers lead to the same place.** `ADMITTED` does not mean the units are
yours — it means "not obviously impossible, go and ask the database". Only `REFUSED` short-circuits
anything, and that is the only reason the gate exists.

So the cache is allowed to be wrong. Drift low loses a sale until the TTL expires; drift high wastes
one query. **Neither can oversell**, because the conditional `UPDATE` is the only thing that ever
decides. Redis being unreachable collapses every path to `UNKNOWN`, which is Phase 6 behaviour with
extra steps.

That claim is tested rather than asserted: `InventoryConcurrencyIT` runs with the gate **enabled**,
the Phase 10 load run sold exactly 100 units of 100 in all four configurations, and Phase 11 kills
Redis mid-sale and still sells exactly 20 of 20.

### Three checks, not one

A flash-sale reservation must satisfy all three of:

| Condition | Enforced by | Failure code |
|---|---|---|
| The warehouse has the units | `stock_items` | `INSUFFICIENT_STOCK` |
| The sale has not sold its allocation | `sale_allocations` | `SALE_ALLOCATION_EXHAUSTED` |
| The customer is under their cap | `customer_sale_limits` | `CUSTOMER_LIMIT_EXCEEDED` |

Three separate atomic counters, checked in addition to each other, never instead. A warehouse holding
5,000 units can still run a sale permitted to move only 500 — see
[ADR 0008](adr/0008-atomic-counters-for-caps-and-allocations.md).

All three read as "sold out" to a shopper and are entirely different operationally, which is why
they are distinct codes rather than one generic 409.

### Reservations and the two expiry paths

```
reserve ──▶ HELD ──┬──▶ COMMITTED   payment landed; units leave the warehouse
                   ├──▶ RELEASED    abandoned, declined, cancelled
                   └──▶ EXPIRED     the timer won
```

A hold lets a customer spend ninety seconds on a card form without anything holding a database lock
across that. Expiry runs two ways, and both are needed:

- **Lazily**, on the reserve path, so a buyer is never told "sold out" because a background job had
  not yet reclaimed units that lapsed thirty seconds ago.
- **On a schedule**, for SKUs nobody is asking about any more — otherwise a quiet product's expired
  holds leak forever.

[ADR 0007](adr/0007-reservations-with-two-path-expiry.md) has the reasoning, including the
connection-pool deadlock that the obvious implementation caused.

Committing an expired hold is refused with a 409. Those units are back in the pool and may already
be someone else's, so the caller must reconcile — which is exactly the `PAYMENT_TIMEOUT` →
reconciliation edge the order state machine already has.

### Deadlock avoidance in multi-line reservations

Two reservations touching SKUs `A` and `B` in opposite orders deadlock: each holds the row the other
wants. Every reservation therefore sorts its lines by SKU before touching anything, so all callers
take rows in the same global order. It costs one sort per request and is tested explicitly
(`ReservationLinesTest`), because it looks like tidiness and is not.

### What the ledger is for

`stock_items` holds the balance; `stock_movements` holds how it got there — signed deltas that
replay to the balance, each carrying the correlation id of the request that caused it. Without it,
"we are three units short" is unanswerable. `RELEASED` and `EXPIRED` are deliberately distinct: who
gave up and who ran out of time are different operational questions.

### Redis, and why it arrived second

Building the durable, provably-correct Postgres implementation first meant Redis could arrive in
Phase 7 as an optimisation in front of a system of record that already worked — rather than becoming
the system of record for the one number the platform cannot afford to lose.

It is an **admission gate**, and it has exactly one power: it may refuse a request, and it may never
approve one. `AvailabilityGate.tryAdmit` answers `REFUSED`, `ADMITTED` or `UNKNOWN`; only the first
short-circuits anything. `ADMITTED` means "not obviously impossible", and the conditional `UPDATE`
above still decides. A missing key, or a Redis that is simply down, yields `UNKNOWN` and the request
proceeds to PostgreSQL exactly as it did in Phase 6.

That asymmetry is what makes the cache safe to be wrong. Drift low loses a sale until the TTL expires;
drift high wastes one query. Neither can oversell, because Redis is never asked to authorise
anything. See [ADR 0016](adr/0016-the-gate-may-only-refuse.md).

The `strategy` setting (`ATOMIC_UPDATE` / `PESSIMISTIC_LOCK`) exists for the same reason the gate is
switchable: Phase 10 measures the difference instead of asserting it.

### What proves any of this

`InventoryConcurrencyIT` fires sixty simultaneous requests, released together off a latch, at scarce
stock, and asserts that **exactly** the available number succeed. One too many is an oversell; one
too few is a lost sale. The same test exists for the allocation and for the per-customer cap, and one
for sixty concurrent retries of a single order key yielding exactly one hold.

Nothing in a single-threaded suite can catch the bug this service is built to prevent, because that
bug only exists when requests overlap.

---

## Order design notes (Phase 4)

The order is the aggregate everything else turns around. This is where the state machine declared in
Phase 1 stops being a contract and starts being enforced.

### A checkout, and every way it can fail

```
price from catalog  ─▶ CREATED ─▶ hold in inventory ─▶ RESERVED ─▶ PAYMENT_PENDING
                          │                              │              │
        catalog 404 ──────┘                              │              ├─▶ PAYMENT_FAILED ─▶ CANCELLED
        (nothing persisted)                              │              └─▶ PAYMENT_TIMEOUT ─▶ reconcile
                                                         │
                       inventory refused ────────────────┼─▶ CANCELLED  (reason recorded)
                       inventory silent  ────────────────┼─▶ stays CREATED, retryable
                       hold lapsed       ────────────────┴─▶ RESERVATION_EXPIRED ─▶ CANCELLED
```

Nothing is persisted until the basket has priced, so a bad SKU leaves no wreckage. Everything after
that has a defined destination — the point of the state machine is that there is nowhere for an
order to end up that nobody planned for.

### The state machine is enforced by the aggregate, not by callers

`Order.transitionTo` is the only path to a status change, and it calls
`OrderStateMachine.assertTransition` first. That single choice is what makes the platform safe
against the thing distributed systems guarantee: a duplicate delivery. A payment callback arriving
twice finds the order already `PAID`, and `PAID → PAID` is not an edge. An expiry timer firing after
the charge settled is refused the same way. No caller has to remember.

It also caught a real bug during Phase 4. `cancel()` released the stock and *then* transitioned —
so cancelling an order with a payment in flight would have freed the units and only then discovered
that `PAYMENT_PENDING → CANCELLED` is not a legal move, leaving stock released and the order still
live. The guard now runs before the release.

### Three answers from inventory, not two

Refused and unanswered are different failures and are handled differently — see
[ADR 0010](adr/0010-refusal-and-silence-are-different-failures.md). The short version: cancelling on
a timeout can strand real stock, and confirming on one can promise stock nobody holds, so an order
whose reserve went unanswered stays `CREATED` and is resumed by a retry.

That resume is load-bearing and was itself a bug found by test: `place()` originally returned any
existing order for an idempotency key, including a stranded `CREATED` one, which made the retry
useless.

### No transaction crosses the network

`OrderService.place` is deliberately not `@Transactional`. Wrapping the checkout in one transaction
would hold a database connection across two HTTP calls — so a slow inventory drains the pool — and
would be a lie anyway, since a local rollback cannot un-reserve remote stock. Transactions are small
and local; compensation is written out. [ADR 0009](adr/0009-no-transaction-across-a-network-call.md).

### What the history table is for

Every transition is persisted with its reason and the correlation id of the request that caused it.
`orders.status` says where an order is; `order_status_history` says how it got there. "Why is this
order cancelled" should not be answerable only from application logs that may have rotated away.

Note that compensation states are recorded rather than skipped: a declined payment walks
`PAYMENT_PENDING → PAYMENT_FAILED → CANCELLED`, not straight to `CANCELLED`. The intermediate state
is the explanation.

### Why the reservation key is the order id

Inventory is idempotent on the reservation key. Making that key the order id means a retried or
timed-out reserve is safe to repeat — it either creates the hold or returns the one the lost call
already made. That property is what lets the unavailable case be "retry" rather than "guess", and it
was designed into Phase 3 for exactly this.

### What Phase 5 changes

The `InventoryClient` interface is the seam. Today `RestInventoryClient` makes a synchronous call;
Phase 5 replaces it with a published command and an event reply, and `OrderService` should not need
to change. The synchronous coupling is temporary and deliberately visible rather than hidden.

---

## The event backbone (Phase 5)

### Commands and events are different, and live on different topics

```
flashcart.inventory.commands   ReserveInventory · ReleaseInventory · CommitInventory
flashcart.inventory.events     InventoryReserved · InventoryReservationFailed · InventoryReleased
                               InventoryCommitted · ReservationExpired
flashcart.payment.commands     RequestPayment
flashcart.payment.events       PaymentCompleted · PaymentFailed · PaymentTimedOut
flashcart.shipping.commands    CreateShipment
flashcart.shipping.events      ShipmentCreated
flashcart.order.events         OrderCreated · OrderConfirmed · OrderCancelled
flashcart.dlq                  anything a consumer could not handle
```

A **command** is an instruction to one service, with one consumer, and the sender expects something
to happen. An **event** is a statement of fact that anyone may subscribe to. Mixing them on one topic
makes it impossible to tell from a topic name whether a message is someone's instruction or someone's
news — and the distinction is what makes the orchestrated saga readable.

Every message is keyed by its aggregate id, almost always the order id. Kafka guarantees ordering
*within a partition only*, so an order whose messages were spread across partitions could have its
own saga delivered out of sequence.

### One typed listener per message type, and a filter to match

Each listener gets a deserializer bound to exactly one class. That alone is not enough, and the gap
is subtle enough that it is worth stating: several listeners subscribe to the same topic under
different consumer groups, so **every group receives every message on that topic**. A typed
deserializer with `ignoreUnknown` will happily turn a `ReserveInventory` into a `ReleaseInventory`,
because both carry a `reservationKey` and everything else is silently dropped.

That is not theoretical. It shipped, briefly: the release listener consumed reserve commands and
released holds the reserve listener had just taken, so stock reserved and instantly un-reserved.
Nothing threw. Nothing was dead-lettered. It was invisible to every test that mocked the broker.

`ConsumerFactories` now filters on the `eventType` header the publisher writes, so a listener only
sees the type it asked for.

### What happens when a consumer fails

Retries with exponential backoff, then the message goes to `flashcart.dlq` with its original topic,
partition and offset in headers. Without a dead-letter destination the default is to retry a poisoned
message forever, which stops that partition — and every order sharing it — silently.

Note what is deliberately *not* an exception: a sold-out SKU. Inventory publishes
`InventoryReservationFailed` rather than throwing, because an expected business outcome that
dead-letters would stall the partition behind it.

### Idempotency, and the outbox

Both ends of the bus are now closed, and the two halves are separate concerns.

**Outbound**, `OutboxEventPublisher` writes the message into `outbox_messages` on the caller's
connection, inside the caller's transaction: the state change and the intent to publish commit
together or not at all. A scheduled `OutboxRelay` then claims unpublished rows with
`SELECT ... FOR UPDATE SKIP LOCKED`, sends the stored JSON verbatim, waits for the broker to
acknowledge it, and only then stamps `published_at`. Because the publisher is `@Primary`, every
caller written in Phase 5 switched over without a line of domain code changing.

**Inbound**, `IdempotentHandler` claims `(event_id, consumer)` in `processed_events` and runs the
handler in the same transaction, so work that rolls back releases its claim instead of being recorded
as done. The claim is per consumer, because several services legitimately handle the same message.

This supersedes [ADR 0014](adr/0014-idempotency-by-state-machine.md), which inferred "already
processed" from "not currently legal". The state-machine guard stays as a second defence — it now
means only what it says. See [ADR 0017](adr/0017-outbox-and-processed-events.md).

---

## The saga (Phase 6)

Orchestrated by the order service; inventory, payment and shipping react and report.
[ADR 0013](adr/0013-orchestrated-saga.md) has the reasoning — the short version is that a
choreographed sequence exists nowhere in the codebase, and "why is this order stuck" then has no
single place to look.

```
place order ─▶ CREATED
   │ ReserveInventory
   ├─◀ InventoryReserved         ─▶ RESERVED ─▶ RequestPayment ─▶ PAYMENT_PENDING
   ├─◀ InventoryReservationFailed ─▶ CANCELLED                    (nothing held; nothing to undo)
   ├─◀ ReservationExpired         ─▶ RESERVATION_EXPIRED ─▶ CANCELLED
   ├─◀ PaymentCompleted           ─▶ PAID ─▶ CommitInventory + CreateShipment ─▶ FULFILLING
   ├─◀ PaymentFailed              ─▶ PAYMENT_FAILED ─▶ ReleaseInventory ─▶ CANCELLED
   ├─◀ PaymentTimedOut            ─▶ PAYMENT_TIMEOUT              (releases nothing, ever)
   ├─◀ ShipmentCreated            ─▶ SHIPPED
   ├─◀ ShipmentDispatched         ─▶ DISPATCHED (no cancellation edge out)
   ├─◀ ShipmentDelivered          ─▶ DELIVERED  (terminal; the only successful ending)
   ├─◀ ShipmentCancelled          ─▶ RefundPayment + ReturnInventory ─▶ CANCELLED
   └─◀ ShipmentCancellationRefused ─▶ DISPATCHED or DELIVERED, nothing refunded
```

Two things in that diagram carry most of the weight.

**`CommitInventory` is sent only after `PaymentCompleted`.** Committing earlier would take stock out
of the building for money that had not arrived.

**`PaymentTimedOut` releases nothing.** A decline is decisive and the stock is safe to return; a
timeout means the charge may still land, so releasing would risk selling the same unit twice and then
owing a refund. This is the `PAYMENT_TIMEOUT` branch the state machine has carried since Phase 1,
finally reachable.

### The payment provider is simulated, on purpose

Outcomes are chosen by the amount's cents — `.13` declines, `.99` times out. A real sandbox approves
everything and cannot be made to fail on demand, which would leave the compensation paths, the most
valuable thing in this phase, unexercised end to end. [ADR 0015](adr/0015-simulated-payment-provider.md)
covers what that costs, including the case it still cannot reproduce.

### What the real-broker test is for

`InventoryKafkaIT` runs an actual Kafka. It exists because a suite that never crosses a broker can be
entirely green against a platform where nothing talks to anything — and it earned its place
immediately, catching three bugs on its first run:

- a producer `delivery.timeout.ms` that failed the client's own validation, so **no service could
  construct a producer against a real broker at all**;
- topics left to auto-creation, where the first publish timed out waiting for metadata;
- a producer and consumers that read the broker address from raw properties and ignored
  `KafkaConnectionDetails`, so anything supplying it that way was silently overridden.

Then the type-filter bug above, on the second run. None of the four was visible to any test that
faked the bus.

---

## Observability (Phase 9)

Health checks answer "is the process alive". That was never the question.

Every genuinely dangerous failure in this platform is **silent by design**, and each silence is the
direct consequence of a decision made earlier for good reasons:

- The **outbox relay** swallows its own exceptions, because a scheduled method that throws stops
  being rescheduled by some executors, and a relay that quietly stops halts every saga. Swallowing is
  correct — and it is precisely what makes a dead relay indistinguishable from an idle one. Every
  service still reports `UP`.
- The **availability gate** degrades to `UNKNOWN` when Redis is unreachable and the platform stays
  completely correct, because PostgreSQL still decides every reservation. Degrading quietly is the
  gate's whole design; it also means losing Redis costs throughput invisibly.
- The **reservation sweeper** ran from Phase 3 to Phase 8 without once completing, throwing on every
  tick into a log nobody was reading. Nothing counted sweeps, so nothing noticed.

So the metrics written by hand are not a survey of the system. They are a list of those silences.
`flashcart_outbox_oldest_age_seconds` is the sharpest of them: queue *depth* cannot distinguish a busy
relay from a dead one, because under a flash sale a deep queue is correct. An old row is only ever
wrong.

The gauges are polled from the tables rather than incremented in memory, because an in-memory count
resets on restart and drifts from the rows it describes — and the case worth catching is exactly the
one where the process is running and wrong. The gate is instrumented with a **decorator**, so the
disabled gate is measured identically: a run with the gate off is the control, and a control you
cannot compare against is not a control.

Alert rules follow the same discipline. Each describes a state that is wrong on its own terms — an
outbox row two minutes old, a sustained `UNKNOWN` rate, a declined transition now that Phase 8 makes
duplicates impossible at that guard. None fires on a metric merely being high, because a threshold
nobody can justify is a threshold that gets silenced.

Every one of those alerts reads a metric its own service exposes, so a service that stops being
scraped takes its alerts with it: they resolve because the evidence vanished, not because the fault
was fixed. `ServiceDown` (`up == 0` for a minute) is the rule the others depend on, and every rule is
unit-tested with `promtool` in CI — see [ADR 0042](adr/0042-every-alert-went-quiet-together.md).

Firing alerts are routed by Alertmanager — critical to a `page` receiver, everything else to `ticket`
— and delivered to a local sink that stands in for a pager. An always-firing `Watchdog` alert reaches
the sink every minute as a heartbeat; the sink turns unhealthy when it stops, which is the only way a
dead Prometheus or Alertmanager can be noticed, since neither can alert about itself. See
[ADR 0043](adr/0043-an-alert-nobody-receives.md).

CI asserts that all seven targets are actually **scraped**, not merely that the endpoints exist. That
distinction is the entire lesson of this phase: `prometheus` sat in every service's actuator exposure
list from Phase 1 to Phase 8 while the endpoint returned 404, because no registry was on the
classpath. Configuration that looks right and does nothing is the failure mode this platform keeps
producing, and the only defence is asserting the observable behaviour rather than the setting.

There is deliberately no tracing yet — see
[ADR 0018](adr/0018-metrics-answer-questions-the-logs-cannot.md) for why it waits for Phase 11.

---

## Failure injection and tracing (Phase 11)

Phase 10 showed the platform refuses cleanly when overwhelmed. It did not show what happens when a
dependency simply disappears, and those are different questions: overload is the system doing its job
under strain, while a dead dependency is the system being asked to do its job without a limb.

`chaos/inject.sh` kills Redis mid-sale, Kafka with messages already committed to the outbox, inventory
mid-saga, and catalog during a checkout. Each scenario asserts what a specific ADR claims must still
hold, because the interesting question is never "did it break" but "did it break the way we said it
would".

### The trace is the artefact

Tracing was deferred twice — Phase 9 judged it not worth the memory until there were injected failures
worth following. That judgement was right, and it is also why the tracing work here was harder than
adding a container.

The outbox deliberately separates deciding to publish from publishing. The relay sends later, on
another thread, in another request, possibly after a restart. That separation is the whole point of
ADR 0017, and it is precisely what cuts a distributed trace in half: the buyer's request ends at the
outbox write, and a rootless relay span begins somewhere else. The fragments are least useful exactly
when a saga stalls, which is when following it end to end matters most.

So the W3C `traceparent` is captured into the outbox row at queue time and replayed onto the record
when the relay sends. The result is one trace of 21 spans across five services for a single checkout,
including the Redis `evalsha` where the availability gate runs its Lua script.

The counter-intuitive part is that the relay's Kafka template must **not** be observation-enabled.
Spring Kafka's producer instrumentation injects *the current* context into outgoing headers, and on a
relay thread that is the relay's own scheduled tick — so enabling it silently overwrites the buyer's
trace with the sweeper's and the consumer joins the wrong one. The instrumentation is not wrong; it
has no way to know the interesting context finished minutes ago in another process. See
[ADR 0020](adr/0020-a-trace-must-survive-the-outbox.md).

### Boot 4 made this harder than it should have been

Getting a single span to Zipkin took four separate artifacts, and every intermediate state looked
correctly configured while doing nothing:

- a Brave bridge resolved, compiled and packaged, and traced nothing, because Boot 4 ships
  `spring-boot-micrometer-tracing-opentelemetry` and has no Brave equivalent;
- the OpenTelemetry Boot module alone left `NoopTracerAutoConfiguration` in place, because the bridge
  that implements Micrometer's `Tracer` is a separate dependency;
- with the tracer working and trace ids in every log line, nothing reached Zipkin, because the
  exporter needs `spring-boot-zipkin` on top;
- and the endpoint property had been renamed from `management.zipkin.tracing.endpoint` to
  `management.tracing.export.zipkin.endpoint` — the old key still binds without complaint.

Four layers, each of which read as "configured" and produced no traces. This is the same failure this
repository keeps meeting from a different direction: the thing that looks right and does nothing.

*Boot 4.2 changed the last two. OpenTelemetry stopped publishing its Zipkin exporter, so traces now leave in OTLP,
through `opentelemetry-exporter-otlp` and `management.opentelemetry.tracing.export.otlp.endpoint`. The Zipkin
endpoint property is now the one that is ignored without complaint. See
[ADR 0089](adr/0089-the-reason-to-wait-is-gone.md).*
