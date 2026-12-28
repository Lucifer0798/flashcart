# Architecture decision records

One file per decision that was not obvious, written when it was made. Each records what was decided,
what else was on the table, and what the decision costs — the last part being the one that matters
when someone revisits it in six months.

| ADR | Decision | Status |
|-----|----------|--------|
| [0001](0001-multi-module-monorepo.md) | One multi-module Maven repo, not seven repos | Accepted |
| [0002](0002-spring-boot-and-cloud-versions.md) | Spring Boot 4.0.8, not 4.1.x | Superseded by 0089 |
| [0003](0003-database-per-service.md) | A database per service, sharing one instance locally | Accepted |
| [0004](0004-derived-flash-sale-phase.md) | Flash-sale liveness is derived, never stored | Accepted |
| [0005](0005-catalog-owns-no-stock.md) | Catalog holds no stock count | Accepted |
| [0006](0006-conditional-update-prevents-overselling.md) | A conditional UPDATE, not a lock, prevents overselling | Accepted |
| [0007](0007-reservations-with-two-path-expiry.md) | Reservations expire lazily *and* on a schedule | Accepted |
| [0008](0008-atomic-counters-for-caps-and-allocations.md) | Allocations and per-customer caps are their own atomic counters | Accepted |
| [0009](0009-no-transaction-across-a-network-call.md) | No database transaction spans a call to another service | Accepted |
| [0010](0010-refusal-and-silence-are-different-failures.md) | A refusal and a timeout are different failures | Accepted |
| [0011](0011-order-owns-no-prices.md) | Prices come from catalog, never from the request | Accepted |
| [0012](0012-asynchronous-checkout.md) | The checkout is asynchronous and returns 202 | Accepted |
| [0013](0013-orchestrated-saga.md) | The saga is orchestrated by the order service | Accepted |
| [0014](0014-idempotency-by-state-machine.md) | Consumers dedupe via the state machine, for now | Superseded by 0017 |
| [0015](0015-simulated-payment-provider.md) | The payment provider is simulated, keyed on the amount | Accepted |
| [0016](0016-the-gate-may-only-refuse.md) | The Redis availability gate may only ever refuse | Accepted |
| [0017](0017-outbox-and-processed-events.md) | A transactional outbox out, a processed-events table in | Accepted |
| [0018](0018-metrics-answer-questions-the-logs-cannot.md) | Instrument the silences, not the traffic | Accepted |
| [0019](0019-measure-or-say-you-cannot.md) | Report what the measurement supports, and no more | Accepted |
| [0020](0020-a-trace-must-survive-the-outbox.md) | A trace has to survive the outbox | Accepted |
| [0021](0021-the-client-does-not-say-who-it-is.md) | The client does not get to say who it is | Accepted |
| [0022](0022-being-signed-in-is-not-being-a-warehouse.md) | Being signed in is not being a warehouse | Accepted |
| [0023](0023-a-customer-may-see-their-own.md) | A customer may see their own | Accepted |
| [0024](0024-the-development-operator-is-not-schema.md) | The development operator is not schema | Accepted |
| [0025](0025-record-what-an-operator-reads.md) | Record what an operator reads | Accepted |
| [0026](0026-deleting-an-audit-record-is-a-decision.md) | Deleting an audit record is a decision | Accepted |
| [0027](0027-the-outbox-hop-is-a-span.md) | The outbox hop is a span | Accepted |
| [0028](0028-looking-is-not-acting.md) | Looking is not acting | Accepted |
| [0029](0029-an-operator-read-was-a-silence.md) | An operator read was a silence | Accepted |
| [0030](0030-cancelling-a-paid-order.md) | Cancelling a paid order | Accepted, amended by 0033 and 0040 |
| [0031](0031-when-nobody-answers.md) | When nobody answers | Accepted, amended by 0041 |
| [0032](0032-an-order-that-can-finish.md) | An order that can finish | Accepted |
| [0033](0033-shipped-did-not-mean-shipped.md) | SHIPPED did not mean shipped | Accepted |
| [0034](0034-who-read-my-data.md) | Who read my data | Accepted |
| [0035](0035-nothing-behind-the-check.md) | Nothing behind the check | Accepted |
| [0036](0036-anyone-could-set-the-price.md) | Anyone could set the price | Accepted |
| [0037](0037-the-last-one-unargued.md) | The last one unargued | Accepted |
| [0038](0038-one-role-did-too-much.md) | One role did too much | Accepted |
| [0039](0039-nothing-ever-ran-without-operator.md) | Nothing ever ran without OPERATOR | Accepted, corrected by 0047 |
| [0040](0040-a-cancelled-sale-gives-the-units-back.md) | A cancelled sale gives the units back | Accepted |
| [0041](0041-the-alert-that-forgot.md) | The alert that forgot | Accepted |
| [0042](0042-every-alert-went-quiet-together.md) | Every alert went quiet together | Accepted |
| [0043](0043-an-alert-nobody-receives.md) | An alert nobody receives | Accepted |
| [0044](0044-a-queue-for-what-is-gone.md) | A queue for what is gone | Accepted, amended by 0045 |
| [0045](0045-told-means-yours.md) | Told means yours | Accepted |
| [0046](0046-the-first-message-out.md) | The first message out | Accepted |
| [0047](0047-staff-roles-on-the-record.md) | Staff roles, on the record | Accepted |
| [0048](0048-the-order-tells-its-own-story.md) | The order tells its own story | Accepted |
| [0049](0049-loose-ends.md) | Loose ends | Accepted |
| [0050](0050-the-emails-that-were-not-sent.md) | The emails that were not sent | Accepted |
| [0051](0051-support-can-see-what-we-told-them.md) | Support can see what we told them | Accepted |
| [0052](0052-forgetting-an-email-safely.md) | Forgetting an email, safely | Accepted |
| [0053](0053-closing-an-account.md) | Closing an account | Accepted, amended by 0054 |
| [0054](0054-a-closed-account-cannot-queue.md) | A closed account cannot queue | Accepted |
| [0055](0055-the-sampling-rate-reaches-the-stack.md) | The sampling rate reaches the stack | Accepted |
| [0056](0056-a-customer-sees-that-staff-looked.md) | A customer sees that staff looked | Accepted |
| [0057](0057-a-forgotten-password-is-not-a-lost-account.md) | A forgotten password is not a lost account | Accepted |
| [0058](0058-a-guess-costs-more-than-a-hash.md) | A guess costs more than a hash | Accepted |
| [0059](0059-a-session-ends-within-fifteen-minutes.md) | A session ends within fifteen minutes | Accepted |
| [0060](0060-the-reset-form-is-not-a-mailing-list.md) | The reset form is not a mailing list | Accepted |
| [0061](0061-the-first-theft-is-the-one-that-counts.md) | The first theft is the one that counts | Accepted |
| [0062](0062-the-gaps-between-the-pieces.md) | The gaps between the pieces | Accepted |
| [0063](0063-changing-a-password-you-know.md) | Changing a password you know | Accepted |
| [0064](0064-sending-it-again.md) | Sending it again | Accepted |
| [0065](0065-two-tabs-are-not-a-thief.md) | Two tabs are not a thief | Accepted |
| [0066](0066-your-data-as-a-file.md) | Your data, as a file | Accepted |
| [0067](0067-the-warehouses-read-goes-on-the-record.md) | The warehouse's read goes on the record | Accepted |
| [0069](0069-the-order-services-log-was-kept-for-ever.md) | The order service's log was kept for ever | Accepted |
| [0070](0070-a-test-run-is-not-a-customer.md) | A test run is not a customer | Accepted |
| [0071](0071-everyone-signs-in-at-once.md) | Everyone signs in at once | Accepted |
| [0072](0072-an-address-earns-its-typos.md) | An address earns its typos | Accepted |
| [0073](0073-turned-away-is-a-fact.md) | Turned away is a fact | Accepted |
| [0074](0074-the-gateway-was-the-flood.md) | The gateway was the flood | Accepted |
| [0075](0075-the-gateway-remembered-the-old-address.md) | The gateway remembered the old address | Accepted |
| [0076](0076-everyone-checks-out-at-once.md) | Everyone checks out at once | Accepted |
| [0077](0077-a-locked-address-waits-it-out.md) | A locked address waits it out | Accepted |
| [0078](0078-the-queue-decides-who-gets-it.md) | The queue decides who gets it | Accepted |
| [0079](0079-a-stolen-token-cannot-sign-you-out.md) | A stolen token cannot sign you out | Accepted |
| [0080](0080-a-download-is-not-a-secret.md) | A download is not a secret | Accepted |
| [0081](0081-the-stack-comes-back-by-itself.md) | The stack comes back by itself | Accepted |
| [0082](0082-opening-one-is-reading-it.md) | Opening one is reading it | Accepted |
| [0083](0083-the-clock-starts-when-you-can-see-it.md) | The clock starts when you can see it | Accepted, corrected by 0084 |
| [0084](0084-the-run-that-stopped-fitting-had-half-the-hold.md) | The run that stopped fitting had half the hold | Accepted |
| [0085](0085-a-shed-checkout-comes-back.md) | A shed checkout comes back | Accepted |
| [0086](0086-a-full-heap-is-a-crash.md) | A full heap is a crash | Accepted |
| [0087](0087-what-expires-first-goes-first.md) | What expires first goes first | Accepted |
| [0088](0088-one-question-one-statement.md) | One question, one statement | Accepted |
| [0089](0089-the-reason-to-wait-is-gone.md) | The reason to wait is gone | Accepted |
