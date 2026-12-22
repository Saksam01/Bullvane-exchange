-- Bullvane order management schema.
-- Money is BIGINT paise. Prices are BIGINT ticks (1 tick = 5 paise). Quantities are BIGINT shares.

CREATE TABLE users (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email         TEXT        NOT NULL UNIQUE,
    password_hash TEXT        NOT NULL,
    display_name  TEXT        NOT NULL,
    role          TEXT        NOT NULL DEFAULT 'TRADER' CHECK (role IN ('TRADER', 'BOT', 'ADMIN')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE refresh_tokens (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT      NOT NULL REFERENCES users (id),
    token_hash  TEXT        NOT NULL UNIQUE,      -- SHA-256 of the token; the token itself is never stored
    expires_at  TIMESTAMPTZ NOT NULL,
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX refresh_tokens_user ON refresh_tokens (user_id);

CREATE TABLE symbols (
    symbol           TEXT   PRIMARY KEY,
    name             TEXT   NOT NULL,
    ref_price_ticks  BIGINT NOT NULL CHECK (ref_price_ticks > 0),   -- opening reference price
    last_price_ticks BIGINT CHECK (last_price_ticks > 0),           -- last trade, set by settlement
    status           TEXT   NOT NULL DEFAULT 'TRADING' CHECK (status IN ('TRADING', 'HALTED'))
);

-- Per-symbol command sequence. Order placement increments it inside its transaction, so the row
-- lock is held until commit: commit order equals sequence order, and the engine can drop any
-- command whose sequence it has already seen.
CREATE TABLE symbol_sequences (
    symbol   TEXT   PRIMARY KEY REFERENCES symbols (symbol),
    next_seq BIGINT NOT NULL DEFAULT 1
);

-- Highest command sequence whose engine events are fully settled, per symbol.
CREATE TABLE settlement_progress (
    symbol      TEXT   PRIMARY KEY REFERENCES symbols (symbol),
    applied_seq BIGINT NOT NULL DEFAULT 0
);

-- ---------------------------------------------------------------- ledger

CREATE TABLE accounts (
    id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id BIGINT REFERENCES users (id),            -- NULL for platform accounts
    asset    TEXT   NOT NULL,                         -- 'INR' or a symbol
    kind     TEXT   NOT NULL CHECK (kind IN ('AVAILABLE', 'RESERVED', 'ISSUANCE', 'FEES')),
    balance  BIGINT NOT NULL DEFAULT 0,
    -- Only issuance accounts (where virtual money and shares come from) may go negative.
    CONSTRAINT balance_never_negative CHECK (balance >= 0 OR kind = 'ISSUANCE'),
    CONSTRAINT platform_accounts_have_no_owner CHECK ((owner_id IS NULL) = (kind IN ('ISSUANCE', 'FEES'))),
    UNIQUE NULLS NOT DISTINCT (owner_id, asset, kind),
    UNIQUE (id, asset)
);

CREATE TABLE journal (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_ref   TEXT        NOT NULL UNIQUE,         -- makes every posting idempotent
    type        TEXT        NOT NULL CHECK (type IN ('MINT', 'ISSUE', 'RESERVE', 'RELEASE', 'TRADE')),
    order_id    BIGINT,
    description TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE postings (
    journal_id BIGINT NOT NULL REFERENCES journal (id),
    account_id BIGINT NOT NULL,
    asset      TEXT   NOT NULL,
    amount     BIGINT NOT NULL CHECK (amount <> 0),
    PRIMARY KEY (journal_id, account_id),
    -- A posting can only touch an account of the same asset.
    FOREIGN KEY (account_id, asset) REFERENCES accounts (id, asset)
);
CREATE INDEX postings_account ON postings (account_id, journal_id DESC);

-- Double entry, enforced by the database: at commit, every journal must sum to zero per asset.
CREATE FUNCTION check_journal_balanced() RETURNS trigger AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM postings WHERE journal_id = NEW.journal_id
               GROUP BY asset HAVING SUM(amount) <> 0) THEN
        RAISE EXCEPTION 'journal % does not balance', NEW.journal_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER postings_balance
    AFTER INSERT ON postings DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_balanced();

-- ---------------------------------------------------------------- orders

CREATE TABLE orders (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES users (id),
    symbol        TEXT        NOT NULL REFERENCES symbols (symbol),
    seq           BIGINT      NOT NULL,              -- command sequence of the new-order command
    side          TEXT        NOT NULL CHECK (side IN ('BUY', 'SELL')),
    type          TEXT        NOT NULL CHECK (type IN ('LIMIT', 'MARKET')),
    tif           TEXT        NOT NULL CHECK (tif IN ('GTC', 'IOC', 'FOK')),
    price_ticks   BIGINT      CHECK (price_ticks > 0),  -- limit, or the protection price of a MARKET order
    qty           BIGINT      NOT NULL CHECK (qty > 0),
    filled_qty    BIGINT      NOT NULL DEFAULT 0,
    notional      BIGINT      NOT NULL DEFAULT 0,    -- paise traded so far, for the average price
    status        TEXT        NOT NULL CHECK (status IN ('PENDING_NEW', 'NEW', 'PARTIALLY_FILLED', 'FILLED', 'CANCELLED', 'REJECTED')),
    reason        TEXT,
    reserve_asset TEXT        NOT NULL,
    reserved      BIGINT      NOT NULL CHECK (reserved > 0),
    consumed      BIGINT      NOT NULL DEFAULT 0,    -- used by fills
    released      BIGINT      NOT NULL DEFAULT 0,    -- handed back to available
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (filled_qty BETWEEN 0 AND qty),
    CHECK (consumed >= 0 AND released >= 0 AND consumed + released <= reserved),
    UNIQUE (symbol, seq)
);
CREATE INDEX orders_user ON orders (user_id, id DESC);
CREATE INDEX orders_open ON orders (user_id) WHERE status IN ('PENDING_NEW', 'NEW', 'PARTIALLY_FILLED');

CREATE TABLE fills (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id    BIGINT      NOT NULL REFERENCES orders (id),
    user_id     BIGINT      NOT NULL REFERENCES users (id),
    symbol      TEXT        NOT NULL,
    trade_id    BIGINT      NOT NULL,
    side        TEXT        NOT NULL,
    price_ticks BIGINT      NOT NULL,
    qty         BIGINT      NOT NULL CHECK (qty > 0),
    fee         BIGINT      NOT NULL CHECK (fee >= 0),
    liquidity   TEXT        NOT NULL CHECK (liquidity IN ('MAKER', 'TAKER')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (symbol, trade_id, order_id)
);
CREATE INDEX fills_user ON fills (user_id, id DESC);

-- One row per (user, Idempotency-Key). Inserted first in the order transaction, so a concurrent
-- request with the same key waits on the unique index and then reads the stored response.
CREATE TABLE idempotency_keys (
    user_id       BIGINT      NOT NULL REFERENCES users (id),
    key           TEXT        NOT NULL,
    request_hash  TEXT        NOT NULL,
    status_code   INT         NOT NULL,              -- 0 while the first request is in flight
    response_body TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, key)
);

-- Commands for the matching engine, written in the same transaction as the order (no dual write).
-- The relay publishes them in (symbol, seq) order. Kept after publishing: it is the command log
-- the engine is rebuilt from.
CREATE TABLE outbox (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    symbol       TEXT        NOT NULL REFERENCES symbols (symbol),
    seq          BIGINT      NOT NULL,
    command      TEXT        NOT NULL CHECK (command IN ('NEW_ORDER', 'CANCEL')),
    order_id     BIGINT      NOT NULL,
    user_id      BIGINT      NOT NULL,
    side         TEXT,
    tif          TEXT,
    price_ticks  BIGINT,
    qty          BIGINT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ,
    UNIQUE (symbol, seq)
);
CREATE INDEX outbox_unpublished ON outbox (symbol, seq) WHERE published_at IS NULL;
