-- #165: report decisions and content moderation (part of #3).
--
-- The owner's 2026-12-20 "all defaults" answer on #165 fixes the review
-- policy: pending becomes dismissed or actioned; moderators may edit or
-- remove comments and senses; removal is a tombstone; public reads hide
-- removed content; linked history shows that the item was removed. This
-- migration carries the schema facts that policy needs. No stored row
-- changes meaning: every reports row is `pending` and the new CHECK admits
-- it unchanged, and every existing audit row is a proposal decision the
-- widened CHECKs still admit.
--
--   reports.status
--                     V13 pinned the vocabulary to `pending` with its own
--                     CHECK, exactly as its comment says #165 would extend:
--                     the dismiss and actioned verdicts land here, so the
--                     pin is replaced by the full review vocabulary.
--
--   sense_comments.removed_at and senses.removed_at
--                     the tombstone. NULL means the row is live; a stored
--                     instant means the row was removed at that instant and
--                     the public read paths hide it. Nothing here deletes a
--                     row: the tombstone is what makes "removal is a
--                     tombstone" and "linked history shows that the item was
--                     removed" structural — the row, its id, and its links
--                     survive, and the audit entry (#164's table) records
--                     who removed it and when. The instant is the stored
--                     instant, truncated to the microseconds `timestamptz`
--                     keeps before it is written.
--
--   moderation_audit
--                     the first audit writer beyond proposals extends the
--                     vocabulary the same way V14 extended V11's pin: the
--                     `action` CHECK grows the report-decision and content
--                     verdicts (`dismiss`, `edit`, `remove`, `actioned` —
--                     the last records a report's actioned transition when
--                     the decision's content change found the row already
--                     tombstoned), and the
--                     `target_kind` CHECK grows the three kinds a moderator
--                     acts on (`report`, `comment`, `sense`). A comment and
--                     a report are named by the bigint identity their own
--                     table carries, so `target_id` serves them; a sense is
--                     named by its dashed UUID, which a bigint cannot carry,
--                     so the new nullable `target_uuid` column serves it and
--                     the shape CHECK pins that exactly one of the two is
--                     set — the same one-name-per-entry rule V14's single
--                     `target_id` carried structurally.

ALTER TABLE reports
    DROP CONSTRAINT reports_status_pending;

ALTER TABLE reports
    ADD CONSTRAINT reports_status_review CHECK (status IN ('pending', 'dismissed', 'actioned'));

ALTER TABLE sense_comments ADD COLUMN removed_at timestamptz;

ALTER TABLE senses ADD COLUMN removed_at timestamptz;

ALTER TABLE moderation_audit
    DROP CONSTRAINT moderation_audit_action;

ALTER TABLE moderation_audit
    ADD CONSTRAINT moderation_audit_action CHECK (
        action IN ('approve', 'reject', 'dismiss', 'edit', 'remove', 'actioned')
    );

ALTER TABLE moderation_audit
    DROP CONSTRAINT moderation_audit_target_kind;

ALTER TABLE moderation_audit
    ADD CONSTRAINT moderation_audit_target_kind CHECK (
        target_kind IN ('proposal', 'report', 'comment', 'sense')
    );

ALTER TABLE moderation_audit ADD COLUMN target_uuid uuid;

ALTER TABLE moderation_audit ALTER COLUMN target_id DROP NOT NULL;

ALTER TABLE moderation_audit
    ADD CONSTRAINT moderation_audit_target_id_shape CHECK (
        (target_id IS NULL) <> (target_uuid IS NULL)
    );