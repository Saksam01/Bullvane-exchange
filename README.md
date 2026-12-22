# Bullvane Exchange

A simulated stock exchange built to be inspected: a deterministic matching engine per symbol, a durable sequenced log, a double-entry ledger, live market data, trading bots, and crash recovery you can watch.

Virtual money only. Not a broker, not connected to any real exchange.

The full design is in [`../PLAN.md`](../PLAN.md) for now; it moves to `docs/ARCHITECTURE.md` in this repository.

## Modules

| Module | Status | What it is |
|---|---|---|
| [`engine`](engine/README.md) | Phase 1 done | Single-threaded matching engine: price-time priority, partial fills, MARKET / IOC / FOK, self-trade prevention, replay-safe sequencing. Tested against a reference matcher on 1,000,000 random orders. |
| [`protocol`](protocol/src/main/java/dev/bullvane/protocol) | Phase 3 done | Kafka topic layout and the command / event messages shared by the services. |
| [`engine-service`](engine-service/README.md) | Phase 3 done | The engines as a Kafka consume-match-produce service: one partition and thread per symbol, exactly-once transactions, zombie fencing, rebuild from the log. |
| [`oms`](oms/README.md) | Phases 2–3 done | Accounts and JWT auth, idempotent order API, risk checks, reservations, double-entry ledger in PostgreSQL, outbox, settlement, crash rebuild. 23 integration tests against real PostgreSQL. |
| `marketdata` | Planned | L2 books, trades, candles, WebSocket fan-out with sequence numbers and resync. |
| `bots` | Planned | Market makers, noise and momentum traders. |
| `web` | Planned | Terminal, portfolio, ledger and system console (designs ready). |

## Build

Needs JDK 21 and Maven 3.9.

Needs Docker for the full stack and the Kafka pipeline tests.

```sh
mvn install          # all 68 tests, about 2 minutes (the Kafka tests start Redpanda in Docker)
mvn test -Pdeep      # also the 1,000,000-order differential run
```

### Run the full stack

```sh
mvn -q -DskipTests package
docker compose up -d                                                    # PostgreSQL + Redpanda
java -jar engine-service/target/engine-service-0.1.0-SNAPSHOT-exec.jar   # engines, status on :8082
java -jar oms/target/oms-0.1.0-SNAPSHOT.jar --spring.profiles.active=kafka   # API on :8081
```

Demo login: `demo@bullvane.dev` / `demo-trader-2026` (local seed data).

Without Docker, `--spring.profiles.active=dev` runs the order service alone, with PostgreSQL and the engines inside the process.

### The crash demo

1. Start trading load: `python scripts/load.py 25`.
2. While it runs, hard-kill the engine service process.
3. Orders keep being accepted. They wait in Kafka as `PENDING_NEW`.
4. Start the engine service again. It replays the log, rebuilds every book, and matches the queued orders.
5. Check `GET /v1/system/invariants`: all seven hold. `GET /v1/system/engines` shows each book's state hash, which equals a clean replay of the full command log.

Last run on this laptop: 663 orders in 25 s with the engine killed mid-load. 132 orders were queued while it was down. The rebuild took about 1 s. Afterwards nothing was pending, every invariant held, and the INFY and TCS hashes matched a clean replay exactly.
