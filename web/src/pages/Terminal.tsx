import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, Navigate, useParams } from 'react-router'
import { CandleChart } from '../components/CandleChart'
import { Ladder } from '../components/Ladder'
import { Roll } from '../components/Roll'
import { Segmented } from '../components/Segmented'
import { Ticket } from '../components/Ticket'
import { useNotify } from '../components/Toasts'
import { api, ApiError, type Balance, type Fill, type Order, type SymbolInfo } from '../lib/api'
import { usePoll } from '../lib/hooks'
import { useBook, useCandles, useTickers, useTrades, type Ticker } from '../lib/market'
import { clock, money, percent, qty, SYMBOL_NAMES, toNumber } from '../lib/format'
import './terminal.css'

const STATUS: Record<Order['status'], string> = {
  PENDING_NEW: 'Sent',
  NEW: 'Open',
  PARTIALLY_FILLED: 'Part filled',
  FILLED: 'Filled',
  CANCELLED: 'Cancelled',
  REJECTED: 'Rejected',
}

function change(t?: Ticker) {
  const last = toNumber(t?.last)
  const open = toNumber(t?.open)
  return Number.isFinite(last) && Number.isFinite(open) && open ? ((last - open) / open) * 100 : NaN
}

function Watchlist({ symbols, tickers, active }: { symbols: string[]; tickers: Record<string, Ticker>; active: string }) {
  const index = symbols.indexOf(active)
  return (
    <nav className="watchlist" aria-label="Stocks">
      <span className="watch-indicator" style={{ transform: `translateY(${index * 100}%)`, opacity: index < 0 ? 0 : 1 }} />
      {symbols.map((s) => {
        const t = tickers[s]
        const c = change(t)
        return (
          <Link key={s} to={`/trade/${s}`} className={`watch-row ${s === active ? 'active' : ''}`} aria-current={s === active ? 'page' : undefined}>
            <span className="watch-symbol">
              {s}
              {t?.status === 'HALTED' && <span className="chip halted">Halted</span>}
            </span>
            <span className="watch-price">
              <Roll value={money(t?.last)} numeric={toNumber(t?.last)} />
            </span>
            <span className="watch-name">{SYMBOL_NAMES[s] ?? s}</span>
            <span className={`watch-change num ${c >= 0 ? 'up' : 'down'}`}>{percent(c)}</span>
          </Link>
        )
      })}
    </nav>
  )
}

function Trades({ symbol }: { symbol: string }) {
  const trades = useTrades(symbol, 40)
  return (
    <section className="panel trades-panel">
      <div className="panel-head">
        <h2>Trades</h2>
      </div>
      <div className="trades-cols" aria-hidden>
        <span>Time</span>
        <span>Price</span>
        <span>Quantity</span>
      </div>
      <ol className="trades-list">
        {trades.map((t) => (
          <li key={t.id} className={t.side === 'BUY' ? 'buy' : 'sell'}>
            <span className="faint num">{clock(t.time)}</span>
            <span className="num price">{money(t.price)}</span>
            <span className="num">{qty(t.qty)}</span>
          </li>
        ))}
        {!trades.length && <li className="empty">No trades yet today.</li>}
      </ol>
    </section>
  )
}

