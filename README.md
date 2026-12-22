# Bullvane Exchange

A simulated stock exchange built to be inspected: a deterministic matching engine per symbol, a durable sequenced log, a double-entry ledger, live market data, trading bots, and crash recovery you can watch.

Virtual money only. Not a broker, not connected to any real exchange.

The full design is in [`../PLAN.md`](../PLAN.md) for now; it moves to `docs/ARCHITECTURE.md` in this repository.

## Modules

| Module | Status | What it is |
|---|---|---|
| [`engine`](engine/README.md) | Phase 1 done | Single-threaded matching engine: price-time priority, partial fills, MARKET / IOC / FOK, self-trade prevention, replay-safe sequencing. Tested against a reference matcher on 1,000,000 random orders. |
| [`protocol`](protocol/src/main/java/dev/bullvane/protocol) | Phase 3 done | Kafka topic layout and the command / event messages shared by the services. |
| [`engine-service`](engine-service/README.md) | Phase 3 done | The engines as a Kafka consume-match-produce service: one partition and thread per symbol, exactly-once transactions, zombie fencing, rebuild from the log, self-restarting workers. |
| [`oms`](oms/README.md) | Phases 2–3 done | Accounts and JWT auth, idempotent order and cancel APIs, risk checks, reservations, double-entry ledger in PostgreSQL, outbox, settlement, crash rebuild. 29 integration tests against real PostgreSQL. |
| [`marketdata`](marketdata/README.md) | Phase 4 done | Books, trades, candles and tickers over WebSockets, rebuilt from the event log. Sequence numbers, resync, and slow-client conflation. |
| [`bots`](bots/README.md) | Phase 5 done | Market makers, noise and momentum traders that trade through the public API. Four load levels, switchable live. |
| [`ops`](ops/README.md) | Phase 5 done | Prometheus and a provisioned Grafana dashboard: throughput, p50/p99 latency, Kafka lag, backlogs, ledger invariants. |
| `web` | Planned | Terminal, portfolio, ledger and system console (designs ready). |

## Build

Needs JDK 21 and Maven 3.9.

Needs Docker for the full stack and the Kafka pipeline tests.

```sh
mvn install          # all 92 tests, about 3 minutes (the Kafka tests start Redpanda in Docker)
mvn test -Pdeep      # also the 1,000,000-order differential run
```

### Run the full stack

```sh
mvn -q -DskipTests package
docker compose up -d                                                    # PostgreSQL, Redpanda, Prometheus, Grafana
java -jar engine-service/target/engine-service-0.1.0-SNAPSHOT-exec.jar   # engines, status on :8082
java -jar oms/target/oms-0.1.0-SNAPSHOT.jar --spring.profiles.active=kafka   # API on :8081
java -jar marketdata/target/marketdata-0.1.0-SNAPSHOT.jar                   # WebSockets on :8083
java -jar bots/target/bots-0.1.0-SNAPSHOT.jar                               # bots on :8084
```

The bots start trading at once. Dashboard: http://localhost:3000. Change the load with `curl -X PUT localhost:8084/v1/bots/level -H 'Content-Type: application/json' -d '{"level":"BUSY"}'` (`OFF`, `CALM`, `BUSY`, `STRESS`).

Watch the streams while `python scripts/load.py 20` runs: `node scripts/ws-check.mjs 20 INFY TCS`.

Demo login: `demo@bullvane.dev` / `demo-trader-2026` (local seed data).

Without Docker, `--spring.profiles.active=dev` runs the order service alone, with PostgreSQL and the engines inside the process.

### The crash demo

1. Start trading load: `python scripts/load.py 25`.
2. While it runs, hard-kill the engine service process.
3. Orders keep being accepted. They wait in Kafka as `PENDING_NEW`.
4. Start the engine service again. It replays the log, rebuilds every book, and matches the queued orders.
5. Check `GET /v1/system/invariants`: all seven hold. `GET /v1/system/engines` shows each book's state hash, which equals a clean replay of the full command log.

With the bots running at BUSY, the engine was restarted mid-trading. It rebuilt all 10 books from 63,000 commands in 8 s, every partition in parallel, while orders queued in Kafka. The ledger invariants held throughout, and the dashboard shows the dip and recovery. Rebuild time grows with the log; phase 6 adds snapshots.

Earlier run with the load script: 663 orders in 25 s with the engine killed mid-load. 132 orders were queued while it was down. The rebuild took about 1 s. Afterwards nothing was pending, every invariant held, and the INFY and TCS hashes matched a clean replay exactly.

## Performance on this laptop

Measured with the bots, one minute per level, from the Prometheus histograms. The laptop is an HP ProBook (4 cores), running all five services plus Docker Desktop.

| Load | Orders / s | Engine match p50 | Place API p50 | Order to ack p50 |
|---|---|---|---|---|
| CALM | 15 | 3.4 µs | 53 ms | 0.45 s |
| BUSY | 23 | 3.3 µs | 53 ms | 3.8 s |
| STRESS | 32 | 2.6 µs | 56 ms | 19 s (settlement behind) |

**The engine is never the limit.** It matches in microseconds and its Kafka lag stays at 0. The limit is settlement in PostgreSQL. Settling one command takes about 25 statements, and each statement is a round trip from Windows into Docker Desktop: about 1 ms at the median, 16 ms at p99. On a Linux host with everything on one Docker network, a round trip is closer to 0.1 ms.

Load testing found and fixed these:

| Found under load | Fix |
|---|---|
| Settlement held locks for up to 15 s while orders queued behind it | At most 100 commands per settlement transaction |
| One ledger posting took 1 + 2 statements per account | 3 statements total, using `unnest` over arrays; accounts are still locked in id order |
| Every account lookup was a round trip | Account ids cached in memory, added only after the transaction that saw them commits |
| Each cancel request sent the engine another `CANCEL` command | Cancel is idempotent: only the first request writes a command |
| 8 of 10 engine partitions failed on a cold start and stayed down | `initTransactions` timeouts retried; workers restart themselves with backoff |
| `GET /v1/symbols` showed ₹0.00 for stocks that had never traded | `wasNull()` was checked against the wrong column |

Result: at calm load, order-to-ack time fell from 3.3 s to 0.45 s, and stress throughput rose from 17–22 to 32 orders/s.

The next step for throughput is settling in JDBC batches (a few round trips per poll instead of 25 per command), or deploying the services next to PostgreSQL. That is phase 8.

