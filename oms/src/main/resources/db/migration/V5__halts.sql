-- Circuit breakers. HALT and RESUME are engine commands too, sequenced in the log like orders, so a replay
-- halts and resumes at exactly the same points. They concern no order, so order_id and user_id are empty.
ALTER TABLE outbox DROP CONSTRAINT outbox_command_check;
ALTER TABLE outbox ADD CONSTRAINT outbox_command_check CHECK (command IN ('NEW_ORDER', 'CANCEL', 'HALT', 'RESUME'));
ALTER TABLE outbox ALTER COLUMN order_id DROP NOT NULL;
ALTER TABLE outbox ALTER COLUMN user_id DROP NOT NULL;

-- Set by settlement from the engine's HALTED event. halted_until is when the order service sends RESUME
-- for a price-band halt; a manual halt has none and waits for an operator.
ALTER TABLE symbols ADD COLUMN halt_reason  TEXT;
ALTER TABLE symbols ADD COLUMN halted_at    TIMESTAMPTZ;
ALTER TABLE symbols ADD COLUMN halted_until TIMESTAMPTZ;
