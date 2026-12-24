# 0088 — One question, one statement

**Status:** Accepted · **Date:** 2026-12-24 · **Phase:** post-roadmap · **Follows up a change set aside in [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md)**

## Context

Everyone in a waitlist watches their place. `GET /api/v1/inventory/waitlist/mine` is asked every two seconds by every
waiter, so at a restock it is the busiest request inventory serves: about 700 a second at 3,000 waiters.

Answering it took a statement for the shopper's entries, and then another for each entry: a count of who is ahead, or a
read of the hold. That second read loaded the whole reservation to use one column. Each statement is a round trip made
while holding one of the pool's thirty connections, which the restock and the checkouts need too.

Thread dumps from a 3,000-waiter run showed a second cost. Of about 25 threads holding a connection, 10 were waiting
for one lock inside Spring Data: the cache it consults on every call to a query method derived from its name, such as
`findByCustomerIdOrderByCreatedAtDesc`. The method the poll called was one.

This was built on 2026-12-16 while hunting for why that run failed. It was not the reason, so
[ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md) set it aside to be decided on its own merits.

## Decision

**The poll is one statement.** `WaitlistRepository.poll` reads a shopper's entries, newest first, and in the same
statement the place of each one still waiting and the live hold of each one told. It is a written query, so it does
not go through the cache for derived ones.

What the shopper sees does not change. The place is the same count as before. A hold shows only while it is held and
has not lapsed.

**Not chosen: caching the place.** Every place moves whenever anyone ahead is told or leaves, so a cache would be wrong
exactly when shoppers are watching most closely.

## Verified

- **`WaitlistIT`, 28 tests, 2 of them new.**
  - The poll shows each queue as it is: newest first; a place and no hold while waiting; a hold and no place once told;
    and no hold once it has lapsed, both before the sweeper has seen it and after.
  - A poll by a shopper in three queues is one statement, counted on that poll's own session.
- **Mutation testing, 9 mutants, all killed.**
  - Eight on the query: the place counting other items, those already told, or the shopper; a place given to someone
    already told; a hold shown after it ended, or after it lapsed; oldest first; and another shopper's queues.
  - The ninth puts the old code back. Only the one-statement test catches it.
- **The plan**, on a throwaway PostgreSQL with 3,000 waiting and 51,000 reservations: an index at every step, 0.4 ms.
- **At 3,000 waiters, one run each on 2026-12-16:** a poll took 178 ms in inventory with this change and 391 ms on
  `main`, each in its worst minute.

## Consequences

- A poll costs one round trip, however many queues a shopper is in.
- The place is counted in two queries now, this one and `countAhead`, which joining still uses. A change to what
  "ahead" means has to be made in both.

## What this leaves open

- **One run each is thin evidence for the timing.** Runs at that size vary a lot on this machine, and the two were not
  polled equally hard: 867 polls a second on `main`, 476 with this change. The fewer round trips are certain; the size
  of the saving is not.
- **It does not make the pool last longer at 3,000 waiters.** In the same two runs, connections were held for 45 ms on
  average with this change and 41 ms without. The machine's CPU was the limit
  ([ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md)).
