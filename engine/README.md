# engine

The matching engine for one symbol. Plain Java 21: no framework, no I/O, no clock, no randomness, no locks. Commands go in, events come out, and the output is a pure function of the input sequence. That property is what makes crash recovery possible: rebuild the book by replaying the log.

```
sequenced commands ──► MatchingEngine.process(seq, command) ──► EventSink callbacks
 (Kafka offset = seq)        OrderBook (one per symbol,             accepted / rejected / trade /
                              owned by one thread)                   cancelled / cancelRejected
```

## Matching rules

| Rule | Detail |
|---|---|
| Price-time priority | Best price first; within a price, the oldest order first (FIFO per level). |
| Trade price | Always the resting (maker) order's price. An aggressive order gets the price improvement. |
| Partial fills | An incoming order sweeps levels until filled or no longer crossing. A partially filled resting order keeps its place in the queue. |
| LIMIT GTC | Remainder rests in the book. |
| LIMIT IOC | Remainder is cancelled (`IOC_REMAINDER`). |
| FOK | Checks liquidity first. If the full quantity can't fill now, nothing trades (`FOK_UNFILLED`). |
| MARKET | Sweeps at any price, never rests (`MARKET_REMAINDER`). Must be IOC or FOK. |
| Self-trade prevention | If the incoming order would trade with the same account's resting order, the resting order is cancelled (`SELF_TRADE`) and matching continues. FOK does not count the account's own orders as liquidity. |
| Cancel | Only the owner can cancel. Unknown, filled or already cancelled orders are rejected. |
| Sequencing | A command whose sequence number is not above the last one is ignored, so replaying the log is safe. Gaps are allowed (Kafka transactional offsets aren't contiguous). |

Prices are `long` ticks (1 tick = ₹0.05) and quantities are `long` shares, so all arithmetic is exact.

## Data structures

- Each side is a `TreeMap<Long, PriceLevel>`: bids descending, asks ascending. Finding the best price is O(log L) for L levels.
- A `PriceLevel` is an intrusive doubly linked list of `Order` nodes, oldest first, with a running total for Level 2 depth.
- A `HashMap<Long, Order>` indexes live orders, so a cancel is O(1) after the lookup.
- `stateHash()` is a 64-bit fingerprint of every resting order in priority order, the trade counter, the last sequence and the circuit breaker's state. Recovery compares it before and after a restart.

## Circuit breaker

A price band per symbol, checked inside the matching loop before each price level is taken:

- The **reference price** is the last trade price at the start of each window (5 minutes by default). Before the first trade there is no reference and no band.
- If the next level is more than the band (5% by default) away from the reference, the symbol **halts** before that level trades. Fills at levels inside the band stand. The rest of the incoming order is cancelled (`CIRCUIT_BREAKER`), and the engine emits `Halted(PRICE_BAND, reference, trigger price)`.
- While halted, new orders are rejected (`SYMBOL_HALTED`). Cancels still work, so traders can pull orders.
- `Halt` and `Resume` are commands in the log, like orders. A resume makes the last trade price the new reference. The order service sends `RESUME` after 60 s for a price-band halt; a manual halt waits for an admin.
- Time comes from each command (its Kafka record timestamp), never from the clock, so a replay halts at exactly the same command.
- FOK counts liquidity only inside the band, so a FOK never half-fills into a halt.

## Snapshots

`MatchingEngine.snapshot()` returns an `EngineSnapshot`: every resting order per side in queue order, the last sequence and trade id, the breaker's state and the state hash. `MatchingEngine.restore(snapshot, sink)` rebuilds the book and refuses the snapshot if the rebuilt book's hash differs. Queue order is kept exactly, so a restored engine produces the same events as the one that was snapshotted.

## How it is tested

| Test | What it proves |
|---|---|
| `MatchingEngineTest` (31 cases) | Every rule above, with exact expected event streams. |
| `DifferentialTest` | A naive [`ReferenceMatcher`](src/test/java/dev/bullvane/engine/ReferenceMatcher.java) (one flat list, full scan per fill, short enough to check by reading) and the real engine get the same random stream. **Every event must be identical.** 100,000 commands by default; `-Pdeep` runs 1,000,000. The stream is asserted to hit every cancel reason, rejects and cancel rejects. |
| `InvariantPropertyTest` (jqwik, 700 random runs) | After every command the book is never crossed and its totals and index agree. Every share is accounted for: quantity = filled + cancelled + resting. Every trade is at the maker's price, within the taker's limit, between two different accounts, with correct remaining quantities. Net shares across accounts sum to zero. |
| `ReplayTest` | The same log gives the same events and the same state hash. Feeding overlapping chunks of the log again (a consumer rewinding after a crash) emits no duplicate events and ends in the same state. Missing a single command changes the hash. |
| `CircuitBreakerTest` (6 cases) | The band halts before an out-of-band level trades and keeps fills inside it; halted symbols reject orders but accept cancels; resume resets the reference; FOK never fills into a halt; a replay halts at the same command. |
| `SnapshotTest` | 60,000 random commands with a 1% band, so halts happen. Snapshots taken at intervals are restored into fresh engines, which must emit identical events and reach identical hashes from there on. A tampered snapshot is refused. |

Last full run: 51 tests pass, plus the 1,000,000-command differential run (477,414 trades, all identical, 2m12s, almost all of it in the slow reference).

## Performance

`EngineBenchmark`: 3,000,000 commands of the same random mix (about 25% cancels, a third of orders crossing), one thread, no Kafka or serialisation. Measured on a 2017 laptop, Intel Core i5-7200U (2 cores, 4 threads), Windows, JDK 21:

| | Steady rounds |
|---|---|
| Throughput | 2.0 – 3.5 million commands/s (1.0 – 1.8 million trades/s) |
| Latency p50 | ~200 ns (the resolution of `System.nanoTime()` on Windows) |
| Latency p99 | 1.1 – 2.7 µs |
| Latency p99.9 | 4.3 – 5.3 µs |
| Worst case | 9 – 127 ms, plus one 341 ms spike. These come from garbage collection and the OS scheduler on a busy laptop. With ZGC most rounds stay under 18 ms. |

The spread between rounds is laptop noise (thermal throttling, background processes). Treat these as indicative, not publishable. The next steps:

1. **Remove allocation from the hot path.** Pool `Order` nodes, replace the `HashMap<Long, Order>` and `TreeMap<Long, …>` with primitive collections (for example Agrona's `Long2ObjectHashMap`, or an array of levels indexed by tick around the mid price). This attacks the worst-case tail directly.
2. **Port the benchmark to JMH** and run it on a quiet Linux box with a pinned core.

```sh
mvn -q test-compile
java -Xms2g -Xmx2g -cp "engine/target/classes:engine/target/test-classes" dev.bullvane.engine.EngineBenchmark
# On Windows use ; instead of : in the classpath. Add -XX:+UseZGC to compare collectors.
```

## Not here yet (later phases)

- STOP and STOP_LIMIT orders.
