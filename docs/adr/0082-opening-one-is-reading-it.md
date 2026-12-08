# 0082 — Opening one is reading it

**Status:** Accepted · **Date:** 2026-12-08 · **Phase:** post-roadmap · **Closes a gap named in [ADR 0067](0067-the-warehouses-read-goes-on-the-record.md)**

## Context

[ADR 0067](0067-the-warehouses-read-goes-on-the-record.md) put the warehouse's listing of a customer's reservations
on the record, and left one read off it. `GET /api/v1/inventory/reservations/{reservationKey}` returns a single
reservation: whose it is, what was held and how many. The warehouse and operators can make it, and it was recorded
nowhere. So the customer's "when staff looked" list ([ADR 0056](0056-a-customer-sees-that-staff-looked.md)), and
support's view of who looked ([ADR 0034](0034-who-read-my-data.md)), both missed it.

Every other service already records opening one thing as well as listing them: `READ_ORDER` beside
`READ_ORDER_LIST`, `READ_SHIPMENT` beside `READ_SHIPMENT_LIST`, and likewise for payments. Inventory had only the
listing.

The work was begun by another session on 6 November and left as a WIP commit (`20a3a2d`). This takes that commit
onto today's `main`, checks it, and finishes it.

## Decision

Opening one reservation is recorded as `READ_RESERVATION`, with the reservation's key as the resource. The customer
sees it as "A member of staff viewed one of your reservations", with the key, so they can tell which.

- **Looked up, then recorded, then answered.** The listing is recorded before its query, because the request names
  the customer. Here only the reservation knows whose it is, so it is read first. Nothing has left the service by
  the time the record is written. If the record cannot be written, the request fails with nothing about the
  reservation in the answer.
- **An unknown key records nothing.** It is a 404, and nobody's data was there to read.
- **Staff opening their own reservation is not recorded**, as for the listing: a member of staff reading their own
  is a customer reading their own.
- **The same roles as before.** The warehouse and operators can open one; shoppers and support get 403, and a
  refused request records nothing. Who should be able to make this read is ADR 0067's other open question, and this
  does not settle it.
- **Nothing in the platform calls this read except tests.** No service or harness calls it, so recording it adds no
  rows that nobody asked for.

The CI step from ADR 0067 now also opens one of the CI shopper's real reservations through the gateway. It checks the
row in inventory's database, and that both support and the shopper see the read, the shopper without a staff id.

## Considered and not chosen

- **Recording before the lookup, with the customer filled in afterwards.** That would record a read of an unknown
  key as a read of nobody, a row that says nothing. It would also need a second write.
- **Going through `CustomerDataAccess`**, as the other services do. ADR 0067 explains why inventory does not: that
  check would refuse the warehouse, which is the role this read belongs to.

## Consequences

**Good.** Every staff read of a customer's reservations is on the record, the single one and the list. Inventory
now records the same pair of reads the other services do.

**Still open.** Whether the warehouse needs a customer's whole list, or support should make these reads instead
([ADR 0067](0067-the-warehouses-read-goes-on-the-record.md)).

## Verified

- Tests, in `OperatorAccessLogIT`, from the WIP and kept as written:
  - the warehouse, and an operator, opening one reservation each write one row, naming the reader, the action, the
    key and the customer, with a correlation id;
  - an unknown key gets 404 and records nothing;
  - staff opening their own records nothing;
  - with the log's table gone, the request fails with nothing about the reservation in the answer;
  - a shopper and support get 403, and a forged token 401, with nothing recorded;
  - the customer's own view shows the read, its key and its description, and no staff id.
- Mutations, all 7 caught: the read not recorded; recorded under the reader instead of the customer; recorded without
  its key; recorded as the listing; staff opening their own recorded; a recording failure swallowed; the
  description missing from the customer's view.
- Live, through the gateway on the compose stack, with the seeded warehouse, support and a new shopper:
  - the warehouse created stock and a reservation for the shopper, then opened it: 200, the shopper's reservation
    with its line, and one `READ_RESERVATION` row under its key, naming the warehouse account;
  - an unknown key got 404 and no row;
  - the shopper and support got 403, with no row added;
  - support saw the read with its key, and the shopper saw "A member of staff viewed one of your reservations",
    with the key and no staff id.
