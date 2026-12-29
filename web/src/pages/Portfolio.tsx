import { useMemo } from 'react'
import { Link, useNavigate } from 'react-router'
import { Roll } from '../components/Roll'
import type { Balance, Fill } from '../lib/api'
import { usePoll } from '../lib/hooks'
import { useTickers } from '../lib/market'
import { clock, money, percent, qty, rupees, signedRupees, SYMBOL_NAMES, toNumber, when } from '../lib/format'
import './pages.css'

const SHADES = ['#ebd9b4', '#d8bd8a', '#c8a46b', '#b08a52', '#8f6e40', '#74582f', '#5c4626', '#4a391f', '#3b2e1a', '#2f2516']

export function Portfolio() {
  const navigate = useNavigate()
  const tickers = useTickers()
  const balances = usePoll<Balance[]>('/v1/balances', 3000)
  const fills = usePoll<Fill[]>('/v1/fills', 5000)

  const view = useMemo(() => {
    const list = balances.data ?? []
    const cash = list.find((b) => b.asset === 'INR')
    const holdings = list
      .filter((b) => b.asset !== 'INR' && toNumber(b.total) > 0)
      .map((b) => {
        const t = tickers[b.asset]
        const last = toNumber(t?.last)
        const open = toNumber(t?.open)
        const units = toNumber(b.total)
        return {
          symbol: b.asset,
          units,
          reserved: toNumber(b.reserved),
          last,
          value: Number.isFinite(last) ? last * units : NaN,
          day: Number.isFinite(last) && Number.isFinite(open) ? (last - open) * units : NaN,
          dayPct: Number.isFinite(last) && Number.isFinite(open) && open ? ((last - open) / open) * 100 : NaN,
        }
      })
      .sort((a, b) => (b.value || 0) - (a.value || 0))
    const cashTotal = toNumber(cash?.total) || 0
    const invested = holdings.reduce((a, h) => a + (h.value || 0), 0)
    const day = holdings.reduce((a, h) => a + (h.day || 0), 0)
    return { holdings, cashTotal, cashReserved: toNumber(cash?.reserved) || 0, invested, total: cashTotal + invested, day }
  }, [balances.data, tickers])

  const ready = balances.data !== null
  const dayPct = view.total - view.day ? (view.day / (view.total - view.day)) * 100 : 0
  const segments = [...view.holdings.map((h, i) => ({ key: h.symbol, value: h.value || 0, color: SHADES[i % SHADES.length] })), { key: 'Cash', value: view.cashTotal, color: '#2a2724' }]

  return (
    <div className="page-wrap">
      <header className="page-head">
        <div>
          <h1>Portfolio</h1>
          <p className="muted">Valued at the last traded price of each stock.</p>
        </div>
        <div className="headline-figure">
          <span className="faint">Total value</span>
          <Roll value={ready ? rupees(view.total) : '–'} numeric={view.total} flash={false} className="figure" />
          <span className={`num ${view.day >= 0 ? 'up' : 'down'}`}>
            {signedRupees(view.day)} today ({percent(dayPct)})
          </span>
        </div>
      </header>

      <section className="panel allocation">
        <div className="allocation-bar" role="img" aria-label="Allocation of your portfolio">
          {segments.map((s, i) => (
            <span
              key={s.key}
              style={{ flexGrow: view.total ? s.value / view.total : 0, background: s.color, animationDelay: `${i * 60}ms` }}
              title={`${s.key} ${rupees(s.value)}`}
            />
          ))}
        </div>
        <dl className="allocation-legend">
          <div>
            <dt>
              <span className="swatch" style={{ background: '#2a2724' }} />
              Cash
            </dt>
            <dd className="num">
              {rupees(view.cashTotal)}
              {view.cashReserved > 0 && <span className="faint"> including {rupees(view.cashReserved)} held for open orders</span>}
            </dd>
          </div>
          <div>
            <dt>
              <span className="swatch" style={{ background: 'var(--bronze)' }} />
              Stocks
            </dt>
            <dd className="num">{rupees(view.invested)}</dd>
          </div>
        </dl>
      </section>

      <section className="panel">
        <div className="panel-head">
          <h2>Holdings</h2>
          <span className="faint">{view.holdings.length} stocks</span>
        </div>
        {view.holdings.length ? (
          <table className="table">
            <thead>
              <tr>
                <th>Stock</th>
                <th className="r">Quantity</th>
                <th className="r">Last price</th>
                <th className="r">Today</th>
                <th className="r">Value</th>
                <th className="r">Share of portfolio</th>
              </tr>
            </thead>
            <tbody>
              {view.holdings.map((h, i) => (
                <tr key={h.symbol} className="clickable" onClick={() => navigate(`/trade/${h.symbol}`, { viewTransition: true })}>
                  <td>
                    <span className="swatch" style={{ background: SHADES[i % SHADES.length] }} />
                    <Link to={`/trade/${h.symbol}`} viewTransition className="row-link" onClick={(e) => e.stopPropagation()}>
                      {h.symbol}
                    </Link>
                    <span className="faint row-sub">{SYMBOL_NAMES[h.symbol]}</span>
                  </td>
                  <td className="r num">
                    {qty(h.units)}
                    {h.reserved > 0 && <span className="faint"> ({qty(h.reserved)} in orders)</span>}
                  </td>
                  <td className="r">
                    <Roll value={money(h.last)} numeric={h.last} />
                  </td>
                  <td className={`r num ${h.day >= 0 ? 'up' : 'down'}`}>
                    {signedRupees(h.day)} <span className="faint">{percent(h.dayPct)}</span>
                  </td>
                  <td className="r num">{rupees(h.value)}</td>
                  <td className="r">
                    <span className="weight">
                      <span className="weight-track"><span className="weight-bar" style={{ transform: `scaleX(${view.total ? h.value / view.total : 0})` }} /></span>
                      <span className="num">{percent(view.total ? (h.value / view.total) * 100 : 0, 1).replace('+', '')}</span>
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <p className="empty">
            {ready ? (
              <>
                You hold no stocks yet. <Link to="/trade" viewTransition>Place your first order</Link>.
              </>
            ) : (
              'Loading holdings'
            )}
          </p>
        )}
      </section>

      <section className="panel">
        <div className="panel-head">
          <h2>Recent fills</h2>
        </div>
        {fills.data?.length ? (
          <table className="table">
            <thead>
              <tr>
                <th>When</th>
                <th>Stock</th>
                <th>Side</th>
                <th className="r">Price</th>
                <th className="r">Quantity</th>
                <th className="r">Value</th>
                <th className="r">Fee</th>
              </tr>
            </thead>
            <tbody>
              {fills.data.slice(0, 20).map((f) => (
                <tr key={f.id}>
                  <td className="faint num" title={clock(f.time)}>
                    {when(f.time)}
                  </td>
                  <td>{f.symbol}</td>
                  <td className={f.side === 'BUY' ? 'up' : 'down'}>{f.side === 'BUY' ? 'Bought' : 'Sold'}</td>
                  <td className="r num">{money(f.price)}</td>
                  <td className="r num">{qty(f.qty)}</td>
                  <td className="r num">{rupees(toNumber(f.price) * f.qty)}</td>
                  <td className="r num faint">{money(f.fee)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <p className="empty">No fills yet.</p>
        )}
      </section>
    </div>
  )
}
