# engine-service

Runs the matching engines as a Kafka service. Plain Java 21 and `kafka-clients`, no framework.

```
bullvane.commands (partition p) ──► PartitionWorker p ──► bullvane.events (partition p)
        one partition per symbol         one thread, one consumer,       one record per command
                                         one transactional producer
```

## Guarantees

| | How |
|---|---|
| **One writer per symbol** | Each symbol has its own partition. Each partition has one thread and a fixed transactional id, `bullvane-engine-<p>`. |
| **Exactly once** | Each poll is one Kafka transaction: the events of every command in it, plus the new consumer offset, commit together or not at all. Readers use `read_committed`, so events from an aborted batch are never seen. |
| **Zombie fencing** | A new instance's `initTransactions` bumps the producer epoch. A still-running old instance gets `ProducerFencedException` on its next write and stops. Two engines can never both publish for a symbol. |
| **Crash recovery** | On start, each worker replays the command log from offset 0 to the committed offset without producing anything, then goes live. The engine is deterministic, so the rebuilt books are the ones that died. |
| **Book changes for market data** | After each command the worker reports which of the top 20 levels per side changed (`DepthTracker`). After a rebuild it takes the rebuilt book as already published, so subscribers see only real changes. |
| **Duplicate commands** | Commands re-published by the order service after a crash carry an already-applied sequence number. The engine ignores them, so they produce no events. |

## Workers restart themselves

A worker that fails for any reason other than being fenced starts again from scratch: new Kafka clients, and books rebuilt from the log. It backs off 1, 2, 4 ... 30 s between attempts. Rebuilding is always safe, because the log is the source of truth and nothing uncommitted was ever published. `GET /status` reports each partition's restarts, and so does the metric `engine_worker_restarts_total`.

A cold broker can take longer than `max.block.ms` to answer `initTransactions`. Kafka documents that timeout as retriable, so the worker keeps calling until the coordinator answers.

## Metrics

`GET :8082/metrics` (Prometheus format):
- `engine_match_seconds`: one command, inside the engine. The histogram starts at 100 ns.
- `engine_txn_commit_seconds`
- `engine_commands_total`
- `engine_consumer_lag`
- `engine_resting_orders`
- `engine_worker_restarts_total`
- JVM memory, GC and threads

## A Kafka client detail worth knowing

After a producer is fenced, its next `sendOffsetsToTransaction` can wait for a coordinator response that never arrives, by default for up to 60 s. The test for fencing caught this. Workers set `max.block.ms` to 5 s and recognise fencing anywhere in an exception's cause chain, so a fenced worker stops within seconds and reports `FENCED`.

## Run

```sh
docker compose up -d                       # Redpanda + PostgreSQL
java -jar engine-service/target/engine-service-0.1.0-SNAPSHOT-exec.jar
curl localhost:8082/status                 # every partition's state; every book's seq, depth and state hash
```

Environment: `BULLVANE_KAFKA` (default `localhost:19092`), `STATUS_PORT` (default `8082`).

## Next

Replaying the whole log on every start is fine at demo scale: about 100 commands per symbol rebuild in roughly a second, mostly Kafka connection setup. Phase 5 adds periodic snapshots (book + offset + state hash), so recovery is snapshot + tail.
