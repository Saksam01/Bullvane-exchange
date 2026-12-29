import { useEffect, useState, useSyncExternalStore } from 'react'
import { BronzeVideo } from '../components/BronzeVideo'
import { Roll } from '../components/Roll'
import { Segmented } from '../components/Segmented'
import { useNotify } from '../components/Toasts'
import { api, ApiError, type BotStatus, type EngineStatus, type InvariantReport } from '../lib/api'
import { usePoll, useSession } from '../lib/hooks'
import { feed, useFeedState } from '../lib/market'
import { money, qty, ticksToRupees } from '../lib/format'
import './pages.css'

function useFeedCounters() {
  const [, tick] = useState(0)
  useEffect(() => {
    const id = setInterval(() => tick((t) => t + 1), 1000)
    return () => clearInterval(id)
  }, [])
  return { messages: feed.messages, resyncs: feed.resyncs }
}

function Invariants() {
  const { data, reload } = usePoll<InvariantReport>('/v1/system/invariants', 15000)
  const [round, setRound] = useState(0)
  const [checking, setChecking] = useState(false)
  const again = async () => {
    setChecking(true)
    await reload()
    setRound((r) => r + 1)
    setTimeout(() => setChecking(false), 900)
  }
  return (
    <section className="panel">
      <div className="panel-head">
        <h2>Ledger invariants</h2>
        <button type="button" className="button quiet small" onClick={again} disabled={checking}>
          {checking ? 'Checking' : 'Check again'}
        </button>
      </div>
      <ul className="checks" key={round}>
        {(data?.checks ?? []).map((c, i) => (
          <li key={c.name} style={{ animationDelay: `${i * 90}ms` }} className={c.ok ? 'ok' : 'bad'}>
            <svg width="18" height="18" viewBox="0 0 18 18" aria-hidden className="check-mark">
              <circle cx="9" cy="9" r="8" />
              {c.ok ? <path d="M5.5 9.3l2.3 2.3 4.7-5" /> : <path d="M6 6l6 6M12 6l-6 6" />}
            </svg>
            <span>{c.name}</span>
            <span className="faint">{c.detail}</span>
          </li>
        ))}
        {!data && <li className="empty">Checking the ledger</li>}
      </ul>
    </section>
  )
}

function Bots() {
  const notify = useNotify()
  const { data, reload, error } = usePoll<BotStatus>('/v1/bots', 3000)
  const [shockSymbol, setShockSymbol] = useState('TCS')
  const setLevel = async (level: BotStatus['level']) => {
    try {
      await api('/v1/bots/level', { method: 'PUT', body: { level }, auth: false })
      reload()
    } catch {
      notify({ tone: 'error', title: 'The bots did not respond', body: 'Start the bots service on port 8084.' })
    }
  }
  const shock = async (percent: number) => {
    try {
      await api('/v1/bots/shock', { method: 'POST', body: { symbol: shockSymbol, percent }, auth: false })
      notify({
        tone: 'info',
        title: `${shockSymbol} fair value moved ${percent > 0 ? 'up' : 'down'} ${Math.abs(percent)}%`,
        body: 'The bots chase the new price. A move past 5% halts the stock for 60 seconds.',
      })
    } catch {
      notify({ tone: 'error', title: 'The bots did not respond', body: 'Start the bots service on port 8084.' })
    }
  }
  return (
    <section className="panel">
      <div className="panel-head">
        <h2>Trading bots</h2>
        <span className="faint">{data ? `${data.bots} bots` : error ? 'Not running' : ''}</span>
      </div>
      <div className="bots">
        <div className="bots-row">
          <span className="muted">Activity</span>
          <Segmented
            label="Bot activity"
            value={data?.level ?? 'OFF'}
            onChange={setLevel}
            options={[
              { value: 'OFF', label: 'Off' },
              { value: 'CALM', label: 'Calm' },
              { value: 'BUSY', label: 'Busy' },
              { value: 'STRESS', label: 'Stress' },
            ]}
          />
        </div>
        <dl className="bots-stats">
          <div>
            <dt>Orders sent</dt>
            <dd>
              <Roll value={qty(data?.orders)} numeric={data?.orders} flash={false} />
            </dd>
          </div>
          <div>
            <dt>Accepted</dt>
            <dd>
              <Roll value={qty(data?.accepted)} numeric={data?.accepted} flash={false} />
            </dd>
          </div>
          <div>
            <dt>Cancels</dt>
            <dd>
              <Roll value={qty(data?.cancels)} numeric={data?.cancels} flash={false} />
            </dd>
          </div>
        </dl>
        <div className="bots-row shock">
          <label className="muted" htmlFor="shock-symbol">
            Price shock
          </label>
          <select id="shock-symbol" className="input" value={shockSymbol} onChange={(e) => setShockSymbol(e.target.value)}>
            {['BHARTIARTL', 'HDFCBANK', 'INFY', 'ITC', 'ONGC', 'RELIANCE', 'SBIN', 'TATAPOWER', 'TCS', 'WIPRO'].map((s) => (
              <option key={s}>{s}</option>
            ))}
          </select>
          <button type="button" className="button quiet small" onClick={() => shock(8)}>
            Up 8%
          </button>
          <button type="button" className="button quiet small" onClick={() => shock(-8)}>
            Down 8%
          </button>
        </div>
      </div>
    </section>
  )
}

