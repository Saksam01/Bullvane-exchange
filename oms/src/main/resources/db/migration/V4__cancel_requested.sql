-- When the owner asked to cancel. Set once: a repeated cancel request returns the order without sending the
-- engine another CANCEL command, so retries and double clicks cannot flood the command log.
ALTER TABLE orders ADD COLUMN cancel_requested_at TIMESTAMPTZ;
