-- #352: a meaning knot's identity is its key, not its label.
--
-- Until now the importer derived a knot's id from its label, so fixing a
-- typo filed a second knot instead of correcting the first. The label is
-- display text and may be edited; the key is the fixture-local identity a
-- seed and its imports share. This migration adds the key column, backfills
-- it from the label (importSeed has no production caller, so no deployed
-- database holds knots yet — the backfill only keeps existing rows valid and
-- does not re-key their ids), and moves the UNIQUE constraint from the
-- label to the key: one row per knot key, labels free to repeat.

ALTER TABLE meaning_knots ADD COLUMN knot_key text;

UPDATE meaning_knots SET knot_key = label;

ALTER TABLE meaning_knots ALTER COLUMN knot_key SET NOT NULL;

ALTER TABLE meaning_knots DROP CONSTRAINT meaning_knots_label_unique;

ALTER TABLE meaning_knots ADD CONSTRAINT meaning_knots_key_unique UNIQUE (knot_key);