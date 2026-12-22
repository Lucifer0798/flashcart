-- ADR 0087: the email that stops being true soonest goes first.
--
-- The sender takes one notice at a time, so without an index in the order it asks for, every email would sort the
-- whole backlog. Only pending notices are in it, which is almost none of the table.
create index ix_notices_urgent on notices (send_before, occurred_at) where status = 'PENDING';

-- Served the old order, longest due first. Nothing else reads the queue by next_attempt_at.
drop index ix_notices_due;
