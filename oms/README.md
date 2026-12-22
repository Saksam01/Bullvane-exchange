# oms

The order management service: accounts, authentication, the order API, risk checks, the double-entry ledger, and settlement of engine output. Spring Boot 4.2, Java 21, PostgreSQL 17, plain SQL through `JdbcClient` (no ORM: every statement that moves money is visible).

```
POST /v1/orders ──► one DB transaction ──────────────────────────────┐
                    1 claim Idempotency-Key                          │
                    2 risk: symbol, tick, ±10% band, order value     │
                    3 lock balance, reserve cash or shares (ledger)  │
                    4 next sequence number for the symbol            │
                    5 insert order + engine command (outbox)         │
                                                                     ▼
          engine thread per symbol ◄── outbox, in sequence order (Kafka in phase 3)
             MatchingEngine.process ─► events for the command
                                         │
          Settlement: one transaction per batch of commands (group commit)
             orders, fills, ledger postings, settled sequence
```

## Money model

- Money is `BIGINT` paise, prices are ticks of ₹0.05, quantities are shares. No floating point anywhere; the API uses decimal strings.
- Every user has an `AVAILABLE` and a `RESERVED` account per asset (INR and each symbol). The platform has `ISSUANCE` accounts (where virtual money and shares come from, the only accounts allowed to go negative) and a `FEES` account.
- Every movement is a journal entry with postings that sum to zero per asset:

| Event | Postings |
|---|---|
| Signup | issuance → user available: ₹10,00,000 (`MINT`) |
| Place BUY | available → reserved: limit × qty + worst-case fee |
| Place SELL | available → reserved: the shares |
| Trade | buyer reserved −(value + fee), seller available +(value − fee), fees +(both fees); seller reserved −shares, buyer available +shares |
| Order ends (filled, cancelled, IOC remainder, FOK kill) | reserved → available: whatever the order still holds (price improvement included) |

Fees: taker 3 bps, maker 1 bp, rounded down so partial fills never cost more than the reservation.

## What makes it correct

| Guarantee | How |
|---|---|
| Journals always balance | Checked in `Ledger.post`, and again by a deferred constraint trigger in PostgreSQL at commit, so even raw SQL can't commit an unbalanced journal. |
| No overdraft | `CHECK (balance >= 0 OR kind = 'ISSUANCE')` on every account. Order placement locks the balance row before checking it. |
| No double spend under concurrency | Balance rows locked `FOR UPDATE`, always in ascending id order to avoid deadlocks (settlement locks every account a batch touches in one statement before it starts); transactions retried on deadlock or serialization failure. A posting is 3 statements whatever its size (lock, update and insert over `unnest` arrays), so locks are held briefly. |
| Idempotent orders | `Idempotency-Key` is claimed by an insert at the start of the transaction. A concurrent duplicate blocks on the unique index, then returns the stored response. Business rejections (insufficient funds) are stored too, so a retry gets the same 422. A key reused with a different body is rejected. |
| Idempotent cancels | The first cancel request marks the order (`cancel_requested_at`, set by a conditional `UPDATE`) and writes one `CANCEL` command. Later requests return the order unchanged, so retries and double clicks can't flood the engine. |
| No dual write | The order, its reservation and the engine command commit in one transaction (transactional outbox). |
| Commands in order | The per-symbol sequence row stays locked until commit, so sequence numbers commit in order. |
| Settled exactly once | Settlement records the last settled sequence in the same transaction as its effects and skips anything at or below it. Journals have a unique `event_ref` as a second guard. |
| Crash recovery | An engine that fails (or is killed via `POST /v1/admin/engines/{symbol}/crash`) is thrown away and rebuilt by replaying the command log up to the settled sequence. The engine is deterministic, so the rebuilt book has the same state hash. |

`GET /v1/system/invariants` checks seven invariants straight from the database: every asset sums to zero; balances equal their postings; every journal balances; no negative balances; reserved balances equal what open orders hold; closed orders hold nothing; every trade has a matching buy and sell.

## API

| Method | Path | |
|---|---|---|
| POST | `/v1/auth/signup`, `/v1/auth/login` | Returns a 15-minute RS256 access token and a refresh token. |
| POST | `/v1/auth/refresh`, `/v1/auth/logout` | Refresh tokens are single use and stored hashed. Reusing a rotated token revokes all of the user's sessions. |
| GET | `/v1/me`, `/v1/balances`, `/v1/fills`, `/v1/ledger` | The ledger view shows each journal entry with all its postings. |
| POST | `/v1/orders` | Header `Idempotency-Key` required. Body: `symbol`, `side`, `type` (LIMIT/MARKET), `tif` (GTC/IOC/FOK), `price` (LIMIT), `qty`. MARKET orders become protected IOC/FOK limits 5% through the reference price. |
| GET | `/v1/orders`, `/v1/orders?open=true&symbol=INFY`, `/v1/orders/{id}` | Each order includes `cancelRequested`. |
| DELETE | `/v1/orders/{id}` | 202: the engine decides; the order may fill first. Idempotent. |
| GET | `/v1/symbols`, `/v1/system/engines`, `/v1/system/invariants` | Symbols are public. `lastPrice` is `null` until a symbol first trades. Each symbol has `status` (`TRADING` or `HALTED`), `haltReason` and `haltedUntil`. |
| POST | `/v1/admin/symbols/{symbol}/halt`, `/v1/admin/symbols/{symbol}/resume` | Admin only. 202 with the command's sequence number: the halt goes through the log like any order. |

Errors are always `{"error":{"code","message"}}` with stable codes such as `INSUFFICIENT_FUNDS`, `PRICE_OUTSIDE_BAND`, `SYMBOL_HALTED`, `IDEMPOTENCY_KEY_REUSED`.

## Halts

