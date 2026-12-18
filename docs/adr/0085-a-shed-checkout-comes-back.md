# 0085 — A shed checkout comes back

**Status:** Accepted · **Date:** 2026-12-18 · **Phase:** post-roadmap · **Closes a gap named in [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md)**

## Context

When a service has no database connection free in time, it sheds the request. The answer is a 503 with
`Retry-After: 1`, and every service has done this since Phase 10 ([ADR 0019](0019-measure-or-say-you-cannot.md)).
The gateway does the same when its own pool to a service is full ([ADR 0074](0074-the-gateway-was-the-flood.md)).
Both answers mean "come back". Placing an order is safe to repeat: the same idempotency key answers 202 with the order
already there.

`load/scripts/waitlist.js` did not come back. A told shopper whose order was shed counted as refused, and their hold
lapsed and passed down the line. In the two-minute 3,000-waiter run of
[ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md), order's pool ran dry in the checkout wave and 23
told shoppers lost their unit this way. The books counted it against
the queue, when the queue had done its part.

## Decision

**A shopper in the waitlist load test sends a shed order again, as a shopper's app would.**

- **What is retried:** a 503 carrying `Retry-After`, and nothing else. A 503 without it, a 409 or a transport error is
  final, as before.
- **The same request:** the same body and the same idempotency key. If the shed request did get through, the retry
  finds that order rather than placing a second one.
- **How long between tries:** `Retry-After`, capped at ten seconds.
- **How often:** five tries in all. A shopper still shed after that is counted as refused.

The run reports how many orders were sent again. Strangers check out through the same code, so they retry too. Their
units are held for the queue, so they are still cancelled.

## Verified

- **Against a fake gateway.** It tells every waiter at once and sheds each idempotency key a set number of times. It
  counts the posts and keys, the bodies seen for each key, and the shortest gap between two posts of one key. Four
  waiters each run:

| the fake sheds each order | served | refused | sent again | keys / posts | shortest gap |
|---|---|---|---|---|---|
| twice, with `Retry-After: 1` | 4 | 0 | 8 | 4 / 12 | 1.0 s |
| every time, with `Retry-After: 1` | 0 | 4 | 16 | 4 / 20 | — |
| twice, with no `Retry-After` | 0 | 4 | 0 | 4 / 4 | — |
| never | 4 | 0 | 0 | 4 / 4 | — |

  The body was the same for every post of a key in every run.

- **Mutation testing, 4 mutants, all killed** by those runs:
  - no retry, as before this change: all 4 refused;
  - a new idempotency key for each try: 20 keys for 4 shoppers;
  - retrying any 503: the no-`Retry-After` run retried 8 times;
  - retrying at once without waiting: the shortest gap fell to 0.01 s.

  The first version of the fake did not time the retries, and the last mutant survived it.

- **Live, `load/waitlist.sh 300 100 10 100`** at the default two-minute hold: the books agree. All 100 units went to
  told shoppers, 13 holds lapsed for 13 no-shows, and all 113 emails were sent. No order was shed at this size, so
  nothing was sent again.

- **Live at 3,000 waiters, one run that does not count.** 29 shed orders were sent again, and no told shopper was
  refused. But 663 shoppers could not sign in within k6's 60-second timeout: the user service took about ten of the
  VM's sixteen CPUs to hash passwords. Nobody was told until 38 s after the restock (5 s in ADR 0084's run), and 97
  told shoppers who came back had their checkout cancelled. That is the machine, as in
  [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md), not this change. A second run was stopped to
  verify at 300 for now.

## Consequences

- A shed checkout no longer counts as a lost unit in the waitlist run. When shedding is part of what a run should
  show, the count of orders sent again shows it.
- A shopper can now take up to about 40 seconds longer to place an order when order keeps shedding. In a run with a
  short hold, that time comes off the hold.
- Only `waitlist.js` retries. `flash-sale.js` counts a shed reservation as shed, a correct answer under more load than
  the platform can serve, and that count is what its run measures. `checkout.js` is unchanged.

## What this leaves open

- **The retry has not been seen to save a unit in a run whose books otherwise agree.** That needs the 3,000-waiter run
  at two minutes on a quiet machine, when it is wanted again.
- **Signing 4,000 shoppers in still overlaps the queue opening.** On a busy machine it decides the run before the
  restock does.
