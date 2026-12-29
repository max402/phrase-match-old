-- #399: the attempt rows of #317 and #318 and the sign-in attachment of #310.
--
-- The lookup-history table becomes the log of every attempt, including the
-- refused ones, and a refused submit may carry no source language at all: a
-- body that is not a valid lookup request still records the phrase it
-- carried, and `sourceLanguage` is the submitted string when there is one
-- and `null` otherwise. The column therefore drops its NOT NULL constraint.
--
-- Anonymous rows already carry the version 8 device-token owner id in
-- `principal_id` (the SHA-256 of the token, stamped version 8), and sign-in
-- attachment must be able to tell those rows from a row that has already
-- moved to an account without losing the device identity the row was
-- written under. `device_owner_id` holds that same id for device-owned rows
-- and stays null for account-owned rows; it is never cleared, so a row is
-- *unattached* exactly when `principal_id = device_owner_id`. The existing
-- version 8 rows are backfilled from `principal_id` so attachment at sign-in
-- can match on the new column immediately.

ALTER TABLE lookup_history ALTER COLUMN source_language DROP NOT NULL;

ALTER TABLE lookup_history ADD COLUMN device_owner_id uuid;

UPDATE lookup_history
SET device_owner_id = principal_id
WHERE substring(principal_id::text, 15, 1) = '8';

CREATE INDEX lookup_history_device_owner_idx
    ON lookup_history (device_owner_id, id)
    WHERE device_owner_id IS NOT NULL;
