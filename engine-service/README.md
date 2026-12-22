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
| **Crash recovery** | On start, each worker loads its latest snapshot, replays only the commands after it without producing anything, then goes live. The engine is deterministic, so the rebuilt books are the ones that died. |
| **Book changes for market data** | After each command the worker reports which of the top 20 levels per side changed (`DepthTracker`). After a rebuild it takes the rebuilt book as already published, so subscribers see only real changes. |
| **Duplicate commands** | Commands re-published by the order service after a crash carry an already-applied sequence number. The engine ignores them, so they produce no events. |

## Snapshots

Every `BULLVANE_SNAPSHOT_EVERY` commands (default 5,000) a worker writes a snapshot of its partition's books to `bullvane.snapshots`: the resting orders in queue order, the last sequence and trade id, the circuit breaker's state, the command offset it covers, and each book's state hash.

- **Atomic with the batch.** The snapshot is part of the same Kafka transaction as the batch's events and offset. An aborted batch takes its snapshot with it, so a snapshot never describes state that was not committed.
- **Compacted.** The topic is keyed by partition (`p0` ... `p9`) and compacted, so Kafka keeps only the latest snapshot of each.
- **Checked on load.** Restoring recomputes each book's state hash and refuses the snapshot if any differs. The worker then falls back to a full replay from offset 0. A snapshot can only speed recovery up; it can never make it wrong.
- **Never ahead of the log.** A worker uses the newest snapshot at or below its committed offset.

`SnapshotRecoveryTest` restarts from a snapshot and checks the books equal a full replay, and that a corrupted snapshot is refused. The engine's `SnapshotTest` restores at intervals through 60,000 random commands and checks every event and hash is unchanged.

## Circuit breaker

Each engine halts its symbol when a trade would print more than `BULLVANE_BAND_BPS` (default 500, that is 5%) away from the reference price. The reference is the last trade price at the start of each `BULLVANE_BAND_WINDOW_MS` window (default 5 minutes). The breaker uses each command's Kafka record timestamp, set by the order service, never the wall clock, so a replay halts at exactly the same command. See [the engine README](../engine/README.md#circuit-breaker).

**Known limitation:** the band settings come from the environment, not from the log. Replaying a log with different settings than it was written with (for example, a phase 5 log from before the breaker existed) can halt where the original run traded, and the rebuilt books would then differ from what was settled. The fix is to record the settings in the log as a command, so a replay always uses the ones in force at the time. Until then, keep the settings fixed for the life of a log.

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

`engine_snapshots_total` counts snapshots written and `engine_snapshot_write_seconds` times them. `GET /status` shows, per partition, the offset the last restart restored from (`-1` for a full replay) and, per symbol, whether it is halted.

## A Kafka client detail worth knowing

After a producer is fenced, its next `sendOffsetsToTransaction` can wait for a coordinator response that never arrives, by default for up to 60 s. The test for fencing caught this. Workers set `max.block.ms` to 5 s and recognise fencing anywhere in an exception's cause chain, so a fenced worker stops within seconds and reports `FENCED`.

## Run

```sh
docker compose up -d                       # Redpanda + PostgreSQL
java -jar engine-service/target/engine-service-0.1.0-SNAPSHOT-exec.jar
curl localhost:8082/status                 # every partition's state; every book's seq, depth and state hash
```

Environment: `BULLVANE_KAFKA` (default `localhost:19092`), `STATUS_PORT` (default `8082`), `BULLVANE_SNAPSHOT_EVERY` (default `5000`), `BULLVANE_BAND_BPS` (default `500`; `0` turns the breaker off), `BULLVANE_BAND_WINDOW_MS` (default `300000`). `BULLVANE_RESTORE_SNAPSHOTS=false` ignores snapshots and replays the whole log, to compare.

`EngineService.kill()` stops every worker wherever it is, abandoning any open transaction, the way `kill -9` would. The chaos test uses it.
