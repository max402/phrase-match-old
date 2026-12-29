-- #309: the anonymous lookup rate-limit ledgers — one append-only ledger of
-- counted submits and one counter ledger of generations (part of #3, contract
-- docs/plan/mvp-lookup-job-contract.md §3 and §8).
--
-- Free device tokens are minted by the client, so a token limit alone does not
-- cap a flood: both ledgers are therefore keyed by two scopes, the device token
-- and the client address the servlet container reports as `remoteAddr`.
-- X-Forwarded-For is not trusted, and the service binds 127.0.0.1, so every
-- request this deployment answers arrives as one loopback address; the address
-- scope is what caps a caller that mints new tokens.
--
-- `scope` is `token` or `address` for every limit #309 enforces. The owner's
-- answer keeps signed-in account submits out of these ledgers entirely — they
-- hold only the #154 generation quota — so no `principal` scope exists yet; the
-- check constraints name the two scopes in use and a later ticket adds its own
-- rather than widening these silently.
--
-- lookup_rate_limit_submit holds one row per counted anonymous submit, in
-- whichever scopes that submit was counted against, so the rolling-hour window
-- is a count of rows in a window of `occurred_at`. An append-only ledger is
-- what makes a counted submit that later answers 400 or 409 stay counted, and
-- a window that opens by itself as its rows age out. `occurred_at` is written
-- by the store's injected clock, truncated to the microsecond `timestamptz`
-- keeps, never by the database's.
--
-- lookup_rate_limit_generation holds one counter per (scope, subject, UTC day):
-- a day is a `date`, so the UTC day boundary is the same instant on every
-- connection, and the primary key is the counter itself — a generation is
-- charged by incrementing that row, never by appending one.
--
-- Neither ledger stores a phrase, a token or a credential: the token appears
-- only as the lowercase hex SHA-256 digest the store derives from it, exactly
-- the way the job ledger stores the digest-derived owner rather than the token.

CREATE TABLE lookup_rate_limit_submit (
    -- One counted submit in one scope. `id` exists so the ledger has a key of
    -- its own and no row can be identified by its window alone.
    id bigserial PRIMARY KEY,
    -- Which limit this row is counted against: the caller's device token, or
    -- the client address it arrived from.
    scope text NOT NULL,
    -- The lower-case hex SHA-256 digest of the device token under the `token`
    -- scope, and the servlet container's `remoteAddr` under `address`.
    subject text NOT NULL,
    -- When the submit was counted, from the store's injected clock.
    occurred_at timestamptz NOT NULL,
    CONSTRAINT lookup_rate_limit_submit_scope CHECK (scope IN ('token', 'address'))
);

-- The rolling-hour count reads (scope, subject) and a window of `occurred_at`,
-- and the index serves both the count and the deletion of aged-out rows.
CREATE INDEX lookup_rate_limit_submit_window
    ON lookup_rate_limit_submit (scope, subject, occurred_at);

CREATE TABLE lookup_rate_limit_generation (
    -- Which limit this counter holds: the caller's device token, or the client
    -- address it arrived from.
    scope text NOT NULL,
    -- The same subject spelling as lookup_rate_limit_submit: the lower-case hex
    -- SHA-256 digest of the device token under `token`, the `remoteAddr` under
    -- `address`.
    subject text NOT NULL,
    -- The UTC day this counter counts, so the day rolls over at the same
    -- instant for every connection.
    utc_date date NOT NULL,
    -- How many generations this subject spent on this day. Incremented under
    -- the store's advisory lock and never reset by the schema: the primary key
    -- carries the day, so the next day is a fresh counter.
    count integer NOT NULL,
    CONSTRAINT lookup_rate_limit_generation_scope CHECK (scope IN ('token', 'address')),
    CONSTRAINT lookup_rate_limit_generation_count CHECK (count >= 0),
    -- One counter per (scope, subject, UTC day): the ledger holds at most one
    -- row per subject per day, which is what makes the increment the whole
    -- charge.
    CONSTRAINT lookup_rate_limit_generation_pkey PRIMARY KEY (scope, subject, utc_date)
);