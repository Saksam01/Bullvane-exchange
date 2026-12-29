import { useMemo, useRef } from 'react'
import type { Level } from '../lib/market'
import { money, qty } from '../lib/format'
import './ladder.css'

type Side = 'bid' | 'ask'

function useGlints(levels: Level[]) {
  const seen = useRef(new Map<string, { q: number; v: number; dir: 1 | -1 }>())
  return useMemo(() => {
    const map = seen.current
    const out = new Map<string, { v: number; dir: 1 | -1 }>()
    for (const [p, q] of levels) {
      const prev = map.get(p)
      if (!prev) map.set(p, { q, v: 0, dir: 1 })
      else if (prev.q !== q) map.set(p, { q, v: prev.v + 1, dir: q > prev.q ? 1 : -1 })
      const e = map.get(p)!
      out.set(p, { v: e.v, dir: e.dir })
    }
    if (map.size > 400) for (const k of map.keys()) if (!out.has(k)) map.delete(k)
    return out
  }, [levels])
}

type RowsProps = { side: Side; levels: Level[]; rows: number; scale: number; onPick?: (price: string) => void; reverse?: boolean }

function Rows({ side, levels, rows, scale, onPick, reverse }: RowsProps) {
  const glints = useGlints(levels)
  const filled = useMemo(() => {
    let running = 0
    const list = levels.slice(0, rows).map(([p, q]) => {
      running += q
      return { p, q, total: running }
    })
    while (list.length < rows) list.push({ p: '', q: 0, total: 0 })
    return reverse ? list.reverse() : list
  }, [levels, rows, reverse])

  return (
    <div className={`ladder-rows ${side}`} role="rowgroup">
      {filled.map((r, i) =>
        r.p ? (
          <button
            type="button"
            key={r.p}
            className="ladder-row"
            onClick={onPick ? () => onPick(r.p) : undefined}
            tabIndex={onPick ? 0 : -1}
            aria-label={`${side === 'bid' ? 'Bid' : 'Ask'} ${qty(r.q)} at ₹${money(r.p)}`}
          >
            <span className="depth" style={{ transform: `scaleX(${scale ? Math.min(1, r.total / scale) : 0})` }} />
            <span key={glints.get(r.p)?.v} className={`glint ${glints.get(r.p)?.v ? (glints.get(r.p)!.dir > 0 ? 'more' : 'less') : ''}`} />
            <span className="price num">{money(r.p)}</span>
            <span className="qty num">{qty(r.q)}</span>
            <span className="total num">{qty(r.total)}</span>
          </button>
        ) : (
          <div key={'empty' + i} className="ladder-row empty-row" aria-hidden={!!levels.length || i !== (reverse ? rows - 1 : 0)}>
            {!levels.length && i === (reverse ? rows - 1 : 0) && <span className="none">{side === 'bid' ? 'No bids right now' : 'No asks right now'}</span>}
          </div>
        ),
      )}
    </div>
  )
}

type Props = { bids: Level[]; asks: Level[]; rows?: number; onPick?: (price: string) => void }

export function Ladder({ bids, asks, rows = 10, onPick }: Props) {
  const scale = useMemo(() => {
    const sum = (l: Level[]) => l.slice(0, rows).reduce((a, [, q]) => a + q, 0)
    return Math.max(sum(bids), sum(asks))
  }, [bids, asks, rows])
  const bestBid = Number(bids[0]?.[0])
  const bestAsk = Number(asks[0]?.[0])
  const spread = Number.isFinite(bestBid) && Number.isFinite(bestAsk) ? bestAsk - bestBid : NaN
  const mid = (bestBid + bestAsk) / 2
  return (
    <div className="ladder">
      <div className="ladder-cols" aria-hidden>
        <span>Price</span>
        <span>Quantity</span>
        <span>Total</span>
      </div>
      <Rows side="ask" levels={asks} rows={rows} scale={scale} onPick={onPick} reverse />
      <div className="ladder-spread">
        <span className="num">{Number.isFinite(mid) ? money(mid) : '–'}</span>
        <span className="faint num">Spread {Number.isFinite(spread) ? money(spread) : '–'}</span>
      </div>
      <Rows side="bid" levels={bids} rows={rows} scale={scale} onPick={onPick} />
    </div>
  )
}

type PlinthProps = { side: Side; levels: Level[]; rows?: number }

export function PlinthBook({ side, levels, rows = 5 }: PlinthProps) {
  const scale = useMemo(() => levels.slice(0, rows).reduce((a, [, q]) => a + q, 0), [levels, rows])
  return (
    <div className={`plinth-book ${side}`}>
      <Rows side={side} levels={levels} rows={rows} scale={scale} />
    </div>
  )
}
