import { useEffect, useRef, useState } from 'react'
import { Link } from 'react-router'
import { PlinthBook } from '../components/Ladder'
import { BronzeVideo } from '../components/BronzeVideo'
import { Roll } from '../components/Roll'
import { Wordmark } from '../components/Wordmark'
import { api, type EngineStatus } from '../lib/api'
import { useSession } from '../lib/hooks'
import { useBook, useTickers, type Ticker } from '../lib/market'
import { money, percent, qty, SYMBOL_NAMES, toNumber } from '../lib/format'
import './landing.css'

const FEATURED = ['INFY', 'TCS', 'RELIANCE', 'HDFCBANK', 'SBIN']

function Stage({ symbol }: { symbol: string }) {
  const stage = useRef<HTMLDivElement>(null)
  const book = useBook(symbol, 5)
  const move = (e: React.PointerEvent) => {
    const el = stage.current
    if (!el || e.pointerType === 'touch') return
    const r = el.getBoundingClientRect()
    el.style.setProperty('--mx', `${((e.clientX - r.left) / r.width) * 100}%`)
    el.style.setProperty('--my', `${((e.clientY - r.top) / r.height) * 100}%`)
    el.classList.add('following')
  }
  const leave = () => {
    const el = stage.current
    if (!el) return
    el.classList.remove('following')
    el.style.removeProperty('--mx')
    el.style.removeProperty('--my')
  }
  const bestBid = toNumber(book.bids[0]?.[0])
  const bestAsk = toNumber(book.asks[0]?.[0])
  return (
    <div className="stage" ref={stage} onPointerMove={move} onPointerLeave={leave}>
      <div className="statues">
        <img
          className="statues-base"
          src="/media/statues-1400.webp"
          srcSet="/media/statues-800.webp 800w, /media/statues-1400.webp 1400w, /media/statues-2400.webp 2400w"
          sizes="(max-width: 900px) 100vw, 62vw"
          alt="Bronze statues of a bull and a bear on black plinths"
          width={2400}
          height={1630}
        />
        <img
          className="statues-lit"
          src="/media/statues-1400.webp"
          srcSet="/media/statues-800.webp 800w, /media/statues-1400.webp 1400w, /media/statues-2400.webp 2400w"
          sizes="(max-width: 900px) 100vw, 62vw"
          alt=""
          aria-hidden
          width={2400}
          height={1630}
        />
      </div>
      <div className="plinths">
        <div className="plinth bull">
          <p className="plinth-label">
            Bids for {symbol}
            <span className="num up">{Number.isFinite(bestBid) ? money(bestBid) : ''}</span>
          </p>
          <PlinthBook side="bid" levels={book.bids} />
        </div>
        <div className="plinth bear">
          <p className="plinth-label">
            Asks for {symbol}
            <span className="num down">{Number.isFinite(bestAsk) ? money(bestAsk) : ''}</span>
          </p>
          <PlinthBook side="ask" levels={book.asks} />
        </div>
      </div>
    </div>
  )
}

function change(t?: Ticker) {
  const last = toNumber(t?.last)
  const open = toNumber(t?.open)
  return Number.isFinite(last) && Number.isFinite(open) && open ? ((last - open) / open) * 100 : NaN
}

function Tape({ tickers }: { tickers: Record<string, Ticker> }) {
  const list = Object.values(tickers).sort((a, b) => a.symbol.localeCompare(b.symbol))
  if (!list.length) return <div className="tape" aria-hidden />
  const row = (copy: number) =>
    list.map((t) => {
      const c = change(t)
      return (
        <li key={`${copy}-${t.symbol}`} aria-hidden={copy > 0}>
          <span className="tape-symbol">{t.symbol}</span>
          <span className="num">{money(t.last)}</span>
          <span className={`num ${c >= 0 ? 'up' : 'down'}`}>{t.status === 'HALTED' ? 'Halted' : percent(c)}</span>
        </li>
      )
    })
  return (
    <div className="tape" aria-label="Prices of all ten stocks">
      <ul className="tape-track">
        {row(0)}
        {row(1)}
      </ul>
    </div>
  )
}

const STEPS = [
  ['You place an order', 'A limit or market order, with an idempotency key so a retry can never place it twice.'],
  ['Funds are reserved', 'Cash or shares move from available to reserved in the same transaction that accepts the order.'],
  ['It joins the log', 'The order gets the next sequence number for its stock and is written to a durable, ordered log.'],
  ['One engine matches it', 'Each stock has a single-threaded engine. Best price first, then first come, first served.'],
  ['The ledger settles it', 'Every fill is a balanced double-entry journal. Money and shares are moved, never created.'],
  ['Everyone sees it', 'The book, trades and candles stream to every screen, numbered so a gap is noticed and repaired.'],
]

