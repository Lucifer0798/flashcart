# 0087 — What expires first goes first

**Status:** Accepted · **Date:** 2026-12-23 · **Phase:** post-roadmap · **Closes a gap named in [ADR 0078](0078-the-queue-decides-who-gets-it.md), [ADR 0083](0083-the-clock-starts-when-you-can-see-it.md) and [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md)**

## Context

When a sold-out item comes back, each told shopper is emailed about the unit held for them. An email that would arrive
after its hold has ended is skipped as stale ([ADR 0046](0046-the-first-message-out.md)). In the two-minute,
3,000-waiter run of [ADR 0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md), 189 of the 1,143 were. Those
shoppers were never emailed about a unit that was theirs.

Three ADRs put this down to the sender's rate. The `notices` table still held that run, and it showed two causes. In
the two minutes after the restock:

- **The sender spent 69 of the 120 seconds waiting.** It sent fifty emails, then slept two seconds until the next tick,
  however many were left.
- **690 of the 1,501 emails it did send were about orders.** The same rush cancels every order from a shopper who never
  queued, and each cancellation is an email. Those are worth sending for a day. The queue was first come, first
  served, so they went ahead of emails with seconds to live.

## Decision

**The sender takes the email that stops being true soonest.** Every notice already carries that moment, `send_before`:
the end of the hold for a restock email, thirty minutes for a password reset, a day for everything else. The queue is
now read in that order, then by when the event happened. Order emails all keep for a day, so among themselves they
still go in the order things happened. An order's own emails still never overtake each other
([ADR 0048](0048-the-order-tells-its-own-story.md)).

**A run keeps sending while anything is due**, for up to `flashcart.notices.drain-budget`, five seconds. It is the
outbox relay's rule from [ADR 0076](0076-everyone-checks-out-at-once.md), for the same reason: every timer in the
service shares one thread, the relay included. The limit of fifty is gone. A refusal by the mail server still ends the
run.

**An index in the new order.** The sender picks one email at a time, so without an index each pick sorts the whole
backlog. `V17` adds `ix_notices_urgent` on `(send_before, occurred_at)` over pending notices, and drops
`ix_notices_due`, which served only the old order.

**Not chosen:**

- **Sending several at once.** It would hold a database connection for each, from a pool of ten that sign-in also uses.
  The waiting and the order were the problem, and one at a time was fast enough once they were gone.
- **One mail connection for many emails.** Each email is sent and marked in one transaction, so a crash repeats one
  email at most. Sharing a connection across a batch gives that up.

## Verified

- **`NoticeIT`, 39 tests, 4 of them new:** one run sends a backlog of 120; a run whose budget is spent stops, having
  sent at least one; a restock email goes before two order emails queued earlier, which keep their own order; and the
  index exists.
- **Mutation testing, 6 mutants, all killed,** each by the test meant for it: stopping at fifty again; no budget; first
  come, first served; a spent budget sending none; carrying on after a refusal; and no index.
- **Picking one email with 10,000 waiting**, on a throwaway PostgreSQL with 130,000 finished notices:

| order | index | time |
|---|---|---|
| old | `ix_notices_due` | 52 ms |
| new | `ix_notices_due` | 14,866 ms |
| new | `ix_notices_urgent`, before the table was analyzed | 1.5 ms |
| new | `ix_notices_urgent`, analyzed | 0.08 ms |

- **Live, kept small on purpose.** 60 order cancellations and then 5 restock emails, queued together on the running
  stack. Sixty is enough because the old sender stopped at fifty. Three runs each, all alike:

| | `main` | this change |
|---|---|---|
| order emails sent ahead of a restock email | 60 | **0** |
| pauses with email waiting | 1 | **0** |
| all 65 sent in | 2.3-2.4 s | 0.3-0.6 s |

- **Live on `main` only, at 600 and 600,** with 45 seconds to live: all 600 cancellations were sent, and **none** of the
  600 restock emails.
- **End to end, `load/waitlist.sh 20 5 2 5`** with a twenty-second hold: the books agree. All five units went to told
  shoppers, and all six restock emails were sent, one of them for a hold that lapsed and passed down the line.

## Consequences

- A restock's emails go out first, back to back. Order emails wait behind them, and have a day to.
- **A password reset now waits behind restock emails whose hold ends sooner,** including ones queued after it. Before, it
  waited only behind what was queued first. A thousand emails is under a minute at the rates measured here.
- A long backlog is sent for five seconds in every seven. The other two are for the service's other timers.
- `flashcart.notices.batch-size` no longer exists. Nothing set it.

## What this leaves open

- **It has not been run at 3,000 waiters.** The live checks here are small by choice. They show the order and the
  pausing, not that a restock of a thousand keeps up on a busy machine.
