import { useEffect, useMemo, useRef, useState } from 'react'
import type { Candle } from '../lib/market'
import { clock, money, qty } from '../lib/format'
import './chart.css'

const AXIS = 64
const FOOT = 24
const STEP = 9

function niceTicks(min: number, max: number, count: number) {
  const span = max - min || 1
  const raw = span / count
  const mag = 10 ** Math.floor(Math.log10(raw))
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((s) => s >= raw) ?? raw
  const out: number[] = []
  for (let v = Math.ceil(min / step) * step; v <= max; v += step) out.push(v)
  return out
}

export function CandleChart({ candles, height = 360 }: { candles: Candle[]; height?: number }) {
  const box = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(800)
  const [hover, setHover] = useState<number | null>(null)

  useEffect(() => {
    const el = box.current
    if (!el) return
    const ro = new ResizeObserver(([e]) => setWidth(Math.max(240, Math.floor(e.contentRect.width))))
    ro.observe(el)
    return () => ro.disconnect()
  }, [])

  const plotW = width - AXIS
  const priceH = Math.round((height - FOOT) * 0.8)
  const volTop = priceH + 8
  const volH = height - FOOT - volTop

  const view = useMemo(() => {
    const count = Math.max(10, Math.floor(plotW / STEP))
    const shown = candles.slice(-count)
    if (!shown.length) return null
    let lo = Infinity
    let hi = -Infinity
    let vmax = 1
    for (const c of shown) {
      lo = Math.min(lo, Number(c[3]))
      hi = Math.max(hi, Number(c[2]))
      vmax = Math.max(vmax, c[5])
    }
    const pad = (hi - lo) * 0.08 || hi * 0.002 || 1
    lo -= pad
    hi += pad
    const offset = plotW - shown.length * STEP
    return { shown, lo, hi, vmax, offset }
  }, [candles, plotW])

  if (!view) {
    return (
      <div ref={box} className="chart" style={{ height }}>
        <p className="chart-empty">Waiting for the first trades</p>
      </div>
    )
  }

  const { shown, lo, hi, vmax, offset } = view
  const y = (p: number) => 8 + ((hi - p) / (hi - lo)) * (priceH - 16)
  const x = (i: number) => offset + i * STEP + STEP / 2
  const last = shown[shown.length - 1]
  const lastClose = Number(last[4])
  const ticks = niceTicks(lo, hi, 5)
  const timeEvery = Math.max(1, Math.round(110 / STEP))
  const h = hover !== null ? shown[hover] : null
  const shownCandle = h ?? last
  const rising = Number(shownCandle[4]) >= Number(shownCandle[1])

  return (
    <div ref={box} className="chart" style={{ height }}>
      <div className="chart-readout num" aria-live="off">
        <span>O <b>{money(shownCandle[1])}</b></span>
        <span>H <b>{money(shownCandle[2])}</b></span>
        <span>L <b>{money(shownCandle[3])}</b></span>
        <span>C <b className={rising ? 'up' : 'down'}>{money(shownCandle[4])}</b></span>
        <span>Vol <b>{qty(shownCandle[5])}</b></span>
      </div>
      <svg
        width={width}
        height={height}
        onMouseMove={(e) => {
          const rect = (e.currentTarget as SVGSVGElement).getBoundingClientRect()
          const i = Math.floor((e.clientX - rect.left - offset) / STEP)
          setHover(i >= 0 && i < shown.length ? i : null)
        }}
        onMouseLeave={() => setHover(null)}
        role="img"
        aria-label={`Price chart, last ${money(lastClose)}`}
      >
        {ticks.map((t) => (
          <g key={t}>
            <line x1={0} x2={plotW} y1={y(t)} y2={y(t)} className="grid" />
            <text x={plotW + 10} y={y(t) + 4} className="axis num">
              {money(t)}
            </text>
          </g>
        ))}
        {shown.map((c, i) =>
          i % timeEvery === 0 ? (
            <text key={'t' + c[0]} x={x(i)} y={height - 7} className="axis num" textAnchor="middle">
              {clock(c[0]).slice(0, 5)}
            </text>
          ) : null,
        )}
        {shown.map((c, i) => {
          const o = Number(c[1])
          const cl = Number(c[4])
          const up = cl >= o
          const top = y(Math.max(o, cl))
          const bodyH = Math.max(1, Math.abs(y(o) - y(cl)))
          const vh = (c[5] / vmax) * volH
          return (
            <g key={c[0]} className={`candle ${up ? 'rise' : 'fall'} ${i === shown.length - 1 ? 'latest' : ''}`}>
              <line x1={x(i)} x2={x(i)} y1={y(Number(c[2]))} y2={y(Number(c[3]))} />
              <rect x={x(i) - 3} y={top} width={6} height={bodyH} rx={1} />
              <rect className="vol" x={x(i) - 3} y={volTop + volH - vh} width={6} height={vh} />
            </g>
          )
        })}
        <line x1={0} x2={plotW} y1={y(lastClose)} y2={y(lastClose)} className="last-line" />
        <g className="last-tag" transform={`translate(${plotW + 4}, ${y(lastClose) - 10})`}>
          <rect width={AXIS - 6} height={20} rx={3} />
          <text x={6} y={14} className="num">
            {money(lastClose)}
          </text>
        </g>
        {h && hover !== null && (
          <g className="crosshair">
            <line x1={x(hover)} x2={x(hover)} y1={0} y2={height - FOOT} />
            <text x={x(hover)} y={height - 7} textAnchor="middle" className="axis num hover-time">
              {clock(h[0])}
            </text>
          </g>
        )}
      </svg>
    </div>
  )
}
