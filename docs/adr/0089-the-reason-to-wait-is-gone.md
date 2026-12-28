# 0089 — The reason to wait is gone

**Status:** Accepted · **Date:** 2026-12-28 · **Phase:** post-roadmap · **Supersedes [ADR 0002](0002-spring-boot-and-cloud-versions.md)**

## Context

[ADR 0002](0002-spring-boot-and-cloud-versions.md) stayed on Spring Boot 4.0 because every request passes through the
gateway, and no Spring Cloud release was built for a newer Boot. Spring Cloud 2026.0.1 is built for Boot 4.2.1, so that
reason is gone.

There is also a reason not to wait longer: free support for Boot 4.0 ends on 2026-12-31. The 212 libraries FlashCart
shipped, looked up in the OSV database, had 27 known vulnerabilities: 8 critical, 9 high, 9 moderate and 1 low. Most of
the critical ones are in features FlashCart does not use, such as Tomcat's DIGEST login. The number would only grow.

## Decision

**Boot 4.2.1 with Spring Cloud 2026.0.1.** ADR 0002's rule stands: the two move together, and the Boot version is the
one that `<spring-boot.version>` names in the Spring Cloud release's own pom. springdoc moves to 3.3.1, which is built
for Boot 4.2.

| | Known vulnerabilities left |
|---|---|
| Boot 4.0.11, whose free support ends on 2026-12-31 | 15 |
| Boot 4.1.4, which no Spring Cloud release is built for | 8 |
| Boot 4.2.1 | 7 |
| **Boot 4.2.1 and two pinned libraries** | **0** |

**The two pins are lz4-java and snappy-java.** Kafka's client asks for versions of them that hold the last 7. A pin can
go once Kafka's client asks for the same version or a newer one.

**Traces leave in OTLP, and still go to Zipkin.** OpenTelemetry no longer publishes the exporter that wrote Zipkin's
format, and Boot 4.2 no longer has the code that used it. The services now send OTLP, OpenTelemetry's own format. The
plain Zipkin image does not read that, so compose runs the Zipkin project's build with its OTLP module,
`ghcr.io/openzipkin-contrib/zipkin-otel`. The address, the pages, the query API and the memory settings of
[ADR 0086](0086-a-full-heap-is-a-crash.md) are the same.

**Prometheus moves from 3.1.0 to 3.16.0.** The old one asks for metrics with an `Accept` header that names one
parameter twice. Spring 7.0 let that pass and Spring 7.1 refuses it, so every service answered Prometheus with an error
and all seven read as down. The new one sends a valid header. Keeping 3.1.0 and telling it to leave that format out
should work too, but 3.1.0 is 12 security fixes behind.

**Not chosen, for the traces:**

- **The old exporter at its last version.** Nothing in Boot 4.2 would use it: every service would start, and send
  nothing.
- **Brave, Zipkin's own tracer.** The outbox carries a trace across Kafka with OpenTelemetry's API
  ([ADR 0020](0020-a-trace-must-survive-the-outbox.md), [ADR 0027](0027-the-outbox-hop-is-a-span.md)), and would have to
  be rewritten.
- **Jaeger or Tempo.** Both read OTLP as they are, but would replace Zipkin's pages, and the query API that CI checks
  traces with.
- **`spring-boot-starter-opentelemetry`.** It also sends metrics, to a collector FlashCart does not run.

## Verified

- **All 594 tests**, 152 unit and 442 against real databases and brokers. Every module runs as many as on `main`, and
  none is skipped.
- **Known vulnerabilities**, looked up again for the 200 libraries now shipped: none, on 2026-12-28.
- **Settings.** All 49 library settings FlashCart writes are still in the new libraries' own metadata. Spring ignores a
  setting it does not know, so a renamed one would have looked fine. The check was shown wrong names first.
- **Databases the old version made.** Every service's migrations were applied by Flyway 11 and then opened by
  Flyway 12, which accepted them and ran nothing again. The catalog also started on a database, demo data included,
  that its old version had made.
- **The gateway**, old and new side by side: the same headers reach the service. The code that sets up its connection
  pool and DNS cache (ADRs 0074 to 0076) is the same in both versions.
- **The catalog's API docs**, before and after: the same 22 operations, with no differences.
- **The full stack, in CI.** Its first run found the Prometheus fault. No earlier check had, because a service's
  metrics page is fine when anything but Prometheus asks for it.
- **Prometheus 3.16.0**, on a data volume that 3.1.0 had written. It read a service of each kind, where 3.1.0 read
  neither, and kept the earlier data. The alert rule tests pass on it, and an alert reached the sink.
- **Two new checks in CI**, for what an upgrade can break without an error. Both were seen to fail first.
  - All seven services must appear in Zipkin. Before, three services in one trace were enough.
  - Every metric that an alert or the dashboard takes from a library must be exported. An alert on a name nobody
    exports never fires.

## Consequences

- Any other Prometheus pointed at these services has to be recent too. 3.1.0 reads them all as down; 3.14.0 already
  sends the valid header.
- When services cannot be read, CI now prints Prometheus's own reason for each, not only how many are up.
- Kafka's client is now 4.4.0, and the broker is still 3.9. CI runs that pair.
- The Zipkin image is at version 0.3.0, and larger: 399 MB, where the old one was 294 MB.
- `TestRestTemplate`, in 16 test classes, is marked for removal, and `PostgreSQLContainer`, in 19, is deprecated.
  Neither is changed here.

## What this leaves open

**Behind the gateway, every shopper counts as one client. This was already so.**
[ADR 0058](0058-a-guess-costs-more-than-a-hash.md) limits failed sign-ins per client, and takes the client from the
last `X-Forwarded-For` entry. The gateway sends none: with no trusted proxies set, Spring Cloud Gateway removes the
header and adds nothing, in both versions. So the user service sees only the gateway's own address, and by its rules:

- as few as 30 wrong passwords in 15 minutes, from anyone, stop everyone signing in;
- five wrong passwords, from anywhere, lock an account's owner out for up to 15 minutes;
- ten password resets an hour is the limit for all customers together.

CI could not see it, because all its requests come from one address anyway.

This upgrade makes it simple to fix. With trusted proxies set, the new gateway drops what the client sent and writes the
address it saw. The old one, with the same setting, still sent nothing. It changes what the limits do, so it is left for
a record of its own.

**A malformed `Accept` header gets a 500 from the services, where a 406 would be right.** That was already so too, but
Spring 7.1 calls more headers malformed, so more requests can meet it.
