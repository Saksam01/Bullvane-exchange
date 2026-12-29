# web

The Bullvane front end: React 19, TypeScript and Vite, with no UI kit. Prices, books and candles arrive over the market data WebSocket; orders, balances and the ledger come from the order service.

| Page | What it shows |
|---|---|
| `/` | The bull and bear statues with the live bids and asks for one stock under them, how an order moves through the system, and live recovery figures from the engines |
| `/trade/:symbol` | Watchlist, trades, candle chart (5 s, 1 m, 5 m), order book, order ticket, open orders and fills |
| `/portfolio` | Total value, allocation, holdings and recent fills |
| `/ledger` | Available and reserved balances, and every journal entry with its postings |
| `/system` | Engine state per stock, ledger invariants, bot load, price shocks and the feed connection |

## Run

Start the backend first (see the [main README](../README.md)), then:

```sh
npm install
npm run dev       # http://localhost:5173
npm run build     # type-check and build into dist/
```

The dev server proxies the backend:

| Path | Service |
|---|---|
| `/v1/md`, `/ws` | marketdata :8083 |
| `/v1/bots` | bots :8084 |
| `/engine` | engine-service :8082 |
| `/v1` | oms :8081 |

## How it stays correct

- Every book update carries a sequence number. A gap triggers a fresh snapshot instead of showing a wrong book.
- Orders are sent with an idempotency key, so a retried click cannot place an order twice.
- Updates are batched to one render per animation frame, so a busy feed does not flood React.
- The access token refreshes once on a 401; the session is kept in local storage.

## Design

Josefin Sans for display type, Manrope for everything else, with tabular figures for prices. The palette is taken from the statue photograph: plinth black `#060608`, bronze `#c8a46b`, champagne `#ebd9b4`, with verdigris for bids and gains and garnet for asks and losses. Stock footage is toned to the same bronze with ffmpeg. Motion follows the reader's actions: rolling digits on price changes, a glint on book levels that change, a sliding indicator between pages and a seal when an order fills. All of it stops under `prefers-reduced-motion`.