function Recovery() {
  const [status, setStatus] = useState<EngineStatus | null>(null)
  useEffect(() => {
    let alive = true
    const load = () =>
      api<EngineStatus>('/engine/status', { auth: false })
        .then((s) => alive && setStatus(s))
        .catch(() => alive && setStatus(null))
    load()
    const id = setInterval(load, 3000)
    return () => {
      alive = false
      clearInterval(id)
    }
  }, [])
  const live = status?.partitions.filter((p) => p.state === 'LIVE').length ?? 0
  const commands = status?.symbols.reduce((a, s) => a + s.lastSeq, 0) ?? 0
  const resting = status?.symbols.reduce((a, s) => a + s.restingOrders, 0) ?? 0
  const fromSnapshot = status?.partitions.filter((p) => p.restoredFromOffset >= 0).length ?? 0
  const slowest = status ? Math.max(...status.partitions.map((p) => p.rebuildMillis)) : 0
  return (
    <section className="recovery">
      <div className="recovery-copy">
        <h2>Kill the engine mid-trade. Lose nothing.</h2>
        <p>
          Every order is in the log before it reaches an engine, and every engine writes snapshots of its book. Stop one
          without warning and its replacement loads the latest snapshot, replays the orders after it, and carries on
          from the same state, down to the order of every queue.
        </p>
        <p className="faint">
          An automated test does this six times while traders keep trading, then checks that every balance, order and
          book is exactly what a clean replay produces.
        </p>
      </div>
      <dl className="readout" aria-live="off">
        <div>
          <dt>Engines running</dt>
          <dd className="num">{status ? `${live} of ${status.partitions.length}` : 'Offline'}</dd>
        </div>
        <div>
          <dt>Orders sequenced</dt>
          <dd>
            <Roll value={qty(commands)} numeric={commands} flash={false} />
          </dd>
        </div>
        <div>
          <dt>Resting in the books</dt>
          <dd>
            <Roll value={qty(resting)} numeric={resting} flash={false} />
          </dd>
        </div>
        <div>
          <dt>Last start</dt>
          <dd className="num">{status ? `${fromSnapshot ? `${fromSnapshot} books from snapshots, ` : ''}${(slowest / 1000).toFixed(1)} s` : '–'}</dd>
        </div>
      </dl>
    </section>
  )
}

const NUMBERS = [
  ['3 µs', 'to match an order inside the engine, at the median.'],
  ['1,000,000', 'random orders checked event by event against a deliberately simple reference matcher.'],
  ['111', 'automated tests, from single matching rules to six engine kills under load.'],
  ['7', 'ledger invariants rechecked every 15 seconds: no money or shares appear or vanish.'],
]

export function Landing() {
  const session = useSession()
  const tickers = useTickers()
  const [symbol, setSymbol] = useState('INFY')
  const enter = session ? '/trade' : '/signin'
  const t = tickers[symbol]
  const c = change(t)

  return (
    <div className="landing">
      <header className="land-nav">
        <Link to="/" className="land-brand" aria-label="Bullvane home">
          <Wordmark />
        </Link>
        <nav className="land-links">
          <a href="#how">How it works</a>
          <a href="#recovery">Recovery</a>
          {session ? (
            <Link to="/trade" viewTransition className="button small">
              Open the terminal
            </Link>
          ) : (
            <>
              <Link to="/signin" viewTransition>
                Sign in
              </Link>
              <Link to="/signin" state={{ demo: true }} viewTransition className="button small">
                Try the demo
              </Link>
            </>
          )}
        </nav>
      </header>

      <section className="hero">
        <div className="hero-copy">
          <h1>
            <span>Bulls bid.</span>
            <span>Bears ask.</span>
            <span>One engine decides.</span>
          </h1>
          <p className="hero-lede">
            Bullvane is a stock exchange you can see inside. Real price-time matching, a double-entry ledger and crash
            recovery, trading ten Indian stocks with virtual money.
          </p>
          <div className="hero-actions">
            <Link to={enter} state={session ? undefined : { demo: true }} viewTransition className="button">
              {session ? 'Open the terminal' : 'Trade with the demo account'}
            </Link>
            <a href="#how" className="button quiet">
              How an order moves
            </a>
          </div>
          <div className="hero-quote">
            <div className="quote-symbols" role="group" aria-label="Stock shown on the plinths">
              {FEATURED.map((s) => (
                <button key={s} type="button" aria-pressed={s === symbol} onClick={() => setSymbol(s)}>
                  {s}
                </button>
              ))}
            </div>
            <p className="quote-line">
              <span className="quote-name">{SYMBOL_NAMES[symbol]}</span>
              <span className="quote-price">
                <Roll value={money(t?.last)} numeric={toNumber(t?.last)} />
              </span>
              <span className={`num ${c >= 0 ? 'up' : 'down'}`}>{t?.status === 'HALTED' ? 'Halted' : percent(c)}</span>
            </p>
          </div>
        </div>
        <Stage symbol={symbol} />
      </section>

      <Tape tickers={tickers} />

      <section className="how" id="how">
        <BronzeVideo name="tape" className="section-video" rate={0.6} />
        <div className="how-inner">
          <h2>What happens when you press Buy</h2>
          <ol className="steps">
            {STEPS.map(([title, body], i) => (
              <li key={title} style={{ '--i': i } as React.CSSProperties}>
                <span className="step-n num">{i + 1}</span>
                <h3>{title}</h3>
                <p>{body}</p>
              </li>
            ))}
          </ol>
        </div>
      </section>

      <div id="recovery">
        <Recovery />
      </div>

      <section className="numbers">
        <BronzeVideo name="rise" className="section-video" rate={0.7} />
        <div className="numbers-inner">
          <h2>Measured on a laptop, tested to the paisa</h2>
          <dl>
            {NUMBERS.map(([n, d]) => (
              <div key={n}>
                <dt className="num">{n}</dt>
                <dd>{d}</dd>
              </div>
            ))}
          </dl>
        </div>
      </section>

      <section className="closing">
        <BronzeVideo name="desk" className="section-video" />
        <div className="closing-inner">
          <h2>Start with ₹10,00,000 of virtual money.</h2>
          <p>Every account opens with cash and a few holdings. Trading bots make the market, so there is always a price.</p>
          <Link to={enter} state={session ? undefined : { demo: true }} viewTransition className="button">
            {session ? 'Open the terminal' : 'Trade with the demo account'}
          </Link>
        </div>
      </section>

      <footer className="land-foot">
        <Wordmark />
        <p className="faint">A simulated exchange. Virtual money only; no real securities are bought or sold.</p>
        <a href="https://github.com/Saksam01/Bullvane-exchange" className="faint">
          Source on GitHub
        </a>
      </footer>
    </div>
  )
}
