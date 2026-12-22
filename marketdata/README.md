# marketdata

Order books, trades, candles and tickers, streamed to browsers over WebSockets. Spring Boot 4.2, Java 21.

```
bullvane.events (read_committed, from the beginning) ──► hub thread ──► per-client queue ──► client's sender thread ──► socket
                                                         owns all state     bounded, conflating   one virtual thread each
```

## Where the data comes from

With every command, the engine publishes exactly which of the top 20 price levels changed (`EventsMessage.book`). Market data applies those changes in order, so its book is always the engine's visible book. A property test checks this after each of 50,000 random commands. Market data never re-runs matching and stores nothing. On start it rebuilds books, recent trades, candles and tickers by replaying `bullvane.events` from the beginning. It reports `OUT_OF_SERVICE` until it has caught up.

Reading `read_committed` means a batch the engine aborted (because it crashed mid-transaction) is never shown to anyone.

## Protocol

`ws://localhost:8083/ws`

| Client sends | |
|---|---|
| `{"op":"subscribe","channels":["book.INFY","trades.INFY","candles.INFY.1m","tickers"]}` | Each channel answers with `subscribed`, then a snapshot. |
| `{"op":"unsubscribe","channels":[...]}` | |
| `{"op":"resync","channel":"book.INFY"}` | After the client notices a gap: a fresh snapshot. |
| `{"op":"ping"}` | `{"type":"pong"}` |

| Server sends | |
|---|---|
| `book.snapshot` | `{symbol, seq, bids:[[price, qty]...], asks:[...]}`, best first, up to 20 levels a side. |
| `book.delta` | `{symbol, seq, changes:[["B"\|"S", price, qty]...]}`. `qty` 0 removes the level. `seq` is always the previous one + 1. |
| `trade`, `trades.snapshot` | `{symbol, id, price, qty, side, time}`. `side` is the aggressor's. |
| `candle`, `candles.snapshot` | `[time, open, high, low, close, volume]`. Intervals `5s`, `1m`, `5m`. |
| `ticker`, `tickers.snapshot` | `{symbol, last, open, high, low, volume, trades, status, haltReason}`. `status` is `TRADING` or `HALTED`; a ticker is sent the moment a symbol halts or resumes, not only on trades. |

Prices are decimal strings (`"1561.30"`), so clients never see floating-point noise. Times are epoch milliseconds, taken from the Kafka record timestamp. The engine itself has no clock.

**Client rule:** apply a snapshot, then apply each delta only if `seq == last + 1`. Otherwise send `resync` and wait for the next snapshot. [`scripts/ws-check.mjs`](../scripts/ws-check.mjs) is a working example.

REST has the same data for page loads: `GET /v1/md/tickers`, `/v1/md/book/{symbol}`, `/v1/md/trades/{symbol}`, `/v1/md/candles/{symbol}?interval=1m`.

## Ordering guarantee

One thread owns all state. Subscriptions, snapshots and REST reads are queued to that same thread. So a snapshot taken at book sequence *n* is followed, for that client, by delta *n + 1*: never a duplicate, never a hole.

## Slow clients

Each message is serialised once and offered to every subscriber's queue. The hub never waits on a socket.

1. **Falling behind:** a client more than `max-backlog` messages behind (default 1,000) is switched to **conflation**. Its backlog is dropped and it gets no stream messages for now.
2. **Catching up:** once its socket has drained (nothing queued and nothing mid-send), it receives fresh snapshots of everything it follows. It gets the newest state, not every intermediate step, and never sees a gap.
3. **Stuck:** a client still stuck after `stuck-timeout-ms` (default 10 s) is disconnected with close code **1013** (try again later).

Metrics on `/actuator/prometheus`: `md_clients`, `md_events_total`, `md_conflations_total`, `md_disconnects_slow_total`.

## Tests

- **`MarketDataHubTest`:** fake sockets that can be frozen.
  - A fast client and a late joiner rebuild the exact book with no gaps.
  - A frozen client is conflated, then resnapshotted. It is sent less, never sees a gap, and ends with the right book.
  - A client stuck mid-send is disconnected with 1013, not mistaken for caught up.
- **`MarketDataIntegrationTest`:** the real service against Redpanda in Docker. It rebuilds from events already in the log, then streams a delta, a trade and a ticker to a real WebSocket client.
- **`DepthTrackerTest`** (engine service): applying the published level changes reproduces the engine's depth after every one of 50,000 random commands.

Live check on the full stack: 444 orders in 20 s produced 444 book deltas and 56 trades with 0 gaps. The streamed books equalled the REST snapshot and the engine's best bid and ask. After a restart, market data rebuilt from the log in 0.8 s with identical books and sequence numbers.

## Why no Redis

Kafka is already the fan-out bus. Each market data instance reads the log directly, so more instances just means more readers. Redis would add a second copy of the state that could disagree with the log, and a component whose failure the system would then have to survive. It may still earn a place later, for API rate limiting.

## Run

```sh
java -jar marketdata/target/marketdata-0.1.0-SNAPSHOT.jar          # port 8083, BULLVANE_KAFKA=localhost:19092
node scripts/ws-check.mjs 20 INFY TCS                              # watch it, check for gaps
```
