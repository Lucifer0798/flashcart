# FlashCart

**A distributed, high-concurrency commerce platform** — an e-commerce backend built around the one
problem that makes flash sales hard: ten thousand people trying to buy the last five hundred units
at the same instant, without a single one of them being oversold.

Seven Spring Boot services behind an API gateway, talking over Kafka, backed by PostgreSQL and
Redis. Built in phases; see [Roadmap](#roadmap) for what is done and what is next.

---

## Architecture

```mermaid
flowchart TB
    client([Shopper]):::ext --> gw["API Gateway :18080<br/><small>routing · correlation ids</small>"]:::svc

    gw --> catalog["catalog :18081<br/><small>products, sales, prices</small>"]:::svc
    gw --> order["order :18082<br/><small>the aggregate + state machine</small>"]:::svc
    gw --> inventory["inventory :18085<br/><small>the contended number</small>"]:::svc
    gw --> user["user :18083<br/><small>skeleton</small>"]:::skel

    order -.->|"prices, synchronously<br/>(the only sync hop left)"| catalog

    order e1@==>|outbox| bus
    inventory e2@==>|outbox| bus
    payment e3@==>|outbox| bus
    shipping e4@==>|outbox| bus

    bus{{"Kafka :19092<br/><small>commands · events · DLQ</small>"}}:::infra

    bus ==> order
    bus ==> inventory
    bus ==> payment["payment :18084<br/><small>whether money moved</small>"]:::svc
    bus ==> shipping["shipping :18086<br/><small>where the goods are</small>"]:::svc

    inventory ==>|"admission gate<br/>may only ever refuse"| redis[("Redis :16379")]:::infra

    catalog --> pg
    order --> pg
    user --> pg
    payment --> pg
    inventory --> pg
    shipping --> pg
    pg[("PostgreSQL :15432<br/><small>one database per service</small>")]:::infra

    classDef svc fill:#e8f0fe,stroke:#4285f4,stroke-width:2px,color:#111
    classDef skel fill:#f5f5f5,stroke:#bbb,stroke-dasharray:4 3,color:#666
    classDef infra fill:#fff4e5,stroke:#f9a825,stroke-width:2px,color:#111
    classDef ext fill:#fff,stroke:#999,color:#333
```

**Two things in that picture are the whole design.**

The **thick arrows are the outbox**: nothing writes to Kafka directly. A service commits its state
change and the intent to publish in one transaction, and a relay sends it afterwards
([ADR 0017](docs/adr/0017-outbox-and-processed-events.md)).

**Redis hangs off inventory, not catalog** — it is an admission gate that may only ever refuse, never
approve. PostgreSQL decides every reservation ([ADR 0016](docs/adr/0016-the-gate-may-only-refuse.md)).
The original sketch for this project drew Redis behind catalog; building it moved the contention
somewhere the sketch did not expect, which is the sort of thing a diagram drawn after the fact is
for.

Observability rides alongside: every service exposes `/actuator/prometheus`, scraped by **Prometheus**
:19090 and drawn by **Grafana** :13000, with traces going to **Zipkin** :19411. Firing alerts go through
**Alertmanager** :19093 to a local **alert sink** :19095.

Every host port is the usual one with a 1 in front — PostgreSQL on 15432, Redis on 16379, the gateway
on 18080, Prometheus on 19090, Grafana on 13000 — so the whole stack coexists with anything already
listening on the usual ports. The alert sink, which has no usual port, sits beside Alertmanager on 19095.

The full documentation set — the architecture reference, the load and chaos results, and the decision
records — is mapped in [docs/README.md](docs/README.md).

### Service boundaries

| Service       | Owns                                                            | Status                |
|---------------|-----------------------------------------------------------------|-----------------------|
| **gateway**   | Routing, correlation IDs, the edge                              | ✅ Phase 1            |
| **catalog**   | Products, categories, flash-sale definitions and pricing        | ✅ Phase 2            |
| **inventory** | Stock levels, reservations, reservation expiry                  | ✅ Phase 3            |
| **order**     | The order aggregate and its state machine                       | ✅ Phase 4            |
| **payment**   | Authorisation, capture, saga compensations                      | ✅ Phase 6            |
| **shipping**  | Shipment creation and carrier tracking                          | ✅ Phase 6            |
| **user**      | Accounts, addresses, authentication                             | ✅ post-roadmap       |
| **common**    | Order state machine, event contracts, error envelope, MDC       | ✅ Phase 1            |

The boundaries are drawn so the number that matters most has exactly one owner. **Catalog holds no
stock count.** How many units are left is inventory's data; a copy in the catalog would give the one
number a flash sale cannot afford to get wrong two sources of truth.

See [`docs/architecture.md`](docs/architecture.md) for the event flow and the order state machine,
and [`docs/adr/`](docs/adr/) for the decisions behind the structure.

---

## Running it

Requires Docker and JDK 21+. Maven comes from the wrapper.

```bash
docker compose up --build
```

Sixteen containers: PostgreSQL, Redis, Kafka, the seven services, Prometheus, Grafana, Alertmanager and its
alert sink, Mailpit and Zipkin. Kafka UI is behind the `tools` profile. Everything reports healthy in about a
minute on a warm cache.

**It comes back by itself when Docker restarts.** Every container has `restart: unless-stopped`, so after
Docker Desktop quits, updates or sleeps, the whole stack returns without another `up`.
`scripts/restart-policy-check.py` fails if a container is added without the policy. See
[ADR 0081](docs/adr/0081-the-stack-comes-back-by-itself.md).

The catalog starts under the `demo` profile, so it comes up with a browsable catalog and a flash
sale that is already live:

```bash
curl -s http://localhost:18080/api/v1/flash-sales/active
```

```bash
curl -s 'http://localhost:18080/api/v1/products?status=ACTIVE&sort=name&direction=asc'
```

```
AUD-HP-001   Aurora Over-Ear Headphones    base=299   effective=179   FLASH SALE
AUD-SP-003   Echo Field Portable Speaker   base=89.5  effective=89.5
HOM-BL-001   Lumen Smart Bulb (4-pack)     base=59    effective=39    FLASH SALE
WEA-WT-001   Meridian Smartwatch           base=449   effective=299   FLASH SALE
```

### Infrastructure only

To run services from your IDE against the real backing stores:

```bash
docker compose up -d postgres redis kafka kafka-ui
```

Each service's `application.yml` already defaults to the published host ports.

### Handy URLs

| What                    | Where                                          |
|-------------------------|------------------------------------------------|
| Gateway                 | http://localhost:18080                         |
| Catalog Swagger UI      | http://localhost:18081/swagger-ui.html         |
| Gateway's routing table | http://localhost:18080/actuator/gateway/routes |
| Kafka UI                | http://localhost:18090                         |
| Grafana                 | http://localhost:13000                         |
| Zipkin                  | http://localhost:19411                         |
| Prometheus              | http://localhost:19090                         |
| Alertmanager            | http://localhost:19093                         |
| Alert sink (the inbox)  | http://localhost:19095/alerts                  |
| Mailpit (sent email)    | http://localhost:18025                         |

---

## The catalog API

All paths are reachable through the gateway on `:18080` and directly on `:18081`.

**Reading is public; changing anything needs an operator.** Until
[ADR 0036](docs/adr/0036-anyone-could-set-the-price.md) this service had no authentication at all, so
anyone who could reach the gateway could create a product, reprice one, or invent a flash sale — and
because the order service copies a product's `effectivePrice` onto the order line, repricing was a way
to choose what you paid. Reads stay open, because a catalogue nobody can browse is not a catalogue.

### Products

| Method   | Path                          | Notes                                              |
|----------|-------------------------------|----------------------------------------------------|
| `GET`    | `/api/v1/products`            | Paged. Filters: `status`, `categoryId`, `categorySlug`, `q`. Page size capped at 100. |
| `GET`    | `/api/v1/products/{id}`       |                                                    |
| `GET`    | `/api/v1/products/sku/{sku}`  | The lookup other services use                      |
| `GET`    | `/api/v1/products/slug/{slug}`|                                                    |
| `POST`   | `/api/v1/products`            | **Operator.** Defaults to `DRAFT`                  |
| `PUT`    | `/api/v1/products/{id}`       | **Operator.** Send `expectedVersion` to get a 409 instead of a lost update |
| `DELETE` | `/api/v1/products/{id}`       | **Operator.** Archives; never deletes              |

Every product response carries an **`effectivePrice`** that already accounts for any live flash
sale, plus the `offer` behind it. Clients render that field and never recompute the discount, so the
price on the grid and the price at checkout cannot disagree.

### Categories

`GET|POST /api/v1/categories`, `GET /api/v1/categories/{idOrSlug}` (id *or* slug),
`PUT|DELETE /api/v1/categories/{id}`. Writing any of them needs an operator. Deleting a category
that still holds products is refused.

### Flash sales

| Method   | Path                                    | Notes                                        |
|----------|-----------------------------------------|----------------------------------------------|
| `GET`    | `/api/v1/flash-sales/active`            | Live right now — derived, never stale        |
| `GET`    | `/api/v1/flash-sales/upcoming`          |                                              |
| `GET`    | `/api/v1/flash-sales/{idOrSlug}`        |                                              |
| `POST`   | `/api/v1/flash-sales`                   | **Operator.** Created `DRAFT`; sells nothing yet           |
| `POST`   | `/api/v1/flash-sales/{id}/items`        | **Operator.** Refused once the sale is live                |
| `POST`   | `/api/v1/flash-sales/{id}/schedule`     | **Operator.** Approves it to go live when its window opens |
| `POST`   | `/api/v1/flash-sales/{id}/cancel`       | **Operator.** Prices revert on the next read               |

Whether a sale is live is **derived from its window on every read**, not stored and swept by a
scheduler — every second a sweeper is late is a second the storefront sells at the wrong price.
A sale price at or above list price is rejected, so "on sale" always means cheaper.

---

## The inventory API

The service that must not oversell. All paths are on `:18080` through the gateway, or `:18085`
directly.

### Reservations

| Method | Path | Notes |
|--------|------|-------|
| `POST` | `/api/v1/inventory/reservations` | Hold stock. All-or-nothing across lines, idempotent on `reservationKey` |
| `GET`  | `/api/v1/inventory/reservations/{key}` | |
| `GET`  | `/api/v1/inventory/reservations?customerId=` | |
| `POST` | `/api/v1/inventory/reservations/{key}/commit` | Payment landed — units leave the warehouse |
| `POST` | `/api/v1/inventory/reservations/{key}/release` | Abandoned, declined, cancelled |

```bash
curl -X POST http://localhost:18080/api/v1/inventory/reservations -H 'Content-Type: application/json' -d '{"reservationKey":"order-1001","customerId":"cust-42","flashSaleId":null,"lines":[{"sku":"AUD-HP-001","quantity":1}]}'
```

`reservationKey` is your order ID and is the idempotency key: retrying returns the **original** hold
rather than taking a second one. At-least-once retries are a certainty, not a hypothetical.

A hold has a TTL (default 15 minutes, server-capped at 1 hour). It resolves three ways — committed,
released, or expired. Committing an expired hold is refused with `409 RESERVATION_NOT_HELD`, because
those units may already belong to someone else; the caller must reconcile rather than confirm an
order it cannot fill.

### Stock and the ledger

| Method | Path | Notes |
|--------|------|-------|
| `GET`  | `/api/v1/inventory/stock/{sku}` | `onHand`, `reserved`, and `available` — render `available` |
| `GET`  | `/api/v1/inventory/stock?skus=A,B,C` | Batched, for a whole product grid |
| `POST` | `/api/v1/inventory/stock` | Start tracking a SKU |
| `POST` | `/api/v1/inventory/stock/{sku}/receive` | Stock arrived |
| `POST` | `/api/v1/inventory/stock/{sku}/adjust` | Signed delta, reason mandatory |
| `GET`  | `/api/v1/inventory/stock/{sku}/movements` | The append-only ledger |

`available = onHand - reserved`. A storefront must render `available`; `onHand` includes units
already promised to someone mid-checkout.

Every change writes a ledger entry carrying the correlation ID of the request that caused it, so
"we are three units short" is answerable. `RELEASED` and `EXPIRED` stay distinct — who gave up and
who ran out of time are different questions.

### Sale allocations

`GET|POST /api/v1/inventory/allocations`, `PUT /api/v1/inventory/allocations/{saleId}/{sku}`.

Catalog *defines* a sale; inventory *enforces* it. A warehouse holding 5,000 units can still run a
sale permitted to move only 500. Registered explicitly for now — Phase 5 replaces the call with an
event.

### Why a reservation can be refused

Three different things all look like "sold out" to a shopper and are entirely different
operationally, so each has its own code:

| Code | Meaning |
|------|---------|
| `INSUFFICIENT_STOCK` | The warehouse does not have the units |
| `SALE_ALLOCATION_EXHAUSTED` | Stock exists, but this sale has sold its allocation |
| `CUSTOMER_LIMIT_EXCEEDED` | This customer has hit the per-customer cap |

Overselling is prevented by a single conditional `UPDATE` whose predicate and mutation are the same
statement — no read-then-write window for a concurrent buyer to slip through — backed by a
`CHECK (reserved <= on_hand)` constraint. See
[ADR 0006](docs/adr/0006-conditional-update-prevents-overselling.md).

---

### The availability gate

Redis sits in front of every reservation as an admission gate, and it has exactly one power: **it can
refuse a request, and it can never approve one.**

Under a flash sale, once the stock is gone, the next fifty thousand requests would each open a
transaction, take a lock, run the conditional `UPDATE`, match nothing and roll back — contending with
the few requests that still have stock to claim. The gate refuses those without touching a
connection.

What it never does is decide a sale. An admitted request still goes to PostgreSQL, and the
conditional `UPDATE` still has the final say, so the cache is allowed to be wrong: too low loses a
sale until the TTL expires, too high wastes one query. Neither can oversell. If Redis is unreachable
the gate returns `UNKNOWN` and everything proceeds exactly as it did before Phase 7.

```yaml
flashcart.inventory.gate.enabled: true   # false takes it out of the path entirely
flashcart.inventory.gate.ttl: 60s        # how long any drift can survive
```

The concurrency test that proves the platform cannot oversell runs **with the gate switched on** —
an optimisation that is only safe when disabled is not safe. See
[ADR 0016](docs/adr/0016-the-gate-may-only-refuse.md).

### The waitlist

A shopper who finds a SKU sold out can queue for it — the only part of inventory a shopper calls.

```bash
# 201, with "ahead": how many are in front of you
curl -X POST localhost:18080/api/v1/inventory/waitlist -H "Authorization: Bearer $TOKEN" \
     -H 'Content-Type: application/json' -d '{"sku":"AUD-HP-001"}'

curl localhost:18080/api/v1/inventory/waitlist/mine -H "Authorization: Bearer $TOKEN"
```

When `n` units come back — received, released, **expired**, or returned from a cancelled order — the
`n` oldest waiters are told, each once, and a `BackInStock` event is published for a notifier to send.
Each shopper told also has **one unit held in their name** for ten minutes (`heldUntil` in `/mine`):
their next checkout for that SKU takes it over, and a stranger's cannot. Unused, the hold lapses and the
unit passes to the next in line. The shopper is **emailed** — locally that mail lands in Mailpit at
<http://localhost:18025> ([ADR 0046](docs/adr/0046-the-first-message-out.md)).

The same queue emails every order's story: **confirmed, on its way, delivered, cancelled** (worded by why,
including the shopper's own cancellation) and **refunded** — once each, in the order they happened,
retried through a mail outage rather than lost ([ADR 0048](docs/adr/0048-the-order-tells-its-own-story.md)).
A refund the provider would not take, recorded by an operator as paid another way
(`POST /api/v1/payment/_refunds/{order}/settled-outside`), is emailed too, with the reference the
customer's bank will show ([ADR 0050](docs/adr/0050-the-emails-that-were-not-sent.md)). See [ADR 0044](docs/adr/0044-a-queue-for-what-is-gone.md) and
[ADR 0045](docs/adr/0045-told-means-yours.md).

The email that stops being true soonest is sent first, so a restock's emails, good only while the hold lasts, go ahead
of order emails, which keep for a day. The sender keeps going while there is more to send, rather than stopping at
fifty and waiting ([ADR 0087](docs/adr/0087-what-expires-first-goes-first.md)).

## The order API

Where a checkout actually happens. Order calls catalog for prices and inventory for stock; it
duplicates neither.

| Method | Path | Notes |
|--------|------|-------|
| `POST` | `/api/v1/orders` | Place an order. **202 Accepted**, `CREATED` — the reservation settles on the bus |
| `GET`  | `/api/v1/orders/{orderNumber}` | |
| `GET`  | `/api/v1/orders` | Yours, newest first — whose is decided by the token |
| `GET`  | `/api/v1/orders/{orderNumber}/history` | Every transition, with reasons |
| `POST` | `/api/v1/orders/{orderNumber}/cancel` | Before payment, cancels and releases the hold. After payment, asks shipping whether the parcel has left |

There is deliberately **no endpoint to request payment or to record one failing.** Both were manual
in Phase 4 and are now the saga's, driven by events. Leaving them exposed would give the order
lifecycle two drivers, and the one thing worse than a saga is a saga something else can reach into
halfway through.

```bash
curl -X POST http://localhost:18080/api/v1/orders -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" -d '{"idempotencyKey":"checkout-1001","flashSaleId":null,"lines":[{"sku":"AUD-HP-001","quantity":1}]}'
```

**There is no price field in the request, deliberately.** A checkout that trusts a client-supplied
price is one anyone can discount to zero. The order service asks catalog for each SKU's
`effectivePrice` — flash sale included — and copies it onto the order line, so a historical order
still shows what was actually charged whatever has happened to the product since.

`idempotencyKey` is yours. Retrying returns the original order rather than placing a second — and if
an earlier attempt is still `CREATED`, the retry re-sends the reservation command, which is safe
because inventory is idempotent on the reservation key.

**A checkout is asynchronous.** `POST /orders` returns 202 with a `CREATED` order; inventory answers
on the bus and the saga moves it to `RESERVED` or `CANCELLED`. Watch the order, or poll it. The
trade-off — the shopper no longer gets an instant yes or no — is deliberate and is discussed in
[ADR 0012](docs/adr/0012-asynchronous-checkout.md).

Every response carries `allowedNextStates`, straight from the state machine, so a client renders the
right controls instead of keeping its own copy of rules that will drift.

### When a checkout fails

| Status | Code | Meaning |
|--------|------|---------|
| 404 | `NOT_FOUND` | A SKU is not in the catalog. Nothing was persisted. |
| 409 | `INSUFFICIENT_STOCK` / `SALE_ALLOCATION_EXHAUSTED` / `CUSTOMER_LIMIT_EXCEEDED` | Inventory refused. The order exists and is `CANCELLED`, with the reason recorded. |
| 409 | `ORDER_NOT_CANCELLABLE` | A payment is in flight; resolve it before cancelling. |
| 500 | `INVENTORY_UNAVAILABLE` | Inventory did not answer. The order stays `CREATED` — **retry with the same key**. |

That last row is the interesting one. A refusal and a timeout are different failures: cancelling on a
timeout could strand real stock, and confirming on one could promise stock nobody holds. See
[ADR 0010](docs/adr/0010-refusal-and-silence-are-different-failures.md).

### Cancelling after you have paid

Before payment, cancelling is immediate: nothing was taken, so nothing has to be given back.

**After payment it is a request, because only the warehouse can answer it.** The order moves to
`CANCELLATION_REQUESTED` and shipping is asked whether the consignment has been dispatched.

| Shipping's answer | The order | The money |
|---|---|---|
| still in the warehouse | `CANCELLED` | refunded, and the payment shows `REFUNDED` |
| already with the carrier | back to `SHIPPED`, with the refusal and its reason in the history | the charge stands |

Cancelling is possible from `SHIPPED` — which means *a consignment exists*, not that anything has
moved — and that is the window a shopper actually wants. Once the warehouse dispatches, the order
moves to `DISPATCHED` and cancelling is refused immediately, without asking shipping a question it
has already answered ([ADR 0033](docs/adr/0033-shipped-did-not-mean-shipped.md)). In the second or two an order spends in
`PAID` or `FULFILLING`, cancelling returns 409 and says to try again shortly.

This used to be one step. `PAID → CANCELLED` was a legal edge and taking it compensated nothing: the
capture stayed with the platform and the committed units did not come back, so the customer lost the
goods *and* the money, while `OrderStatus.CANCELLED` claimed in its own javadoc that both had been
returned. No test covered it. [ADR 0030](docs/adr/0030-cancelling-a-paid-order.md) has the argument,
including the one thing still deliberately not given back — the stock.

**If an answer goes missing, two backstops pick it up** — and only one of them is allowed to conclude
anything. A cancellation nobody answered is **asked again**, once per timeout, because the order
service holds no fact that would let it decide; timing out to `CANCELLED` would refund parcels
already in transit and timing out to `SHIPPED` would keep the money for goods still on a shelf. A
refund the provider refused is **retried**, up to a cap, and then given up on loudly — the payment
stays `REFUND_FAILED` and stays refundable, because giving up on retrying is not deciding the money
is not owed. [ADR 0031](docs/adr/0031-when-nobody-answers.md).

### The state machine

```
CREATED ──▶ RESERVED ──▶ PAYMENT_PENDING ──▶ PAID ──▶ FULFILLING ──▶ SHIPPED ──▶ DELIVERED

PAYMENT_PENDING ──▶ PAYMENT_FAILED      ──▶ CANCELLED          (release inventory)
RESERVED        ──▶ RESERVATION_EXPIRED ──▶ CANCELLED          (release inventory)
PAYMENT_PENDING ──▶ PAYMENT_TIMEOUT     ──▶ PAID | CANCELLED   (reconciliation decides)

SHIPPED ──▶ DISPATCHED ──▶ DELIVERED               (the parcel leaves, then arrives)

SHIPPED ──▶ CANCELLATION_REQUESTED ──▶ CANCELLED   (consignment stopped, capture refunded)
                                   ──▶ DISPATCHED  (refused; the parcel had already left)
```

Phase 4 drives `CREATED` through `PAYMENT_PENDING` and every compensation below it; `PAID` onward
arrives with payment in Phase 6. Transitions go through `OrderStateMachine`, so an illegal move —
an expiry timer firing after the charge settled — is rejected by the machine rather than by a caller
remembering to check. Since Phase 8 that is the second line of defence rather than the only one:
duplicates are caught earlier and explicitly by `processed_events`, which means the state machine
declining something now signals a real anomaly instead of routine redelivery.

Compensation is a persisted state, not a side effect: a declined payment walks
`PAYMENT_PENDING → PAYMENT_FAILED → CANCELLED`, and the history says which it was.

`DELIVERED` is the only successful terminal state, and until
[ADR 0032](docs/adr/0032-an-order-that-can-finish.md) nothing could reach it: shipping recorded a
delivery on its own row and told nobody, so every shipped order stayed `SHIPPED` forever while this
diagram drew delivery as the happy ending. Shipping now publishes `ShipmentDelivered`.
`CANCELLATION_REQUESTED` is the same idea applied to a decision this service does not get to make —
it is where the order waits while shipping answers.

---

## Payment and shipping

Neither service has an endpoint that *does* the thing it is named after. Payment is only ever
initiated by a `RequestPayment` command on the bus, and a shipment only by `CreateShipment` — so the
one operation that moves money and the one that sends real goods each have exactly one entry point.
Both expose reads.

| Method | Path | Who |
|--------|------|-----|
| `GET` | `/api/v1/payments` | Yours, newest first — no parameter names you |
| `GET` | `/api/v1/payments/{id}`, `/api/v1/payments/order/{orderNumber}` | Yours; somebody else's is `404` |
| `GET` | `/api/v1/shipments` | Yours, newest first |
| `GET` | `/api/v1/shipments/{trackingNumber}`, `/api/v1/shipments/order/{orderNumber}` | Yours; somebody else's is `404` |
| `POST` | `/api/v1/shipments/{trackingNumber}/dispatch`, `.../deliver` | **Operator** — a warehouse action |

Stopping a consignment has no endpoint either, for the same reason: it arrives as `CancelShipment`
when a customer cancels a paid order, and shipping answers on the bus with either
`ShipmentCancelled` or `ShipmentCancellationRefused`. A refund is likewise a `RefundPayment` command,
never a request — so the two operations that move money out of the platform and goods out of the
warehouse each still have exactly one way in.

An operator may add `?customerId=` to either listing to read somebody else's. Anyone else doing that
is refused with `403` rather than quietly handed their own rows, because an answer that looks like
success is worse than an error. See [ADR 0023](docs/adr/0023-a-customer-may-see-their-own.md).

### Making a payment fail on purpose

The provider is simulated and picks its outcome from the **amount's cents**, because a real sandbox
approves everything and cannot be made to time out on cue — which would leave the compensation paths,
the most valuable thing in Phase 6, untested end to end.

| Amount ends in | Outcome | What the saga does |
|---|---|---|
| `.13` | declined | `PAYMENT_FAILED` → releases the stock → `CANCELLED` |
| `.99` | provider timeout | `PAYMENT_TIMEOUT` — and releases **nothing** |
| anything else | approved | `PAID` → commits stock, books shipment → `FULFILLING` |

That middle row is the interesting one. A decline is decisive, so the stock is safe to return; a
timeout means the charge may still land, and releasing would risk selling the same unit twice and
then owing a refund. The thresholds are configurable and published on
`GET /api/v1/payment/_info`, so these docs cannot drift from the code.

### Errors

Every service returns the same envelope, so a client parses failures identically no matter which hop
produced them:

```json
{
  "timestamp": "2026-08-27T13:02:20.444486820Z",
  "status": 404,
  "code": "NOT_FOUND",
  "message": "Product 00000000-0000-4000-8000-0000000000ff not found",
  "path": "/api/v1/products/00000000-0000-4000-8000-0000000000ff",
  "correlationId": "e2e-check-003"
}
```

Clients branch on `code`, not on the status — HTTP statuses are too coarse to tell "sold out" from
"reservation expired". Validation failures add a `fieldErrors` array.

### Correlation IDs

The gateway stamps `X-Correlation-Id` on every inbound request (honouring one you supply), forwards
it downstream, and echoes it back. Each servlet service puts it in the SLF4J MDC, so one checkout
fanning out to inventory, payment and shipping produces log lines you can actually join:

```
ERROR [flashcart-catalog,d63d883f-ba11-4cb7-8d5b-a6e398283b59] ...
```

---

## The bus, the outbox, and duplicates

Persisting a state change and publishing an event are two systems, and one can fail without the
other. A crash between the two leaves an order in `PAID` that nothing was ever told about: the saga
stops, silently, and the only evidence is an order that never ships.

So nothing publishes to Kafka directly. `OutboxEventPublisher` writes the message into
`outbox_messages` **inside the caller's transaction** — the state change and the intent to publish
commit together or not at all. A scheduled relay then claims unpublished rows with
`SELECT ... FOR UPDATE SKIP LOCKED`, sends them, waits for the broker to acknowledge, and only then
marks them published. A relay that dies mid-send simply retries; the worst case is a duplicate, never
a loss.

Duplicates are then the consumer's problem, and they are certain — a rebalance alone redelivers.
Every listener claims `(event_id, consumer)` in `processed_events` and does its work in the same
transaction, so a handler that rolls back releases its claim and will be retried rather than being
recorded as done. The claim is per consumer, because several services legitimately handle the same
message and a single "seen" flag would let the first one to arrive suppress it for everyone.

```yaml
flashcart.outbox.enabled: true              # false publishes directly, for comparison
flashcart.outbox.relay.fixed-delay: PT1S    # added latency on every message
```

Both tables grow without bound today; retention is Phase 10's problem and is noted as debt in
[ADR 0017](docs/adr/0017-outbox-and-processed-events.md).

## Watching it work

Every service exposes `/actuator/prometheus`. Prometheus scrapes all seven; Grafana displays them,
with the dashboard and the alert rules provisioned from `infra/` rather than clicked together.

- **Grafana** — <http://localhost:13000> (no login; it is a laptop stack on a local port binding)
- **Prometheus** — <http://localhost:19090>
- **Alerts** — <http://localhost:19095/alerts>, newest first, or `docker compose logs alert-sink`.
  Critical alerts arrive on the `page` route, warnings on `ticket`. The sink also turns unhealthy when
  the always-firing `Watchdog` heartbeat stops, which is how a dead Prometheus or Alertmanager shows up
  ([ADR 0043](docs/adr/0043-an-alert-nobody-receives.md)).

The hand-written metrics all exist for one reason: **this platform's dangerous failures are silent by
design, and health checks answer a question nobody was asking.** The relay swallows its exceptions so
that a transient fault does not stop it being rescheduled — which means a dead relay leaves every
service reporting `UP` while nothing reaches the bus. The gate degrades to `UNKNOWN` when Redis is
gone, and the platform stays perfectly correct while doing it.

| Metric | The silence it breaks |
|---|---|
| `flashcart_outbox_oldest_age_seconds` | A relay that stopped. Queue *depth* cannot tell you this — under a flash sale a deep queue is correct; an old row never is |
| `flashcart_outbox_unpublished` | Depth, for shape. Meaningless alone, necessary next to the age |
| `flashcart_outbox_send_failures_total` | One poisoned row retried for ever, which climbs here while depth sits at one |
| `flashcart_gate_decisions_total{decision}` | `refused` is the gate's whole payoff; sustained `unknown` means Redis is gone and the gate is doing nothing |
| `flashcart_saga_transitions_total{from,to}` | Where orders actually end up, and which compensation is firing |
| `flashcart_saga_transitions_declined_total` | Since Phase 8 this should be zero — duplicates are caught earlier, so anything here is a real anomaly |

The alert rules in `infra/prometheus/rules.yml` follow the same rule: each one describes a state that
is wrong on its own terms, never a metric merely being high. A threshold nobody can justify is a
threshold that gets silenced. Each also has a test — a case that must fire and a healthy one that must
not — run by `infra/prometheus/test-rules.sh` in CI ([ADR 0042](docs/adr/0042-every-alert-went-quiet-together.md)).

Three of them watch for an attack: `RefreshTokenReused` (a stolen session, already ended), `SignInsThrottled`
(password guessing or credential stuffing) and `ResetRequestsThrottled` (the reset form used to mail a list).
All are warnings, because the defence has already acted, and a person should look at who and how. Their
counters are registered at zero at startup. A counter created on first use is born at 1, which `increase()`
reads as no change, so the first event after a restart would never fire them. See
[ADR 0061](docs/adr/0061-the-first-theft-is-the-one-that-counts.md).

Two more fire on a customer being turned away with a 503, which needs no threshold: each one is somebody
told to come back. `RequestsShedForConnections` is a service whose connection pool had nothing free, and
`UpstreamUnavailable` is the gateway answering for a service that dropped or refused the connection. At a
sale, the second is the one that fires. The dashboard's "Sign-in at sale start" row shows which, and
whether password checks were queued for the CPU at the time. See
[ADR 0073](docs/adr/0073-turned-away-is-a-fact.md).

There is deliberately **no tracing yet**. Correlation IDs already stitch a checkout together in the
logs, and a tracing backend earns its container once Phase 11 is injecting failures worth tracing —
see [ADR 0018](docs/adr/0018-metrics-answer-questions-the-logs-cannot.md).

## Under load

```bash
./load/run.sh ATOMIC_UPDATE true 100 200 2000
```

2000 shoppers arriving at once for **100 units**. The result that matters is not throughput:

| Strategy | Gate | Granted | Refused | Errors | `reserved` in PostgreSQL |
|---|---|---|---|---|---|
| `ATOMIC_UPDATE` | on | 100 | 1900 | 0 | 100 |
| `ATOMIC_UPDATE` | off | 100 | 1900 | 0 | 100 |
| `PESSIMISTIC_LOCK` | on | 100 | 1900 | 0 | 100 |
| `PESSIMISTIC_LOCK` | off | 100 | 1900 | 0 | 100 |

Every configuration sold exactly 100 units, and every rejected buyer got a clean `409` rather than a
timeout. That is the platform's whole thesis, tested under the only conditions that could disprove it.

**There is deliberately no throughput ranking here.** Run-to-run variance inside a single
configuration spans 271–460 req/s, wider than any gap between configurations, so this hardware cannot
tell them apart — and a table with a winner in it would be a ranking of which run got a quieter
machine. [ADR 0019](docs/adr/0019-measure-or-say-you-cannot.md) explains why the absence of a number
is the honest artefact, and retires a figure Phase 7 quoted too confidently.

The load run found two real defects anyway. Deliberate load-shedding was surfacing as `500` when it
should be `503` with `Retry-After` — a client cannot tell "we are overloaded, retry" from "we are
broken" — and the harness itself miscounted three times before it told the truth, because a repeated
`reservationKey` is answered idempotently with `201` and k6 counted every replay as a sale. `run.sh`
now fails the run when its own tally disagrees with the database.

Full detail, including the retention policy for the Phase 8 tables, is in
[docs/load-testing.md](docs/load-testing.md).

**And when the sale opens, everyone signs in at once.**

```bash
./load/sign-in.sh 3000 0    # 3,000 shoppers, nobody mistypes
./load/sign-in.sh 1000 5    # 1,000 shoppers, 5% mistype once first
```

All of them arrive from one address, as people behind an office or a carrier's NAT do. Two things broke.
With everyone hashing at once, the user service's connection pool ran dry while the database sat idle, and 40–90
of 3,000 shoppers with the right password were turned away. The gateway also reported the overload as a `500`.
Password checks are now capped at the core count, and the gateway answers with `503` and `Retry-After`. That made
shedding at 3,000 rare, not impossible: across later runs, `main` shed 8–801 of 3,000 on this machine. See
[ADR 0071](docs/adr/0071-everyone-signs-in-at-once.md). And when 5% mistyped, the per-client throttle locked out
31–40% of everyone behind the address, right passwords included. An address is now credited for the
established accounts that get in from it, and since then 1,000 of 1,000 get in. See
[ADR 0072](docs/adr/0072-an-address-earns-its-typos.md).

The refusals that were left came from the gateway. Its HTTP client opened a new connection for every request
in flight: 3,594 at once to a user service with 200 threads and an accept queue of 100. The kernel reset
the overflow after half a minute. The gateway now holds at most 500 connections per service, and the excess
waits at the gateway, where the dashboard shows it. Since then, 4,000 and 6,000 shoppers have all got in. A
request still waiting after 45 seconds is answered `503`. See
[ADR 0074](docs/adr/0074-the-gateway-was-the-flood.md).

**Then everyone checks out.**

```bash
./load/checkout.sh 3000 3000    # 3,000 shoppers, enough stock for all of them
./load/checkout.sh 3000 300     # 3,000 shoppers for 300 units
```

Every shopper signs in, all of them order at the same moment, and each watches their order until it ships
or is cancelled. Then the run checks orders, payments, parcels, stock, outboxes and dead letters across five
services against each other and against what each shopper was told. It fails if anything is oversold or stuck, or if
anybody was turned away. The books were always right, but the saga was slow. The outbox relay sent one message at a
time, one batch a second, so 3,000 orders took five minutes to settle and most shoppers gave up watching. It now
sends a batch at once and drains while behind, and the same sale settles in about two minutes.

Two races came to light after that. The gateway reused connections Tomcat was closing after 60 idle seconds, and an
empty pool opened 500 connections into an accept queue of 100. The gateway now retires idle connections at 30
seconds, every service queues 1,000, and `scripts/connection-limits-check.py` keeps the two in step. See
[ADR 0076](docs/adr/0076-everyone-checks-out-at-once.md).

**And when a sold-out item comes back, the queue decides who gets it.**

```bash
./load/waitlist.sh 3000 1000 10 1000   # 3,000 waiting, 1,000 units, 10% never come back, 1,000 strangers
```

Everyone queues for a sold-out SKU, the units land, and the oldest waiters are told and hold one each. A share never
comes back, so their holds have to lapse down the line. Shoppers who never queued try to buy the moment it lands.
The run checks that nobody was told out of turn, nothing was oversold, no stranger was served while the queue had
takers, every told shopper who came back was served, and there was one email each. The queue was right from the
start. The rush at the restock was not. It emptied the order service's connection pool and left eleven orders
committed without the command that starts their saga. The order and its command now commit together. See
[ADR 0078](docs/adr/0078-the-queue-decides-who-gets-it.md).

Telling a thousand waiters takes seconds, and each hold's clock used to start before any of them could see it. A hold
now runs its whole time from the moment the delivery commits, and the run fails if a told shopper had more than five
seconds less than the full hold when they asked the look that showed it. See
[ADR 0083](docs/adr/0083-the-clock-starts-when-you-can-see-it.md).

The 3,000-waiter run seemed to stop fitting this machine in December. It had not: the runs that failed used a
one-minute hold, and the one that passed used the harness's default of two minutes. At two minutes it still serves
every unit to a told shopper, though order now sheds some checkouts with a 503 that the test does not retry. See
[ADR 0084](docs/adr/0084-the-run-that-stopped-fitting-had-half-the-hold.md).

A told shopper whose order is shed with a 503 and `Retry-After` now sends it again with the same idempotency key, as
a shopper's app would, up to five tries. The run reports how many orders were sent again. See
[ADR 0085](docs/adr/0085-a-shed-checkout-comes-back.md).

## Who is asking

```bash
# register, then sign in
curl -X POST localhost:18080/api/v1/users -H 'Content-Type: application/json' \
  -d '{"email":"you@example.test","password":"a-sufficiently-long-password","displayName":"You"}'

TOKEN=$(curl -s -X POST localhost:18080/api/v1/users/sessions -H 'Content-Type: application/json' \
  -d '{"email":"you@example.test","password":"a-sufficiently-long-password"}' | jq -r .accessToken)

curl -H "Authorization: Bearer $TOKEN" localhost:18080/api/v1/orders
```

Until the user service was built, `customerId` was a string the **client** put in the request body.
That is not an unfinished feature so much as an open door: anyone could place an order as anyone, read
a stranger's order history by changing a query parameter, and cancel their order — during a flash
sale, to their own benefit.

It is the same mistake [ADR 0011](docs/adr/0011-order-owns-no-prices.md) rejected for prices in Phase
4: **the caller does not get to declare facts the platform is responsible for.** Prices were caught at
the time. The customer was not.

Now the user service issues a signed token whose subject is the customer id, and `customerId` is gone
from `PlaceOrderRequest` entirely.

| | |
|---|---|
| Checkout with no token | `401` |
| Reading someone else's order | `404` — not `403`, which would confirm it exists |
| Cancelling someone else's order | `404` |
| Wrong password vs unknown email | identical `401 INVALID_CREDENTIALS`, and identical timing |

**Both the gateway and the order service verify the token**, which looks redundant and is not. Compose
publishes every service on its own host port — the Swagger UI link above is `:18081` — so anything
that can reach the gateway can reach the order service on `:18082` directly. A gateway-only check
would be authentication with an opt-out. The gateway refuses early, which is the same instinct as
shedding load before it costs a connection; the service that must not be wrong about who is buying
checks for itself:

```
$ curl -X POST localhost:18082/api/v1/orders -H 'X-Customer-Id: someone-else' ...
401
```

### Staying signed in, and signing out

An access token lasts **fifteen minutes**. Sign-in also returns a `refreshToken` that lasts thirty days from
its last use. Exchange it for a new pair before the access token runs out:

```bash
curl -X POST localhost:18080/api/v1/users/sessions/refresh -H 'Content-Type: application/json' \
  -d '{"refreshToken":"<from sign-in or the last refresh>"}'
```

Each refresh token works **once** and comes back replaced. If one that was already used is presented again
more than ten seconds later, someone else has a copy, so the whole session ends. Within those ten seconds it
is two tabs racing: the loser gets 401, should re-read the new token and retry, and the session stands
([ADR 0065](docs/adr/0065-two-tabs-are-not-a-thief.md)). `POST /api/v1/users/sessions/sign-out` with a refresh
token ends that session. `POST /api/v1/users/me/sign-out-everywhere` with the current `password` ends all of
them, and so do a password reset and closing the account. It asks for the password, under the sign-in
throttle, so a stolen access token cannot keep its owner signed out
([ADR 0079](docs/adr/0079-a-stolen-token-cannot-sign-you-out.md)). Every service verifies access tokens itself, so none can be withdrawn. What
is withdrawn is the next one, so every session ends within fifteen minutes. A refresh reads the account
again, so a granted or revoked staff role takes effect within the same window. See
[ADR 0059](docs/adr/0059-a-session-ends-within-fifteen-minutes.md).

To change a password you know, `POST /api/v1/users/me/password` with `currentPassword` and `newPassword`.
The current password is checked under the sign-in throttle. Every session ends, including this one's refresh
token, and the response is a new session to carry on with. The owner is emailed that the password changed.
See [ADR 0063](docs/adr/0063-changing-a-password-you-know.md).

### Guessing a password

Failed sign-ins are limited three ways: **5 per 15 minutes** for one account from one client, **30 per 15
minutes** from one client across any accounts (credential stuffing), and **50 per hour** for one account
from anywhere. The per-client limit grows by one for every established account, at least a day old, that
signed in successfully from that client in the window, up to 300 more. Many shoppers behind one office or
carrier address are then not locked out by each other's typos, and a stuffer, whose guesses mostly fail,
earns almost nothing. See [ADR 0072](docs/adr/0072-an-address-earns-its-typos.md). Past a limit the answer is `429 TOO_MANY_ATTEMPTS` with `Retry-After`, even for the right
password, and before BCrypt runs. A success clears that client's count for the account. An address with
no account is throttled exactly like one with an account, and the table keeps only hashes. The client is
the gateway's own `X-Forwarded-For` entry, the right-most one, so a guesser cannot pick a new address for
each try. See [ADR 0058](docs/adr/0058-a-guess-costs-more-than-a-hash.md).

### Forgetting a password

```bash
curl -X POST localhost:18080/api/v1/users/password-reset -H 'Content-Type: application/json' \
  -d '{"email":"you@example.test"}'
# the email arrives in Mailpit, http://localhost:18025, with a link carrying a token
curl -X POST localhost:18080/api/v1/users/password-reset/confirm -H 'Content-Type: application/json' \
  -d '{"token":"<from the email>","newPassword":"a-sufficiently-long-password"}'
```

**Asking says nothing about whether the address has an account**: always 202, and the same body. The
link works once, for thirty minutes. The token is never stored: the email queue holds only the reset's
id, the token is minted as the email is sent, and only its hash is kept. Neither a database reader nor
support's view of a customer's emails ever holds a working link. Tokens already issued for signing in
are not revoked by a reset. See [ADR 0057](docs/adr/0057-a-forgotten-password-is-not-a-lost-account.md).

A reset also lifts the account-wide sign-in lockout an attacker may be holding, and emails the owner that
the password changed, so a reset that was not theirs does not go unseen. See
[ADR 0062](docs/adr/0062-the-gaps-between-the-pieces.md).

One client may ask for **10 resets an hour**, whatever the addresses, so the form cannot be used to make
the platform email strangers. Past that, `429 TOO_MANY_ATTEMPTS` with `Retry-After`. Every request counts,
including those for addresses with no account, so the limit says nothing about who has one. See
[ADR 0060](docs/adr/0060-the-reset-form-is-not-a-mailing-list.md).

### Downloading your data

```bash
for service in user order payment shipping inventory; do
  curl -OJ "localhost:18080/api/v1/$service/_export/mine" -H "Authorization: Bearer $TOKEN"
done
```

Each service hands over what it holds about you as a JSON file: your profile and addresses, the emails we
kept, your sessions and password resets, your orders with their history, payments, parcels, waitlist places
and held stock, and when staff looked. It takes five calls because five services hold it, and one being down
costs only that one file. The token decides whose data comes back, and the request names nobody.

**Some things are deliberately left out.** There is no password or token hash and no working reset link. Mail-server
errors and retry counts are about our mail rather than you. Who on staff looked, or changed a role, stays with
support. **Download before closing an account:** closing erases who you were, and the user service then has
nothing to give you. See [ADR 0066](docs/adr/0066-your-data-as-a-file.md).

**You are emailed when it happens.** Every file is announced on its service's events topic, and the user service
emails the account "A copy of your FlashCart data was downloaded", once an hour however many files were taken.
If it wasn't you, someone is signed in as you, and the email says what to do. See
[ADR 0080](docs/adr/0080-a-download-is-not-a-secret.md).

### Closing an account

```bash
curl -X POST localhost:18080/api/v1/users/me/close -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"password":"a-sufficiently-long-password"}'
```

**Closing erases who the account was, and keeps what it did.** The email, name, password and addresses
are gone, and so are the emails kept about it. Orders, payments and parcels stay as the records they
are, under an id that no longer leads to anyone: no other service ever held a name or an address. The
password is asked for again, so a token alone cannot close an account. The address can be registered
again as a new account. Staff roles are revoked on the record, in `role_grants`.

Tokens issued before closing still verify until they expire, because each service checks them itself.
So `AccountClosed` goes out on the bus: the order service refuses checkouts from that account, and
inventory takes it out of every waitlist, passes any unit held for it to the next in line, and refuses
it new places. See [ADR 0053](docs/adr/0053-closing-an-account.md) and
[ADR 0054](docs/adr/0054-a-closed-account-cannot-queue.md).

### Operators

Receiving stock, adjusting a ledger, creating an allocation and dispatching a parcel need more than an
account. **Being signed in makes somebody a customer, not a warehouse** — those need a staff role
([ADR 0022](docs/adr/0022-being-signed-in-is-not-being-a-warehouse.md)): `WAREHOUSE`, `CATALOG` or
`SUPPORT` for the three jobs, or `OPERATOR`, which can do all of them
([ADR 0038](docs/adr/0038-one-role-did-too-much.md)).

```bash
TOKEN=$(./scripts/operator-token.sh)   # seeded development operator
curl -X POST localhost:18080/api/v1/inventory/stock -H "Authorization: Bearer $TOKEN" ...
```

| | |
|---|---|
| Anonymous receiving stock | `401` |
| A **shopper** receiving stock | `403` — a valid token, the wrong power |
| Operator receiving stock | `201` |
| Anonymous reading `GET /stock/{sku}` | `200` — availability stays public |
| Anonymous reading `GET /stock/{sku}/movements` | `401` — and public stops exactly one segment deep |
| Shopper's token straight to `inventory:18085` | `403` — the services check for themselves |
| A **shopper** reading their own payment or parcel | `200` — it is theirs |
| A **shopper** reading somebody else's | `404` — not `403`, which would confirm the id is real |
| A **shopper** naming another customer with `?customerId=` | `403` — refused, not quietly given their own |
| A **shopper** dispatching their own parcel | `403` — watch it move, do not move it |

Inventory, payment and shipping are **default-deny**: the filter protects everything not explicitly
declared public, so an endpoint added tomorrow is closed until somebody decides otherwise. A service
that lists what to protect forgets one and ships it open; only one direction of that mistake is
survivable.

There are **three** categories, not two, and the middle one is the one to be careful with:

| | |
|---|---|
| public | no token — availability, `_info`, actuator |
| signed in | any valid token, **and the handler checks whose row it is** — your own payment or parcel |
| operator | everything else, still the default |

Passing the filter is the whole check for the first and third. It is not for the middle one: a path
listed there without an ownership check in its handler is wide open and looks perfectly configured.
That is why the tests for it are mostly about what a *second* customer cannot see. See ADR 0023.

**Where the operator comes from.** The account is seeded by `db/seed/V900__development_operator.sql`,
a location only the `demo` profile puts on the Flyway path — the same convention the catalog uses for
its demo rows. Compose sets that profile, so `docker compose up` gives you an operator the harnesses
can sign in as. **Anything that does not ask for the profile by name has no operator account at
all**, and the user service logs an error at startup if it finds that row while the profile is off.
Its password is in the repository and is meant to be: it is a development credential, and the point
of the profile is that it cannot arrive anywhere it was not requested. See
[ADR 0024](docs/adr/0024-the-development-operator-is-not-schema.md).

**Making somebody staff in a real deployment.** There is no endpoint for it, deliberately. Use the
script, which grants the narrowest role the job needs and records who granted what, and why:

```bash
scripts/grant-role.sh grant  alex@example.com WAREHOUSE --reason "joins the warehouse team"
scripts/grant-role.sh revoke alex@example.com WAREHOUSE --reason "moved to merchandising"
# OPERATOR can do everything, so it is refused without saying so:
scripts/grant-role.sh grant  alex@example.com OPERATOR --break-glass --reason "incident 42, until 18:00"
```

It accepts only roles that exist — the database refuses anything else too — and writes
`role_grants` in the same transaction as the change. The new role takes effect at the account's next
sign-in. Point it at a database other than the compose stack's with `DATABASE_URL`. See
[ADR 0047](docs/adr/0047-staff-roles-on-the-record.md).

**Every operator read of somebody else's data is recorded.** Order, payment, shipping, user and inventory each keep an
`operator_access_log` in their own database: who looked, whose data it was, what they looked at, and
the correlation id that ties it to the logs and the trace. A customer reading their own is not
recorded — that is the ordinary path, and auditing it would bury the rows that matter.

The insert goes to the same database the read came from, so recording adds no dependency the read did
not already have — and if it cannot be written, the read fails rather than quietly serving unseen.
See [ADR 0025](docs/adr/0025-record-what-an-operator-reads.md).

```sql
-- who has read this customer's data
select operator_id, action, resource_id, read_at
from operator_access_log where customer_id = ? order by read_at desc;
```

**The customer can see it too: that staff looked, and when, but not who.** Each service answers for its
own log at `GET /api/v1/{order,payment,shipping,user,inventory}/_access-log/mine`, with any signed-in token. The
token decides whose entries come back, and the request names nobody. Each entry says what was looked at,
in words ("A member of staff viewed one of your payments"), and when. It leaves out the staff member's
id and the correlation id. Support can still see who, from their own reader. See
[ADR 0056](docs/adr/0056-a-customer-sees-that-staff-looked.md).

```bash
curl localhost:18080/api/v1/payment/_access-log/mine -H "Authorization: Bearer $TOKEN"
```

**And it is visible, not just recorded.** `flashcart_operator_reads_total{action}` puts operator
access on the dashboard beside the outbox and the gate — because a row in a table nobody queries is
not visibility, and ADR 0018's whole idea is that these metrics are a list of the platform's
silences. There is deliberately **no threshold** on it: how much operator reading is normal is a
business fact, not a fault.

What does alert is `flashcart_operator_read_record_failures_total`, which can only be non-zero when
the log is unwritable — meaning the service is refusing operator reads rather than serving one
unrecorded. That is wrong on its own terms, and from outside it would otherwise look like an
unexplained rise in 500s. See [ADR 0029](docs/adr/0029-an-operator-read-was-a-silence.md).

**How long those records are kept is a setting, and it is empty on purpose.**
`flashcart.audit.retention` deletes nothing until somebody names a window — a default that quietly
destroyed a year of audit history would be that decision made by nobody. Compose sets `P365D`, which
is a worked example rather than a default. Leave it unset and the service says so once at startup,
with the row count, so unbounded growth is something you chose rather than something you missed. See
[ADR 0026](docs/adr/0026-deleting-an-audit-record-is-a-decision.md).

**Support can see what a customer was emailed.** "Did you ever tell me about my refund?" is answered
from the email queue itself: every email the platform meant to send, newest first, with whether it was
sent, is still being retried and what the mail server last said, or was skipped and why. Name the
customer by the email address they give you. Support only, and recorded like every other staff read.
See [ADR 0051](docs/adr/0051-support-can-see-what-we-told-them.md). That covers ninety days: sent and skipped
emails are deleted once the event they were about is older than `flashcart.notices.retention` (`P90D`),
which must be longer than the one-day shelf life. A notice is also what stops an email going out twice,
and only an announcement already too old to send is safe to forget
([ADR 0052](docs/adr/0052-forgetting-an-email-safely.md)).

```bash
curl "localhost:18080/api/v1/user/_notices?email=shopper@example.test" -H "Authorization: Bearer $SUPPORT"
```

Each email carries its `key`, and support can **send it again** with
`POST /api/v1/user/_notices/{key}/resend`, but only an email that is still true. Order emails and "password
was changed" can always go again. A back-in-stock email can go only while its hold lasts. A reset link is
never resent: the customer asks for a new one. Nothing goes to a closed account. A stuck email is retried at
once. A sent or skipped one is queued again as a new email, so the original keeps its history. Every resend
is recorded, and the customer sees it in their own access log. See
[ADR 0064](docs/adr/0064-sending-it-again.md).

**An operator may read another customer's order, and not cancel it.** Reading discloses facts the
payment and parcel already expose — the customer, the order number, the amount, the shipped lines —
so refusing it withheld a flash-sale id while leaving support unable to answer "where is my order".
Cancelling discloses nothing and destroys something, so it stays the customer's alone. Both reads are
recorded. See [ADR 0028](docs/adr/0028-looking-is-not-acting.md).

**What is still open, said plainly.** Per-service ports are still published, so each service checks
for itself rather than trusting the gateway. And "who read my data" is one `GET .../_access-log` per
service, five of them now, for support and for the customer alike, because each service keeps its own log.
Inventory is the fifth: the warehouse's read of a customer's reservations is recorded like any other, and
support reads that log rather than the warehouse. See
[ADR 0067](docs/adr/0067-the-warehouses-read-goes-on-the-record.md). Opening one reservation by its key is
recorded too, under that key, so the customer sees which one
([ADR 0082](docs/adr/0082-opening-one-is-reading-it.md)).

## Breaking it on purpose

```bash
./chaos/inject.sh [redis|kafka|inventory|catalog|all]
```

Each scenario kills something real and then asserts what an ADR claims must still be true. The
assertions are the point — this is not a demonstration that things fall over, it is a check that the
platform fails the way it says it does. The rule across all of them: **nothing may oversell, and
nothing may be lost.** A scenario may refuse buyers, stall a saga, or return `503`. It may not sell a
unit twice or swallow a committed message.

| Scenario | The claim under test |
|---|---|
| Redis dies mid-sale | [ADR 0016](docs/adr/0016-the-gate-may-only-refuse.md) — the gate may only refuse, so losing it costs throughput and nothing else |
| Kafka dies with messages queued | [ADR 0017](docs/adr/0017-outbox-and-processed-events.md) — nothing is lost, and the relay drains on recovery |
| Inventory dies mid-saga | The command waits on the topic; `processed_events` decides whether it was already applied |
| Catalog dies during checkout | [ADR 0010](docs/adr/0010-refusal-and-silence-are-different-failures.md) — a silence is not a refusal, so refuse cleanly and strand nothing |

A service that comes back is not always where it was: Docker can give a restarted container a new address. The
gateway keeps a service's address for at most five seconds (`GATEWAY_DNS_CACHE_MAX_TTL`). Before that cap, it kept
the address for the 600-second TTL Docker's DNS hands out. After the user service crash-looped onto a new address,
every request through the gateway was refused for nine minutes after the service was healthy again. See
[ADR 0075](docs/adr/0075-the-gateway-remembered-the-old-address.md).

## Following one checkout

Zipkin is on <http://localhost:19411>. A single checkout is **one trace across five services** —
gateway → order → inventory → payment → shipping and back — including the Redis `evalsha` where the
gate runs its Lua script.

That is harder than it sounds, and the reason is the outbox. It deliberately separates deciding to
publish from publishing, so the send happens later, on another thread, possibly after a restart —
which is exactly what cuts a trace in half. The `traceparent` is therefore captured into the outbox
row at queue time and replayed onto the record when the relay finally sends.

**Every trace is kept by default.** `TRACE_SAMPLING=0.1 docker compose up -d` keeps one in ten, set
for all seven services at once, so a trace kept at the gateway is kept everywhere it goes. A dropped
trace stays dropped across the outbox hop as well
([ADR 0049](docs/adr/0049-loose-ends.md), [ADR 0055](docs/adr/0055-the-sampling-rate-reaches-the-stack.md)).

Zipkin keeps the newest 50,000 spans in memory and drops older traces, so a load run no longer fills its heap. If
anything else does, it exits and Docker starts it again, rather than sitting unhealthy until someone notices
([ADR 0086](docs/adr/0086-a-full-heap-is-a-crash.md)).

The services send their traces in OpenTelemetry's own format, OTLP. The image is the Zipkin project's server with its
OTLP module added, because the plain one does not read that format, and OpenTelemetry no longer publishes an exporter
for Zipkin's ([ADR 0089](docs/adr/0089-the-reason-to-wait-is-gone.md)).

The relay's Kafka template is deliberately **not** observation-enabled. Producer instrumentation
injects whatever context the relay thread is in — its own scheduled tick — and would overwrite the
buyer's trace with the sweeper's. See [ADR 0020](docs/adr/0020-a-trace-must-survive-the-outbox.md).

**The hop itself is a span.** The relay opens `outbox relay <topic>` around the send, starting when
the row was queued, so the wait between deciding to publish and publishing is labelled rather than
being a hole in the waterfall. The consumer parents on it, so the chain reads
buyer → relay → consumer. A real one from this stack:

```
outbox relay flashcart.inventory.commands   709 ms   PRODUCER
  parent: http post /api/v1/orders
  flashcart.outbox.queued_ms = 698          attempts = 0
  child:  flashcart.inventory.commands process  [flashcart-inventory]
```

698 of those 709 milliseconds were queue time, which answers the question the gap used to raise: the
relay was not slow, it was asleep, and the poll interval is the thing to change. See
[ADR 0027](docs/adr/0027-the-outbox-hop-is-a-span.md).

## Building and testing

```bash
./mvnw verify
```

Two tiers, deliberately separated:

- **Unit and slice tests** (`*Test`, surefire) — no Docker, no network. The fast loop.
- **Integration tests** (`*IT`, failsafe) — real PostgreSQL via Testcontainers, driven over real
  HTTP. Not H2: the schema leans on `timestamptz`, `numeric(12,2)`, partial indexes and check
  constraints, and an in-memory dialect that quietly accepts different semantics would give a green
  build for a schema that exists nowhere real.

```bash
./mvnw verify -DskipITs   # skip the Docker-dependent tier
```

CI runs both tiers, then builds all seven images, brings the whole compose stack up, and smoke-tests
it through the gateway — because a green unit suite proves nothing about the routing table.

**Tests are safe to run with the stack up.** Each service's `application.yml` defaults to the stack's
ports, so each has `src/test/resources/config/application.yml` pointing Kafka and PostgreSQL at port 1
instead, with listeners and topic declaration off. A suite that needs either brings a Testcontainers one.
Without that, a test run joined the running stack's consumer groups and published into its topics, and
every test stayed green. `scripts/test-isolation-check.py` fails the build if a module loses the file. See
[ADR 0070](docs/adr/0070-a-test-run-is-not-a-customer.md).

---

## Stack

| | |
|---|---|
| Java | 21 |
| Spring Boot | 4.2.1 |
| Spring Cloud | 2026.0.1 (Gateway 5.1.1) |
| PostgreSQL | 17 |
| Redis | 7 |
| Kafka | 3.9 (KRaft, no ZooKeeper) |
| Migrations | Flyway |
| Metrics | Micrometer → Prometheus 3, Grafana 11 |
| Tracing | Micrometer Tracing → OpenTelemetry → OTLP → Zipkin 3 |
| Tests | JUnit 5, AssertJ, Testcontainers 2 |

Boot and Spring Cloud move together: each Spring Cloud release pins the Boot version it was tested with, and the
gateway is load-bearing enough to stay on that pairing. Before raising either, read `<spring-boot.version>` in the
Spring Cloud release's own pom. See [ADR 0089](docs/adr/0089-the-reason-to-wait-is-gone.md).

---

## Roadmap

| Phase | Scope                                       | Status |
|-------|---------------------------------------------|--------|
| 1     | Architecture + service skeletons            | ✅     |
| 2     | Catalog                                     | ✅     |
| 3     | Inventory: reservations, locking, expiry    | ✅     |
| 4     | Orders + the state machine                  | ✅     |
| 5     | Kafka event architecture                    | ✅     |
| 6     | Payment + saga                              | ✅     |
| 7     | Redis + concurrency                         | ✅     |
| 8     | Outbox + idempotency                        | ✅     |
| 9     | Observability                               | ✅     |
| 10    | Load testing                                | ✅     |
| 11    | Failure injection                           | ✅     |
| 12    | Documentation + architecture diagrams       | ✅     |

Each phase deliberately leaves seams for what follows: the order state machine and the event
contracts already live in `flashcart-common` and are unit-tested, every service already has its own
database, and Redis and Kafka are already running with nothing yet using them.

Phase 3 leaves two in particular. Reservation expiry is where Phase 5 will publish
`ReservationExpired` so the order service can move its own state machine; and the
`ATOMIC_UPDATE` / `PESSIMISTIC_LOCK` strategy switch exists so Phase 10 can measure the two under
load, and Phase 7 could measure Redis against both, rather than anyone asserting which is faster.