function Orders({ symbol, orders, fills, onCancel }: { symbol: string; orders: Order[] | null; fills: Fill[] | null; onCancel: (o: Order) => void }) {
  const [tab, setTab] = useState<'open' | 'fills'>('open')
  const [all, setAll] = useState(false)
  const open = (orders ?? []).filter((o) => all || o.symbol === symbol)
  const shownFills = (fills ?? []).filter((f) => all || f.symbol === symbol).slice(0, 30)
  return (
    <section className="panel orders-panel">
      <div className="panel-head">
        <Segmented
          label="Orders or fills"
          value={tab}
          onChange={setTab}
          options={[
            { value: 'open', label: `Open orders${orders ? ` ${open.length}` : ''}` },
            { value: 'fills', label: 'Fills' },
          ]}
        />
        <label className="toggle">
          <input type="checkbox" checked={all} onChange={(e) => setAll(e.target.checked)} />
          <span>All stocks</span>
        </label>
      </div>
      <div className="orders-scroll">
        {tab === 'open' ? (
          open.length ? (
            <table className="table">
              <thead>
                <tr>
                  <th>Time</th>
                  <th>Stock</th>
                  <th>Side</th>
                  <th className="r">Price</th>
                  <th className="r">Filled</th>
                  <th>Status</th>
                  <th className="r" />
                </tr>
              </thead>
              <tbody>
                {open.map((o) => (
                  <tr key={o.id} className="order-row">
                    <td className="faint num">{clock(o.createdAt)}</td>
                    <td>{o.symbol}</td>
                    <td className={o.side === 'BUY' ? 'up' : 'down'}>{o.side === 'BUY' ? 'Buy' : 'Sell'}</td>
                    <td className="r num">{o.type === 'MARKET' ? 'Market' : money(o.price)}</td>
                    <td className="r num">
                      {qty(o.filledQty)} <span className="faint">of {qty(o.qty)}</span>
                    </td>
                    <td>
                      <span className="order-status">
                        <span className="fill-meter" style={{ '--f': o.filledQty / o.qty } as React.CSSProperties} />
                        {o.cancelRequested ? 'Cancelling' : STATUS[o.status]}
                      </span>
                    </td>
                    <td className="r">
                      <button type="button" className="link-button" disabled={o.cancelRequested} onClick={() => onCancel(o)}>
                        Cancel
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          ) : (
            <p className="empty">{orders ? 'No open orders. Orders that rest in the book appear here.' : 'Loading orders'}</p>
          )
        ) : shownFills.length ? (
          <table className="table">
            <thead>
              <tr>
                <th>Time</th>
                <th>Stock</th>
                <th>Side</th>
                <th className="r">Price</th>
                <th className="r">Quantity</th>
                <th className="r">Fee</th>
                <th>Role</th>
              </tr>
            </thead>
            <tbody>
              {shownFills.map((f) => (
                <tr key={f.id}>
                  <td className="faint num">{clock(f.time)}</td>
                  <td>{f.symbol}</td>
                  <td className={f.side === 'BUY' ? 'up' : 'down'}>{f.side === 'BUY' ? 'Bought' : 'Sold'}</td>
                  <td className="r num">{money(f.price)}</td>
                  <td className="r num">{qty(f.qty)}</td>
                  <td className="r num faint">{money(f.fee)}</td>
                  <td className="faint">{f.liquidity === 'MAKER' ? 'Maker' : 'Taker'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <p className="empty">No fills yet. When your orders trade, every fill is listed here.</p>
        )}
      </div>
    </section>
  )
}

export function Terminal() {
  const { symbol = 'INFY' } = useParams()
  const notify = useNotify()
  const tickers = useTickers()
  const book = useBook(symbol, 10)
  const [interval, setInterval_] = useState<'5s' | '1m' | '5m'>('1m')
  const candles = useCandles(symbol, interval)
  const symbols = usePoll<SymbolInfo[]>('/v1/symbols', 5000)
  const balances = usePoll<Balance[]>('/v1/balances', 3000)
  const orders = usePoll<Order[]>('/v1/orders?open=true', 2000)
  const fills = usePoll<Fill[]>('/v1/fills', 2500)
  const [picked, setPicked] = useState<{ price: string; at: number } | null>(null)
  const seenFill = useRef<number | null>(null)

  useEffect(() => {
    const list = fills.data
    if (!list) return
    const top = list[0]?.id ?? 0
    if (seenFill.current === null) {
      seenFill.current = top
      return
    }
    const fresh = list.filter((f) => f.id > seenFill.current!)
    seenFill.current = Math.max(seenFill.current, top)
    for (const f of fresh.slice(0, 3).reverse()) {
      notify({
        tone: 'fill',
        title: `${f.side === 'BUY' ? 'Bought' : 'Sold'} ${qty(f.qty)} ${f.symbol}`,
        body: `at ₹${money(f.price)}, ${f.liquidity === 'MAKER' ? 'your order was resting' : 'your order took liquidity'}`,
      })
    }
  }, [fills.data, notify])

  const list = useMemo(() => (symbols.data ?? []).map((s) => s.symbol).sort(), [symbols.data])
  const info = symbols.data?.find((s) => s.symbol === symbol)
  const t = tickers[symbol]
  const c = change(t)
  const last = toNumber(t?.last ?? info?.lastPrice ?? info?.refPrice)

  if (symbols.data && !info) return <Navigate to="/trade/INFY" replace />

  const cancel = async (o: Order) => {
    try {
      await api(`/v1/orders/${o.id}`, { method: 'DELETE' })
      notify({ tone: 'info', title: 'Cancel requested', body: `${o.side === 'BUY' ? 'Buy' : 'Sell'} ${qty(o.qty - o.filledQty)} ${o.symbol}. It may fill before the cancel arrives.` })
      orders.reload()
    } catch (e) {
      notify({ tone: 'error', title: 'Could not cancel', body: e instanceof ApiError ? e.message : 'Try again in a moment.' })
    }
  }

  return (
    <div className="terminal">
      <aside className="terminal-rail">
        <Watchlist symbols={list} tickers={tickers} active={symbol} />
        <Trades symbol={symbol} />
      </aside>

      <div className="terminal-main">
        <header className="quote">
          <div className="quote-id">
            <h1>{info?.name ?? SYMBOL_NAMES[symbol] ?? symbol}</h1>
            <p className="faint">
              {symbol}
              {info?.status === 'HALTED' && <span className="chip halted">Halted</span>}
            </p>
          </div>
          <div className="quote-last">
            <Roll value={money(last)} numeric={last} />
            <span className={`num ${c >= 0 ? 'up' : 'down'}`}>{percent(c)}</span>
          </div>
          <dl className="quote-stats">
            <div>
              <dt>Open</dt>
              <dd className="num">{money(t?.open)}</dd>
            </div>
            <div>
              <dt>High</dt>
              <dd className="num">{money(t?.high)}</dd>
            </div>
            <div>
              <dt>Low</dt>
              <dd className="num">{money(t?.low)}</dd>
            </div>
            <div>
              <dt>Volume</dt>
              <dd className="num">{qty(t?.volume)}</dd>
            </div>
          </dl>
        </header>

        <section className="panel chart-panel">
          <div className="panel-head">
            <h2>Price</h2>
            <Segmented
              label="Candle interval"
              value={interval}
              onChange={setInterval_}
              options={[
                { value: '5s', label: '5s' },
                { value: '1m', label: '1m' },
                { value: '5m', label: '5m' },
              ]}
            />
          </div>
          <CandleChart candles={candles} height={380} />
        </section>

        <Orders symbol={symbol} orders={orders.data} fills={fills.data} onCancel={cancel} />
      </div>

      <aside className="terminal-side">
        <section className="panel book-panel">
          <div className="panel-head">
            <h2>Order book</h2>
            <span className="faint book-seq num" title="Book sequence number">
              #{book.seq}
            </span>
          </div>
          <Ladder bids={book.bids} asks={book.asks} rows={9} onPick={(p) => setPicked({ price: p, at: Date.now() })} />
        </section>
        <section className="panel">
          <Ticket
            symbol={symbol}
            info={info}
            balances={balances.data}
            pickedPrice={picked}
            reference={last}
            onPlaced={() => {
              orders.reload()
              balances.reload()
            }}
          />
        </section>
      </aside>
    </div>
  )
}
