-- V16: Align database schema with JPA entities.
--
-- 1. Add missing share_items.client_message_id column used for cross-channel deduplication
--    (ShareItem.clientMessageId / ShareItemRepository.findFirstBy*AndClientMessageId).
--    Partial non-unique indexes match the lookup queries while staying safe if an expired
--    row has not yet been reaped.
-- 2. Backfill nulls and enforce NOT NULL on telemetry_events.payload_bytes to match
--    TelemetryEvent.payloadBytes.

ALTER TABLE share_items
    ADD COLUMN IF NOT EXISTS client_message_id VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_share_items_user_client_message_id
    ON share_items (user_id, client_message_id)
    WHERE client_message_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_share_items_session_client_message_id
    ON share_items (session_id, client_message_id)
    WHERE client_message_id IS NOT NULL;

UPDATE telemetry_events
SET payload_bytes = 0
WHERE payload_bytes IS NULL;

ALTER TABLE telemetry_events
    ALTER COLUMN payload_bytes SET NOT NULL;
