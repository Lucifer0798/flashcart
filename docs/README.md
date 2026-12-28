# FlashCart documentation

Four documents and the decision records. This page is the map.

## Start here

| If you want to… | Read |
|---|---|
| Understand what the platform is and run it | [the README](../README.md) |
| Understand how the pieces fit and why | [architecture.md](architecture.md) |
| See whether the anti-oversell claim survives concurrency | [load-testing.md](load-testing.md) |
| See whether it survives losing a dependency | [`chaos/inject.sh`](../chaos/inject.sh) |
| Understand a specific decision | the ADR index below |

## The one idea

Everything here is downstream of a single problem: **two shoppers, one unit, the same millisecond.**

The answer is one SQL statement — `UPDATE ... WHERE available >= ?` — and every other piece of this
platform exists to protect it, work around it, or prove it holds. Redis refuses doomed requests
before they reach it. The outbox makes sure a decision and its announcement commit together. The
saga unwinds when something downstream says no. The load test proves the statement holds under two
thousand simultaneous buyers, and the chaos suite proves it holds when Redis, Kafka, or a whole
service disappears.

If you read one decision record, read
[ADR 0006](adr/0006-conditional-update-prevents-overselling.md).

## Decision records

Grouped by what they are about rather than by number. Chronological order is in
[the ADR index](adr/README.md).

**The number that must never be wrong**
- [0006 — A conditional UPDATE, not a lock, prevents overselling](adr/0006-conditional-update-prevents-overselling.md)
- [0008 — Allocations and per-customer caps are their own atomic counters](adr/0008-atomic-counters-for-caps-and-allocations.md)
- [0016 — The Redis availability gate may only ever refuse](adr/0016-the-gate-may-only-refuse.md)
- [0007 — Reservations expire lazily *and* on a schedule](adr/0007-reservations-with-two-path-expiry.md)

**Who owns which fact**
- [0003 — A database per service](adr/0003-database-per-service.md)
- [0005 — Catalog holds no stock count](adr/0005-catalog-owns-no-stock.md)
- [0011 — Prices come from catalog, never from the request](adr/0011-order-owns-no-prices.md)
- [0004 — Flash-sale liveness is derived, never stored](adr/0004-derived-flash-sale-phase.md)

**Failure is a design input**
- [0009 — No database transaction spans a call to another service](adr/0009-no-transaction-across-a-network-call.md)
- [0010 — A refusal and a timeout are different failures](adr/0010-refusal-and-silence-are-different-failures.md)
- [0012 — The checkout is asynchronous and returns 202](adr/0012-asynchronous-checkout.md)
- [0013 — The saga is orchestrated by the order service](adr/0013-orchestrated-saga.md)
- [0015 — The payment provider is simulated, keyed on the amount](adr/0015-simulated-payment-provider.md)

**Messages, exactly once**
- [0017 — A transactional outbox out, a processed-events table in](adr/0017-outbox-and-processed-events.md)
- [0014 — Consumers dedupe via the state machine *(superseded by 0017)*](adr/0014-idempotency-by-state-machine.md)

**Knowing what it is doing**
- [0018 — Instrument the silences, not the traffic](adr/0018-metrics-answer-questions-the-logs-cannot.md)
- [0020 — A trace has to survive the outbox](adr/0020-a-trace-must-survive-the-outbox.md)
- [0027 — The outbox hop is a span](adr/0027-the-outbox-hop-is-a-span.md)
- [0055 — The sampling rate reaches the stack](adr/0055-the-sampling-rate-reaches-the-stack.md)
- [0019 — Report what the measurement supports, and no more](adr/0019-measure-or-say-you-cannot.md)
- [0041 — The alert that forgot](adr/0041-the-alert-that-forgot.md)
- [0042 — Every alert went quiet together](adr/0042-every-alert-went-quiet-together.md)
- [0043 — An alert nobody receives](adr/0043-an-alert-nobody-receives.md)
- [0061 — The first theft is the one that counts](adr/0061-the-first-theft-is-the-one-that-counts.md)