A symbol halts in two ways, and both are commands in the log, so a replay halts at the same place:
- **Price band.** The engine's circuit breaker trips when a trade would print more than 5% from the reference price ([details](../engine/README.md#circuit-breaker)). Settlement marks the symbol `HALTED` with `halted_until` 60 s ahead, and `HaltService` sends `RESUME` once that passes.
- **Manual.** An admin calls the halt endpoint. It stays halted until an admin resumes it.

While halted, new orders get 422 `SYMBOL_HALTED`, cancels still work, and the bots leave the symbol alone. Settings live under `bullvane.breaker` (`band-bps`, `window-millis`, `halt-seconds`). `oms_halts_total{reason}` counts halts. Migration `V5__halts.sql` adds the halt columns and lets the outbox hold `HALT` and `RESUME`.

## Tests

32 integration tests run the real service (HTTP layer, security, JWTs) against a real embedded PostgreSQL, and every test ends by checking all seven invariants.

- **OrderLifecycleTest**: a crossing order settles to the paisa (trade at the maker's price, fees, price improvement refunded); cancels release reservations; repeated cancels send one command; market orders; sweeps; users can't see or cancel each other's orders.
- **OrderApiValidationTest**: idempotent retries, including 16 concurrent requests with one key producing exactly one order and one reservation; key reuse; risk rejections; auth; refresh-token rotation and theft detection.
- **LedgerTest**: unbalanced journals are refused by the app and by the database; balances can't go negative; double posting is a no-op; an account created in a rolled-back transaction is never cached.
- **ConservationTest**: 12 traders on 12 threads send about 1,400 random limit, market, IOC and FOK orders and cancels on two symbols while the engines match and settle. Afterwards every invariant holds and each engine's resting orders equal the database's open orders.
- **RecoveryTest**: kill an engine mid-session; the rebuilt book has the same state hash, and an order resting before the crash still fills afterwards.
- **HaltTest**: a manual halt rejects orders but not cancels; a 7% jump trips the breaker, cancels the rest of the order and releases its reservation; the symbol resumes by itself.
- **ChaosTest** (Redpanda in Docker): 6 traders trade while the engine service is hard-killed 6 times, each time mid-batch with a Kafka transaction open. Afterwards every invariant holds, no order is stuck, no trade settled twice, and each book equals a clean replay of the whole log. Last run: 3,362 orders, 1,742 trades, 10 partition restarts from a snapshot. Its first run found a deadlock between settlement and order placement, now fixed (see below).

On this laptop (Windows, data on a laptop disk) the conservation run places about 120 orders per second through the full transactional path; settlement keeps up thanks to group commit. Placement is bound by one durable commit per order, which is the point of an acknowledged order.

## Settlement under load

In Kafka mode, settlement reads the events topic and applies at most 100 commands per transaction. That's few enough that the account rows it locks are released quickly (orders being placed wait on those same rows), and many enough that one commit covers many commands. Account ids are cached in memory, but only after the transaction that saw them has committed.

Each batch first locks every account it can touch, in one statement, in id order. It used to lock them trade by trade. Each trade's accounts were sorted, but across trades they were not, so an order being placed could hold an account settlement needed next while waiting for one it already held. The chaos test hit this about once a second. Placement locks only its owner's two accounts, so with settlement holding all of its accounts up front, no cycle is possible. Load-test numbers and the remaining bottleneck are in the [root README](../README.md#performance-on-this-laptop).

## Metrics and bots

`/actuator/prometheus` serves these metrics:
- `oms_order_place_seconds`: the API transaction.
- `oms_order_ack_seconds`: from order committed until the engine's acceptance is settled.
- `oms_orders_total{result}` and `oms_trades_total`.
- `oms_settlement_batch_seconds`.
- `oms_outbox_unpublished` and `oms_settlement_behind`.
- `oms_invariants_ok`: rechecked every 15 s.
- `oms_halts_total{reason}`.

On start, the order service creates the trading-bot accounts listed in `bullvane.bots.accounts` (see [bots](../bots/README.md)).

## Running

```sh
mvn -q -DskipTests package
java -jar oms/target/oms-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

The `dev` profile starts PostgreSQL inside the process (data kept in `.bullvane-pg/`) and seeds a demo account, `demo@bullvane.dev`, password `demo-trader-2026`, with a few holdings. Without `dev`, point it at any PostgreSQL with `BULLVANE_DB_URL`, `BULLVANE_DB_USER`, `BULLVANE_DB_PASSWORD`, and supply RSA keys in `BULLVANE_JWT_PRIVATE_KEY` / `BULLVANE_JWT_PUBLIC_KEY` (otherwise a throwaway key is generated and tokens die with the process).

## Exchange modes

`bullvane.exchange.mode` chooses how commands reach the engines:

| Mode | Path | Use |
|---|---|---|
| `embedded` (default, `dev` profile) | outbox → engine threads in this process → settlement | No Docker needed. Fast tests. |
| `kafka` (`kafka` profile) | outbox → `KafkaCommandPublisher` → `bullvane.commands` → [engine service](../engine-service/README.md) → `bullvane.events` → `KafkaSettlementConsumer` → settlement | The real architecture. |

In Kafka mode:
- **Publishing** is at least once. The outbox row is marked published only after Kafka acknowledges it. A re-send after a crash is ignored by the engine's sequence check.
- **Settlement** reads `read_committed` and commits Kafka offsets only after the database transaction. Redelivered events are skipped by the settled-sequence check, so the effect is exactly once.

`KafkaPipelineTest` runs the whole path against Redpanda in Docker:
- An order flow settles through Kafka.
- The engine is killed while orders keep arriving. They fill after the restart, and the rebuilt book equals a clean replay of the log.
- A second engine instance fences the first. The trade settles exactly once.
