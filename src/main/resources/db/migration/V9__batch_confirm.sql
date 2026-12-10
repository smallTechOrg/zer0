-- SMA-191 Phase 7: one Confirm per batch (spec/architecture.md › V9).
-- The batch is every pending_call row of one turn_id; the Confirm all / Cancel buttons carry the turn id.
-- Any teammate with editor access on every agent in the batch may decide; decided_by is the Slack user who pressed
-- (the calls run as that person). position is the order of the call in the batch (0-based); rows from before this
-- migration have none and are ordered by id.
ALTER TABLE pending_call ADD COLUMN decided_by TEXT;
ALTER TABLE pending_call ADD COLUMN position INT;

COMMENT ON COLUMN pending_call.requested_by IS 'Slack user who asked (the batch''s asker)';
COMMENT ON COLUMN pending_call.decided_by IS 'Slack user who pressed Confirm or Cancel; the calls run as this person';
COMMENT ON COLUMN pending_call.position IS 'Order of the call in its batch (0-based); NULL for rows before V9';