**An order's whole life**
- [0030](adr/0030-cancelling-a-paid-order.md) — Cancelling a paid order
- [0031](adr/0031-when-nobody-answers.md) — When nobody answers
- [0032](adr/0032-an-order-that-can-finish.md) — An order that can finish
- [0033](adr/0033-shipped-did-not-mean-shipped.md) — SHIPPED did not mean shipped
- [0040](adr/0040-a-cancelled-sale-gives-the-units-back.md) — A cancelled sale gives the units back

**Telling people**
- [0044](adr/0044-a-queue-for-what-is-gone.md) — A queue for what is gone
- [0045](adr/0045-told-means-yours.md) — Told means yours
- [0046](adr/0046-the-first-message-out.md) — The first message out
- [0048](adr/0048-the-order-tells-its-own-story.md) — The order tells its own story
- [0050](adr/0050-the-emails-that-were-not-sent.md) — The emails that were not sent
- [0051](adr/0051-support-can-see-what-we-told-them.md) — Support can see what we told them
- [0064](adr/0064-sending-it-again.md) — Sending it again
- [0052](adr/0052-forgetting-an-email-safely.md) — Forgetting an email, safely

**Who is asking**
- [0021](adr/0021-the-client-does-not-say-who-it-is.md) — The client does not get to say who it is
- [0022](adr/0022-being-signed-in-is-not-being-a-warehouse.md) — Being signed in is not being a warehouse
- [0023](adr/0023-a-customer-may-see-their-own.md) — A customer may see their own
- [0024](adr/0024-the-development-operator-is-not-schema.md) — The development operator is not schema
- [0025](adr/0025-record-what-an-operator-reads.md) — Record what an operator reads
- [0026](adr/0026-deleting-an-audit-record-is-a-decision.md) — Deleting an audit record is a decision
- [0069](adr/0069-the-order-services-log-was-kept-for-ever.md) — The order service's log was kept for ever
- [0070](adr/0070-a-test-run-is-not-a-customer.md) — A test run is not a customer
- [0071](adr/0071-everyone-signs-in-at-once.md) — Everyone signs in at once
- [0072](adr/0072-an-address-earns-its-typos.md) — An address earns its typos
- [0073](adr/0073-turned-away-is-a-fact.md) — Turned away is a fact
- [0074](adr/0074-the-gateway-was-the-flood.md) — The gateway was the flood
- [0075](adr/0075-the-gateway-remembered-the-old-address.md) — The gateway remembered the old address
- [0076](adr/0076-everyone-checks-out-at-once.md) — Everyone checks out at once
- [0077](adr/0077-a-locked-address-waits-it-out.md) — A locked address waits it out
- [0078](adr/0078-the-queue-decides-who-gets-it.md) — The queue decides who gets it
- [0079](adr/0079-a-stolen-token-cannot-sign-you-out.md) — A stolen token cannot sign you out
- [0080](adr/0080-a-download-is-not-a-secret.md) — A download is not a secret
- [0081](adr/0081-the-stack-comes-back-by-itself.md) — The stack comes back by itself
- [0082](adr/0082-opening-one-is-reading-it.md) — Opening one is reading it
- [0083](adr/0083-the-clock-starts-when-you-can-see-it.md) — The clock starts when you can see it
- [0084](adr/0084-the-run-that-stopped-fitting-had-half-the-hold.md) — The run that stopped fitting had half the hold
- [0085](adr/0085-a-shed-checkout-comes-back.md) — A shed checkout comes back
- [0086](adr/0086-a-full-heap-is-a-crash.md) — A full heap is a crash
- [0087](adr/0087-what-expires-first-goes-first.md) — What expires first goes first
- [0088](adr/0088-one-question-one-statement.md) — One question, one statement
- [0028](adr/0028-looking-is-not-acting.md) — Looking is not acting
- [0029](adr/0029-an-operator-read-was-a-silence.md) — An operator read was a silence
- [0034](adr/0034-who-read-my-data.md) — Who read my data
- [0056](adr/0056-a-customer-sees-that-staff-looked.md) — A customer sees that staff looked
- [0067](adr/0067-the-warehouses-read-goes-on-the-record.md) — The warehouse's read goes on the record
- [0062](adr/0062-the-gaps-between-the-pieces.md) — The gaps between the pieces
- [0063](adr/0063-changing-a-password-you-know.md) — Changing a password you know
- [0065](adr/0065-two-tabs-are-not-a-thief.md) — Two tabs are not a thief
- [0066](adr/0066-your-data-as-a-file.md) — Your data, as a file
- [0057](adr/0057-a-forgotten-password-is-not-a-lost-account.md) — A forgotten password is not a lost account
- [0058](adr/0058-a-guess-costs-more-than-a-hash.md) — A guess costs more than a hash
- [0059](adr/0059-a-session-ends-within-fifteen-minutes.md) — A session ends within fifteen minutes
- [0060](adr/0060-the-reset-form-is-not-a-mailing-list.md) — The reset form is not a mailing list
- [0035](adr/0035-nothing-behind-the-check.md) — Nothing behind the check
- [0036](adr/0036-anyone-could-set-the-price.md) — Anyone could set the price
- [0037](adr/0037-the-last-one-unargued.md) — The last one unargued
- [0038](adr/0038-one-role-did-too-much.md) — One role did too much
- [0039](adr/0039-nothing-ever-ran-without-operator.md) — Nothing ever ran without OPERATOR
- [0047](adr/0047-staff-roles-on-the-record.md) — Staff roles, on the record
- [0053](adr/0053-closing-an-account.md) — Closing an account
- [0054](adr/0054-a-closed-account-cannot-queue.md) — A closed account cannot queue

