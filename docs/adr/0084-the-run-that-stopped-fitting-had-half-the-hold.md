# 0084 — The run that stopped fitting had half the hold

**Status:** Accepted · **Date:** 2026-12-17 · **Phase:** post-roadmap · **Corrects [ADR 0083](0083-the-clock-starts-when-you-can-see-it.md), on a run of [ADR 0078](0078-the-queue-decides-who-gets-it.md)**

## Context

[ADR 0083](0083-the-clock-starts-when-you-can-see-it.md) records two things about the 3,000-waiter run of
[ADR 0078](0078-the-queue-decides-who-gets-it.md):

- that run "no longer fits this machine";
- why it "stopped fitting" is not known.

The run had passed on 2026-11-23. From 2026-12-09, 3,000-waiter runs on `main` failed their books.

Finding the cause took several days of live runs. Each ruled something out:

- **Zipkin:** the 11-23 pass ran with Zipkin down, but a run with Zipkin stopped failed worse.
- **The gateway's memory:** given more, the run still failed.
- **A cheaper waitlist poll:** it halved the poll's time, but the run still failed.
- **Fewer inventory threads:** capping them made the run worse.
- **Signing everyone in before the queue opens:** it took the password hashing out of the rush, but the run still
  failed.

The runs did agree on one thing: at the restock, the Docker VM's 16 CPUs are close to full.

None of that answered the question. The two dates had not been running the same test.

## What actually changed: the hold

`load/waitlist.sh` restarts inventory with a short hold, taken from `WAITLIST_HOLD_TTL`. On 2026-11-23 its
default was 60 seconds, and in a run at that hold 94 told shoppers who came back lost their unit. The default was
raised to 120 seconds in the same change (#80), and the run that passed used it. ADR 0078
records both runs, and that "with two minutes, all 1,104" emails were sent.

Every 3,000-waiter run from 2026-12-09 on was started with `WAITLIST_HOLD_TTL=PT60S`. That was the setting of the
1,500-waiter runs that ADR 0083 measured against, and it was carried over. The comparison was a run with a
two-minute hold against runs with a one-minute hold.

## Decision

**The 3,000-waiter run is held to the harness's own default, two minutes.** A run with a different hold is a
different test, and its result says nothing about whether this one still passes.

ADR 0083 is marked as corrected by this one. Its record of the runs that failed stands: they did fail, at one minute.
What changes is the conclusion drawn from them.

## Verified

Command transcripts confirm which hold each run used. On 2026-11-23 the default changed from `PT60S` to `PT120S`, and
then the passing run was started with no override. The runs from 2026-12-09 on set `WAITLIST_HOLD_TTL=PT60S`.

`load/waitlist.sh 3000 1000 10 1000`: ADR 0078's pass, and two runs on `main` (2a82d3c) on 2026-12-17, with
CoreBank's stack down:

| | 2026-11-23, two minutes ([ADR 0078](0078-the-queue-decides-who-gets-it.md)) | today, two minutes | today, one minute, everyone signed in beforehand |
|---|---|---|---|
| told, came back and served | 1,000 of 1,000 | 1,000 | 1,000 |
| told, came back, order cancelled | 0 | **0** | 809 |
| told, came back, refused at placing | 0 | 23 (503) | 0 |
| holds lapsed / told shoppers who never came back | 104 / 104 | 143 / 120 | 1,011 / 202 |
| first / median told after the restock | — | 5.1 s / 12.3 s | 4.7 s / 70.7 s |
| least of the hold left when told | — | 108.5 s of 120 | 53.0 s of 60 |
| back-in-stock emails sent / stale | 1,104 / 0 | 954 / 189 | 456 / 1,555 |
| told out of turn, oversold, strangers served | 0, no, 0 | 0, no, 0 | 0, no, 0 |
| books | agree | disagree | disagree |

The third column used a harness change that was not kept (see below). Runs on `main` at one minute failed the same
way without it: on 2026-12-15, 898 told shoppers were served and 156 refused.

**At two minutes the run is close, not clean.** Compared with 2026-11-23:

- **Refused at placing:** order's 20-connection pool ran dry during the checkout wave and shed 80 requests. Each got
  a 503 with `Retry-After: 1`, as every service has done for a pool timeout since Phase 10
  ([ADR 0019](0019-measure-or-say-you-cannot.md)). 23 of them were told shoppers placing their order.
  `load/scripts/waitlist.js` takes the first refusal as final, so their 23 holds lapsed and passed down the line.
- **Hold left when told:** one told shopper had 108.5 s of the 120 left when they asked the look that showed it. The
  books allow five seconds less than the whole hold.
- **Emails:** 189 back-in-stock emails went stale before they were sent.

Across the restock, the containers together used a median of 921% of the VM's 1,600% CPU, with a peak of 1,522%.
At the busiest moments Postgres took about 320%, inventory 250% and order 210%. `select 1` against Postgres took a
median of 1.1 ms, against 0.1 ms on an idle stack, with peaks of 7 to 12 ms. The machine carries this run with
little room to spare.

## Consequences

- "The 3,000-waiter run stopped fitting" is withdrawn. At its own setting it still serves every unit to a told
  shopper, tells nobody out of turn, and oversells nothing.
- At one minute, the 3,000-waiter run is beyond this machine. The 1,500-waiter run at one minute, which ADR 0083
  measured with, still passes.
- These changes were tried while hunting for the cause, and none is merged:
  - **Signing everyone in before the queue opens.** It took about six of the 16 CPUs out of the restock, but did not
    make the one-minute run pass. Its 15-minute access tokens cannot last a two-minute-hold run, whose watch alone
    is over twelve minutes. Dropped.
  - **Capping inventory at 40 Tomcat threads.** It made the run worse. Dropped.
  - **Answering the waitlist poll in one statement.** It halved the poll's time. It is kept unmerged for a separate
    decision on its own merits. *Since merged, by [ADR 0088](0088-one-question-one-statement.md).*

## What this leaves open

- **The load test does not retry a shed request.** A told shopper refused with `Retry-After` gives up, where a real
  client would come back with the same idempotency key. The order would then be placed against their hold. Until the
  test retries, a shed checkout counts as a lost unit.
- **Order's pool runs dry in the checkout wave at this size.** Shedding is the designed answer, and no order was
  stranded. But the pool did not run dry on 2026-11-23, and it did today.
- **The back-in-stock email still has a rate** ([ADR 0078](0078-the-queue-decides-who-gets-it.md)). At two minutes,
  189 of 1,143 emails went stale.
- **A told shopper can still lose seconds of the hold** under this load, more than ADR 0083's fix allows for. Whether
  the delay is in the commit or in the look before it was not measured.