export function System() {
  const session = useSession()
  const notify = useNotify()
  const engines = usePoll<EngineStatus>('/v1/system/engines', 2000)
  const state = useFeedState()
  const counters = useFeedCounters()
  const admin = session?.user.role === 'ADMIN'
  const online = useSyncExternalStore(
    (cb) => {
      addEventListener('online', cb)
      addEventListener('offline', cb)
      return () => {
        removeEventListener('online', cb)
        removeEventListener('offline', cb)
      }
    },
    () => navigator.onLine,
  )
  const e = engines.data
  const live = e?.partitions.filter((p) => p.state === 'LIVE').length ?? 0
  const sequenced = e?.symbols.reduce((a, s) => a + s.lastSeq, 0) ?? 0
  const resting = e?.symbols.reduce((a, s) => a + s.restingOrders, 0) ?? 0

  const halt = async (symbol: string, action: 'halt' | 'resume') => {
    try {
      await api(`/v1/admin/symbols/${symbol}/${action}`, { method: 'POST' })
      notify({ tone: 'info', title: `${action === 'halt' ? 'Halt' : 'Resume'} sent for ${symbol}`, body: 'It takes effect in sequence, like any order.' })
      engines.reload()
    } catch (err) {
      notify({ tone: 'error', title: `Could not ${action} ${symbol}`, body: err instanceof ApiError ? err.message : '' })
    }
  }

  return (
    <div className="page-wrap system">
      <header className="system-band">
        <BronzeVideo name="globe" className="band-video" rate={0.5} />
        <div>
          <h1>System</h1>
          <p className="muted">The exchange from the inside: engines, the ledger, the market data feed and the bots that make the market.</p>
        </div>
        <dl className="band-stats">
          <div>
            <dt>Engines live</dt>
            <dd className="num">{e ? `${live} of ${e.partitions.length}` : engines.error ? 'Unreachable' : '–'}</dd>
          </div>
          <div>
            <dt>Orders sequenced</dt>
            <dd>
              <Roll value={qty(sequenced)} numeric={sequenced} flash={false} />
            </dd>
          </div>
          <div>
            <dt>Resting orders</dt>
            <dd>
              <Roll value={qty(resting)} numeric={resting} flash={false} />
            </dd>
          </div>
        </dl>
      </header>

      <section className="panel">
        <div className="panel-head">
          <h2>Matching engines</h2>
          <span className="faint">One single-threaded engine per stock, each on its own log partition</span>
        </div>
        <div className="table-scroll">
          <table className="table">
            <thead>
              <tr>
                <th>Stock</th>
                <th>State</th>
                <th className="r">Sequence</th>
                <th className="r">Resting</th>
                <th className="r">Best bid</th>
                <th className="r">Best ask</th>
                <th className="r">Reference</th>
                <th className="r">Last start</th>
                <th>Book fingerprint</th>
                {admin && <th className="r" />}
              </tr>
            </thead>
            <tbody>
              {(e?.symbols ?? []).map((s) => {
                const p = e!.partitions.find((x) => x.partition === s.partition)
                return (
                  <tr key={s.symbol}>
                    <td>
                      {s.symbol} <span className="faint">p{s.partition}</span>
                    </td>
                    <td>
                      {s.halted ? (
                        <span className="chip halted">Halted</span>
                      ) : p?.state === 'LIVE' ? (
                        <span className="chip live">
                          <span className="dot pulse" />
                          Live
                        </span>
                      ) : (
                        <span className="chip">{p?.state.toLowerCase() ?? '–'}</span>
                      )}
                    </td>
                    <td className="r">
                      <Roll value={qty(s.lastSeq)} numeric={s.lastSeq} flash={false} />
                    </td>
                    <td className="r num">{qty(s.restingOrders)}</td>
                    <td className="r num up">{money(ticksToRupees(s.bestBid))}</td>
                    <td className="r num down">{money(ticksToRupees(s.bestAsk))}</td>
                    <td className="r num">{money(ticksToRupees(s.referencePrice))}</td>
                    <td className="r num faint">
                      {p ? `${p.restoredFromOffset >= 0 ? 'snapshot + ' : ''}${qty(p.replayedOnStart)} in ${(p.rebuildMillis / 1000).toFixed(1)} s` : '–'}
                    </td>
                    <td className="faint hash num">{s.stateHash}</td>
                    {admin && (
                      <td className="r">
                        <button type="button" className="link-button" onClick={() => halt(s.symbol, s.halted ? 'resume' : 'halt')}>
                          {s.halted ? 'Resume' : 'Halt'}
                        </button>
                      </td>
                    )}
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
        {!e && <p className="empty">{engines.error ? engines.error.message : 'Asking the engines'}</p>}
      </section>

      <div className="system-grid">
        <Invariants />
        <div className="system-col">
          <Bots />
          <section className="panel">
            <div className="panel-head">
              <h2>Your market data connection</h2>
            </div>
            <dl className="feed-stats">
              <div>
                <dt>Status</dt>
                <dd className={state === 'live' && online ? 'up' : 'muted'}>{!online ? 'Offline' : state === 'live' ? 'Live' : state === 'connecting' ? 'Connecting' : 'Reconnecting'}</dd>
              </div>
              <div>
                <dt>Messages received</dt>
                <dd>
                  <Roll value={qty(counters.messages)} numeric={counters.messages} flash={false} />
                </dd>
              </div>
              <div>
                <dt>Gaps repaired</dt>
                <dd className="num">{qty(counters.resyncs)}</dd>
              </div>
            </dl>
            <p className="faint feed-note">
              Every book update carries a sequence number. If one is missed, this page asks for a fresh snapshot instead of
              showing a wrong book.
            </p>
          </section>
        </div>
      </div>
    </div>
  )
}
