# Observability

Prometheus scrapes every service every 2 seconds. Grafana shows it on one provisioned dashboard: **http://localhost:3000**, read-only without logging in.

```sh
docker compose up -d        # also starts Prometheus (:9090) and Grafana (:3000)
```

| Service | Metrics endpoint |
|---|---|
| order service | `:8081/actuator/prometheus` |
| engine service | `:8082/metrics` (plain JDK HTTP server, Micrometer registry) |
| market data | `:8083/actuator/prometheus` |
| bots | `:8084/actuator/prometheus` |

## What the dashboard answers

| Question | Metric |
|---|---|
| How much is trading? | `oms_orders_total{result}`, `oms_trades_total`, `engine_commands_total` |
| How long does an order take? | `oms_order_place_seconds` (the API transaction), `oms_order_ack_seconds` (committed until the engine's acceptance is settled: the latency a trader feels) |
| How fast is matching? | `engine_match_seconds`, one command inside the engine; histogram from 100 ns |
| What does exactly-once cost? | `engine_txn_commit_seconds`: send offsets + commit, once per batch |
| Is anything falling behind? | `engine_consumer_lag`, `md_consumer_lag`, `oms_outbox_unpublished`, `oms_settlement_behind` |
| Is the money right? | `oms_invariants_ok` and `oms_invariant{check}`: the 7 ledger invariants, rechecked every 15 s |
| Did a worker crash and restart? | `engine_worker_restarts_total{partition}` |
| Are slow WebSocket clients being handled? | `md_clients`, `md_conflations_total`, `md_disconnects_slow_total` |
| Is a symbol halted, and why? | `oms_symbols_halted` (right now), `oms_halts_total{reason}` (`PRICE_BAND` or `MANUAL`) |
| Are snapshots keeping recovery short? | `engine_snapshots_total{partition}`, `engine_snapshot_write_seconds` |

The dashboard lives in [`grafana/dashboards/bullvane.json`](grafana/dashboards/bullvane.json). It is loaded on start, so changes go in the file, not just in the UI. Grafana is meant to re-read the file every 10 s, but through a Docker Desktop bind mount on Windows it sometimes doesn't; `docker compose restart grafana` always works.
