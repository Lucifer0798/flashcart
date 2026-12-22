# 0086 — A full heap is a crash

**Status:** Accepted · **Date:** 2026-12-22 · **Phase:** post-roadmap · **Extends [ADR 0081](0081-the-stack-comes-back-by-itself.md)**

## Context

After nearly every load run, Zipkin was found unhealthy and stayed that way until somebody restarted it by hand.
While it was down, no service's traces reached it. Each service's exporter logged a timeout every fifteen seconds.
The trace of the run just made was lost, and looking at that is what Zipkin is there for.

Its log showed why: `java.lang.OutOfMemoryError: Java heap space`, then a flood of follow-on errors from threads
that could no longer allocate. The JVM did not exit. A JVM out of heap keeps running unless it is told to exit, and
answers nothing. Docker's restart policy acts only on a container that exits, and it ignores the health check, so
`restart: unless-stopped` never fired.

Two things in `compose.yaml` made this happen, both set in Phase 11:

- **The flag that would have ended it was dropped.** The image's start script runs the JVM with
  `-XX:+ExitOnOutOfMemoryError` by default. `compose.yaml` sets `JAVA_OPTS: -Xms128m -Xmx256m` to trim the heap, and
  setting `JAVA_OPTS` replaces the image's own options rather than adding to them. The services keep the flag: the
  `Dockerfile` sets it in their own `JAVA_OPTS`.
- **The heap was never sized against what it holds.** In-memory storage keeps up to `MEM_MAX_SPANS` spans, 500,000 by
  default, and drops the oldest traces past that. Measured below, about 140,000 of this stack's spans fill a 256 MB
  heap. A load run sends millions, since every trace is kept by default
  ([ADR 0055](0055-the-sampling-rate-reaches-the-stack.md)).

## Decision

**A JVM in the stack that runs out of heap exits, so its restart policy brings it back.** Zipkin's `JAVA_OPTS` says
`-XX:+ExitOnOutOfMemoryError` again, and `scripts/restart-policy-check.py` now fails any container in
`compose.yaml` that sets `JAVA_OPTS` without it.

**And Zipkin's heap does not fill.** `MEM_MAX_SPANS: 50000` keeps the newest 50,000 spans and drops older traces, so
the heap levels off well under its limit. That is a few minutes of a load run, or hours of a quiet laptop. Zipkin
holds traces to look at a failure just caused, not to keep, and the oldest go first.

**Both, not one.** The cap stops the crash that happened. The flag turns any heap exhaustion the cap does not foresee
into a restart rather than a wedge. A restart loses the traces held in memory, as any restart of in-memory storage
always has.

**Not chosen:**

- **A bigger heap.** The Docker VM has 8 GB for sixteen containers, and a bigger heap only moves the point where it
  fills.
- **Restarting on an unhealthy check.** Docker does not do this for a plain container, so it would mean a watcher
  container with access to the Docker socket. It is more machinery than the flag the image already ships with.

## Verified

- **Reproduced in isolation.** Each trial ran a throwaway `openzipkin/zipkin:3.4` container, set up like the stack's
  (`STORAGE_TYPE=mem`, `restart: unless-stopped`, the same health check). A flood sent it synthetic traces of eight
  spans with the stack's usual tags, about 510 bytes a span against 566 for the stack's own. The container was then
  watched for 150 seconds, long enough for the health check to give up:

| settings | spans sent | out of memory | 150 s later | restarts | answers queries |
|---|---|---|---|---|---|
| as before: `-Xms128m -Xmx256m` | 140,800, then it stopped answering | yes | running, **unhealthy** | 0 | **no** |
| plus `-XX:+ExitOnOutOfMemoryError` | 141,600 | yes, and exited | healthy | 1 | yes |
| plus the flag and `MEM_MAX_SPANS: 50000` | 2,005,600 | no | healthy | 0 | yes |
| plus the flag and `MEM_MAX_SPANS: 100000` | 2,005,600 | no | healthy | 0 | yes |

  Live heap after a collection was 150 of 256 MiB at 50,000 spans, and 195 to 197 MiB at 100,000. Zipkin takes about
  100 MiB with no spans held, and each 50,000 spans adds about 47 MiB. That fits a full heap at about 140,000 spans.
  At 100,000 there is too little room left: the stack's spans are 11% bigger, and queries need heap too. So 50,000.

- **On the stack.** With Zipkin recreated from this change, it ran with
  `-Xms128m -Xmx256m -XX:+ExitOnOutOfMemoryError` and `MEM_MAX_SPANS=50000`. Three floods of 2,005,600 spans each
  followed, alongside the services' own traces:
  - live heap after each: 184, 187 and 184 MiB of 256;
  - no out-of-memory error and no restart, and healthy throughout;
  - traces from the services kept arriving: just afterwards, the newest gateway trace of the last minute spanned
    gateway, catalog, inventory, order and payment.

  The heap holds level at about 70 MiB under its limit.

- **The check fails first.** With Zipkin's old `JAVA_OPTS` line put back, `scripts/restart-policy-check.py` names
  Zipkin and exits 1. With this change it passes. Its self-check covers:
  - `JAVA_OPTS` in both forms compose takes, `KEY: value` and `- KEY=value`;
  - a `JAVA_OPTS` without the flag, or with `-XX:-ExitOnOutOfMemoryError`, refused;
  - other variables, ignored.
- **Mutation testing of the new rule, 3 mutants, all killed** by that self-check:
  - reading only the `KEY: value` form;
  - never requiring the flag;
  - accepting any mention of `ExitOnOutOfMemoryError`, `-XX:-` included.

## Consequences

- **Zipkin holds the newest 50,000 spans.** After a big run, its oldest traces are gone, and the run's end is what
  remains. To keep a longer window, `TRACE_SAMPLING` keeps fewer traces
  ([ADR 0055](0055-the-sampling-rate-reaches-the-stack.md)).
- **A Zipkin that does run out of heap restarts empty**, rather than sitting unhealthy until it is noticed.
- **The check reads only `compose.yaml`.** A JVM whose options are set some other way, such as in a `Dockerfile`, is
  not checked. The services' are set in the `Dockerfile`, which already has the flag.

## What this leaves open

- **A container that is up but unhealthy for another reason** is still not restarted. Only the health check and the
  alerts show it.
