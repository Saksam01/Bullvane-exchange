// Live market-data check: subscribes like a browser, rebuilds the books from snapshot + deltas,
// counts sequence gaps, then compares its books with the REST snapshot and the engine's best bid/ask.
// Usage: node scripts/ws-check.mjs [seconds] [symbols...]     (Node 22+ for the built-in WebSocket)

const seconds = Number(process.argv[2] ?? 20);
const symbols = process.argv.slice(3).length ? process.argv.slice(3) : ["INFY", "TCS"];
const MD = "http://localhost:8083";
const ENGINE = "http://localhost:8082/status";

const books = Object.fromEntries(symbols.map((s) => [s, { seq: null, bids: new Map(), asks: new Map() }]));
const counts = {};
let gaps = 0;
let trades = 0;
let candles = 0;

const ws = new WebSocket("ws://localhost:8083/ws");
ws.onopen = () =>
  ws.send(JSON.stringify({
    op: "subscribe",
    channels: [...symbols.flatMap((s) => [`book.${s}`, `trades.${s}`, `candles.${s}.5s`]), "tickers"],
  }));

ws.onmessage = (e) => {
  const m = JSON.parse(e.data);
  counts[m.type] = (counts[m.type] ?? 0) + 1;
  const b = books[m.symbol];
  if (m.type === "book.snapshot") {
    b.bids = new Map(m.bids);
    b.asks = new Map(m.asks);
    b.seq = m.seq;
  } else if (m.type === "book.delta") {
    if (m.seq !== b.seq + 1) {
      gaps++;
      ws.send(JSON.stringify({ op: "resync", channel: `book.${m.symbol}` }));   // what a real client does
    }
    b.seq = m.seq;
    for (const [side, price, qty] of m.changes) {
      const levels = side === "B" ? b.bids : b.asks;
      qty === 0 ? levels.delete(price) : levels.set(price, qty);
    }
  } else if (m.type === "trade") {
    trades++;
  } else if (m.type === "candle") {
    candles++;
  }
};

await new Promise((r) => setTimeout(r, seconds * 1000));
await new Promise((r) => setTimeout(r, 1500));          // let the last updates arrive
ws.close();

const engine = await (await fetch(ENGINE)).json();
let allMatch = true;
for (const s of symbols) {
  const rest = await (await fetch(`${MD}/v1/md/book/${s}`)).json();
  const mine = books[s];
  const sameAsRest =
    JSON.stringify([...mine.bids].sort((a, b) => b[0] - a[0])) === JSON.stringify(rest.bids) &&
    JSON.stringify([...mine.asks].sort((a, b) => a[0] - b[0])) === JSON.stringify(rest.asks);
  const e = engine.symbols.find((x) => x.symbol === s);
  const bestBid = rest.bids[0]?.[0] ?? null;
  const bestAsk = rest.asks[0]?.[0] ?? null;
  const toTicks = (p) => (p === null ? 0 : Math.round(Number(p) * 20));
  const sameAsEngine = e && toTicks(bestBid) === e.bestBid && toTicks(bestAsk) === e.bestAsk;
  allMatch &&= sameAsRest && sameAsEngine;
  console.log(`${s}: book seq ${mine.seq}, ${mine.bids.size} bid / ${mine.asks.size} ask levels, best ${bestBid} / ${bestAsk}` +
    ` | streamed book == REST snapshot: ${sameAsRest} | best bid/ask == engine: ${sameAsEngine}`);
}
console.log(`messages: ${JSON.stringify(counts)}`);
console.log(`trades streamed: ${trades}, candle updates: ${candles}, sequence gaps: ${gaps}`);
console.log(allMatch && gaps === 0 ? "RESULT: OK" : "RESULT: MISMATCH");
