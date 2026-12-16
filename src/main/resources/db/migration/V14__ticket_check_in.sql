-- V14: cryptographically verifiable ticket codes and staff check-in tracking.
ALTER TABLE tickets
    ADD COLUMN ticket_code   VARCHAR(32) UNIQUE,
    ADD COLUMN checked_in_at TIMESTAMPTZ NULL,
    ADD COLUMN checked_in_by BIGINT      NULL REFERENCES users(id) ON DELETE RESTRICT;

-- Backfill any pre-existing tickets with a deterministic, unique code so legacy rows can also
-- be issued signed passes and checked in without violating uniqueness.
UPDATE tickets
   SET ticket_code = 'CB-' || UPPER(SUBSTRING(MD5('ticket-' || id::text || '-' || created_at::text) FROM 1 FOR 12))
 WHERE ticket_code IS NULL;

CREATE INDEX idx_tickets_checked_in_at ON tickets (checked_in_at) WHERE checked_in_at IS NOT NULL;
