# bots

Trading bots that give the exchange a living market. Spring Boot 4.2, Java 21, one virtual thread per bot.

Bots get no back door. Each one has its own account, logs in, and trades through the same public HTTP API as a person: same risk checks, same reservations, same fees. Whatever the exchange does for people, it has to do correctly for 11 busy bots at once.

## Strategies

| Bot | What it does |
|---|---|
| **Market maker** (`mm-01..03`) | Keeps a ladder of 3 bids and 3 asks around fair value, one symbol per step in rotation. It cancels its old quotes and posts new ones. It **leans against its inventory**: holding more shares than it started with shifts both quotes down (sell more readily, buy less), and the reverse when short. |
| **Noise trader** (`noise-01..06`) | Random flow. Small market orders, limit orders a few ticks either side of the mid (some resting, some crossing), and cancels. It never keeps more than 12 resting orders per symbol: placing one more cancels its oldest. |
| **Momentum trader** (`momentum-01..02`) | Samples prices each step. When a price is clearly above (below) its recent average, it buys (sells) with an immediate-or-cancel order through the spread. Its position stays within ±3,000 shares. |

Prices come from two places:
- **Fair value:** a random walk per symbol with occasional jumps, standing in for news.
- **The real market:** top of book and last trade, polled from market data's REST API. Fair value is gently pulled toward where the market actually trades, so the two never drift apart.

When a symbol halts, every bot leaves it alone: market makers stop quoting it, noise traders pick other symbols, and momentum traders drop its price history so the jump doesn't count as a trend. They resume when the ticker says `TRADING` again.

## Load levels

| Level | Speed | Use |
|---|---|---|
| `OFF` | 0 | Quiet market for manual testing |
| `CALM` | 1× | Default: a believable market |
| `BUSY` | 4× | Demo |
| `STRESS` | 16× | Find the bottleneck |

```sh
curl -X PUT localhost:8084/v1/bots/level -H 'Content-Type: application/json' -d '{"level":"BUSY"}'
curl localhost:8084/v1/bots          # per bot: orders, accepted, rejects by reason, cancels, latency, trading result
curl -X POST localhost:8084/v1/bots/shock -H 'Content-Type: application/json' -d '{"symbol":"INFY","percent":8}'
```

`shock` moves a symbol's fair value at once (at most ±50%), standing in for sudden news. The bots chase it, and the circuit breaker halts the symbol.

## Details that matter

- **Retries never double an order.** Each new order gets one `Idempotency-Key`, and a timed-out request is retried with that same key. The order service then returns the first result instead of placing a second order. `OmsClientTest` proves it against a stub server that loses two responses in a row.
- **Expired tokens:** a 401 triggers one fresh login and one retry.
- **Trading result, not price drift:** each bot's result is the change in its holdings since it started, valued at current prices, plus the change in cash. Shares it held all along don't count, so a market rally doesn't make every bot look brilliant.
- **Accounts:** the order service creates the bot accounts on start (`bullvane.bots.accounts`). Each gets ₹1 crore of virtual cash and 20,000 shares of every symbol. The password is shared through `BULLVANE_BOT_PASSWORD`; the dev and kafka profiles have a local-only default.

## Metrics

`/actuator/prometheus`: `bot_orders_total{kind,result}`, `bot_cancels_total{kind}`, `bot_order_place_seconds{kind}` (as the bot sees it, including retries), and `bot_level`.

## Run

```sh
java -jar bots/target/bots-0.1.0-SNAPSHOT.jar     # port 8084, needs the order service (8081) and market data (8083)
```