**Shape of the repository**
- [0001 — One multi-module Maven repo, not seven](adr/0001-multi-module-monorepo.md)
- [0002 — Spring Boot 4.0.8, not 4.1.x *(superseded by 0089)*](adr/0002-spring-boot-and-cloud-versions.md)
- [0089 — The reason to wait is gone](adr/0089-the-reason-to-wait-is-gone.md)
- [0049 — Loose ends](adr/0049-loose-ends.md)

## A note on what these documents claim

Several of them are more interesting for what they decline to say.

[ADR 0019](adr/0019-measure-or-say-you-cannot.md) records **no** throughput ranking between
`ATOMIC_UPDATE` and `PESSIMISTIC_LOCK`, because run-to-run variance on the development machine was
wider than the gap between configurations. The switch is still there and the question is still open,
which is the accurate state of knowledge rather than a tidy one.

[ADR 0014](adr/0014-idempotency-by-state-machine.md) is kept although superseded, because the reason
it was wrong is more useful than the fact that it was replaced.

**Two different kinds of "out of date", marked differently.** ADR 0014 was *superseded*: its decision
was replaced, so it says so in its status line and the index lists it that way. More often a record is
still entirely correct about what it decided, and a gap it *named in its own consequences* was closed
later — 0020, 0021, 0022, 0023, 0024 and 0025 are all like that. Those keep their `Accepted` status, note the
closing record in the status line, and carry an italic line under the paragraph that has since been
overtaken.

The stale paragraphs are never edited. What a record says about why a gap existed is usually the part
still worth reading, and a document quietly rewritten to stay true stops being a record of anything.
The reason these needed marking at all is that a reader walking forward through the ADRs was told
something false seven times, with nothing nearby to correct it. Two of those were only found by
re-reading every consequences section rather than by searching for the phrasing the first few
happened to use.

The load and chaos pages both spend as much space on their own harnesses lying as on the platform,
because in this project the recurring failure was rarely the code. It was checks that could not fail,
measurements that counted the wrong thing, and configuration that read as correct while doing nothing
at all.
