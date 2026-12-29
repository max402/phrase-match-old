-- #399: the anonymous lookup rate limits of #309.
--
-- Anonymous submits are bounded per device token and per client address on a
-- rolling hour, and anonymous generations per device token and per client
-- address on a UTC day; signed-in writers skip every limit in this ticket.
-- The two tables are the ledger the checks read and increment in one
-- transaction each, under a `pg_advisory_xact_lock` on the scope and subject
-- so two concurrent submits cannot both pass the same count.
--
--   lookup_rate_limit_submit    one row per counted submit, by `scope` and
--                             `subject` and its `occurred_at`; the rolling
--                             window is a count of the rows inside the last
--                             hour, and rows outside it are deleted by the
--                             check that finds them.
--   lookup_rate_limit_generation one counter row per `scope`, `subject` and
--                             UTC date; the day's count is the row itself,
--                             incremented only when both scopes are under
--                             their limits.

CREATE TABLE lookup_rate_limit_submit (
    id bigint generated always as identity primary key,
    scope text not null check (scope in ('token', 'address')),
    subject text not null,
    occurred_at timestamptz not null
);

CREATE INDEX lookup_rate_limit_submit_scope_subject_occurred_idx
    ON lookup_rate_limit_submit (scope, subject, occurred_at);

CREATE TABLE lookup_rate_limit_generation (
    scope text not null check (scope in ('token', 'address')),
    subject text not null,
    utc_date date not null,
    count integer not null,
    primary key (scope, subject, utc_date)
);
