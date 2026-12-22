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
| **Duplicate commands** | Commands re-published by the order service after a crash carry an already-applied sequence number. The engine ignores them, so they produce no events. |

## Run

```sh
docker compose up -d                       # Redpanda + PostgreSQL
java -jar engine-service/target/engine-service-0.1.0-SNAPSHOT-exec.jar
curl localhost:8082/status                 # every partition's state; every book's seq, depth and state hash
```

Environment: `BULLVANE_KAFKA` (default `localhost:19092`), `STATUS_PORT` (default `8082`).

## Next

Replaying the whole log on every start is fine at demo scale: about 100 commands per symbol rebuild in roughly a second, mostly Kafka connection setup. Phase 5 adds periodic snapshots (book + offset + state hash), so recovery is snapshot + tail.
