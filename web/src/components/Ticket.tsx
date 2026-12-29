import { useEffect, useState, type FormEvent } from 'react'
import { api, ApiError, type Balance, type Order, type SymbolInfo } from '../lib/api'
import { clock, idempotencyKey, money, qty as fmtQty, rupees, toNumber } from '../lib/format'
import { Segmented } from './Segmented'
import { useNotify } from './Toasts'
import './ticket.css'

type Side = 'BUY' | 'SELL'
type Type = 'LIMIT' | 'MARKET'
type Tif = 'GTC' | 'IOC' | 'FOK'

const TICK = 0.05

type Props = {
  symbol: string
  info: SymbolInfo | undefined
  balances: Balance[] | null
  pickedPrice: { price: string; at: number } | null
  reference: number
  onPlaced: (o: Order) => void
}

export function Ticket({ symbol, info, balances, pickedPrice, reference, onPlaced }: Props) {
  const notify = useNotify()
  const [side, setSide] = useState<Side>('BUY')
  const [type, setType] = useState<Type>('LIMIT')
  const [tif, setTif] = useState<Tif>('GTC')
  const [price, setPrice] = useState('')
  const [quantity, setQuantity] = useState('10')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  useEffect(() => {
    if (pickedPrice) {
      setType('LIMIT')
      setPrice(pickedPrice.price)
    }
  }, [pickedPrice])

  useEffect(() => {
    setPrice('')
    setError('')
  }, [symbol])

  useEffect(() => {
    if (!price && Number.isFinite(reference) && reference > 0) setPrice(reference.toFixed(2))
  }, [price, reference])

  useEffect(() => {
    if (type === 'MARKET' && tif === 'GTC') setTif('IOC')
  }, [type, tif])

  const cash = toNumber(balances?.find((b) => b.asset === 'INR')?.available)
  const held = toNumber(balances?.find((b) => b.asset === symbol)?.available) || 0
  const p = type === 'LIMIT' ? toNumber(price) : reference
  const q = Math.floor(toNumber(quantity))
  const value = Number.isFinite(p) && q > 0 ? p * q : NaN
  const maxQty = side === 'BUY' ? (Number.isFinite(p) && p > 0 ? Math.floor((cash || 0) / (p * 1.001)) : 0) : held
  const halted = info?.status === 'HALTED'

  const nudge = (dir: 1 | -1) => {
    const base = toNumber(price)
    const next = (Number.isFinite(base) ? base : reference) + dir * TICK
    setPrice(Math.max(TICK, Math.round(next / TICK) * TICK).toFixed(2))
  }

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    if (busy || halted) return
    setBusy(true)
    setError('')
    try {
      const order = await api<Order>('/v1/orders', {
        method: 'POST',
        idempotencyKey: idempotencyKey(),
        body: { symbol, side, type, tif, price: type === 'LIMIT' ? Number(price) : null, qty: q },
      })
      onPlaced(order)
      notify({
        tone: 'info',
        title: `${side === 'BUY' ? 'Buy' : 'Sell'} order sent`,
        body: `${fmtQty(q)} ${symbol}${type === 'LIMIT' ? ` at ₹${money(price)}` : ' at market'}, ${clock(Date.now())}`,
      })
    } catch (err) {
      setError(err instanceof ApiError ? err.message : 'The order could not be sent.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className={`ticket ${side.toLowerCase()}`} onSubmit={submit}>
      <Segmented
        label="Side"
        className="ticket-side"
        thumbClass={side === 'BUY' ? 'thumb-buy' : 'thumb-sell'}
        value={side}
        onChange={setSide}
        options={[
          { value: 'BUY', label: 'Buy' },
          { value: 'SELL', label: 'Sell' },
        ]}
      />
      <div className="ticket-row">
        <Segmented
          label="Order type"
          value={type}
          onChange={setType}
          options={[
            { value: 'LIMIT', label: 'Limit' },
            { value: 'MARKET', label: 'Market' },
          ]}
        />
        <Segmented
          label="Time in force"
          value={tif}
          onChange={setTif}
          options={[
            { value: 'GTC', label: 'GTC', disabled: type === 'MARKET' },
            { value: 'IOC', label: 'IOC' },
            { value: 'FOK', label: 'FOK' },
          ]}
        />
      </div>
      <p className="ticket-hint faint">
        {tif === 'GTC'
          ? 'Rests in the book until it fills or you cancel it.'
          : tif === 'IOC'
            ? 'Fills what it can now; the rest is cancelled.'
            : 'Fills completely now, or not at all.'}
      </p>

      <label className={`field ticket-price ${type === 'MARKET' ? 'is-market' : ''}`}>
        <span>Price</span>
        {type === 'LIMIT' ? (
          <div className="stepper">
            <button type="button" onClick={() => nudge(-1)} aria-label="Lower the price by one tick">
              −
            </button>
            <input
              className="input num"
              inputMode="decimal"
              value={price}
              onChange={(e) => setPrice(e.target.value.replace(/[^0-9.]/g, ''))}
              onBlur={() => {
                const n = toNumber(price)
                if (Number.isFinite(n) && n > 0) setPrice((Math.round(n / TICK) * TICK).toFixed(2))
              }}
              required
            />
            <button type="button" onClick={() => nudge(1)} aria-label="Raise the price by one tick">
              +
            </button>
          </div>
        ) : (
          <div className="input market-note">Best available, within 5% of {money(reference)}</div>
        )}
      </label>

      <label className="field">
        <span>Quantity</span>
        <input className="input num" inputMode="numeric" value={quantity} onChange={(e) => setQuantity(e.target.value.replace(/\D/g, ''))} required />
      </label>
      <div className="ticket-portions" role="group" aria-label="Quantity as a share of what you can trade">
        {[0.25, 0.5, 1].map((f) => (
          <button key={f} type="button" disabled={!maxQty} onClick={() => setQuantity(String(Math.max(1, Math.floor(maxQty * f))))}>
            {f === 1 ? 'Max' : `${f * 100}%`}
          </button>
        ))}
      </div>

      <dl className="ticket-summary">
        <div>
          <dt>Order value</dt>
          <dd className="num">{rupees(value)}</dd>
        </div>
        <div>
          <dt>{side === 'BUY' ? 'Cash available' : `${symbol} you can sell`}</dt>
          <dd className="num">{side === 'BUY' ? rupees(cash) : fmtQty(held)}</dd>
        </div>
      </dl>

      {halted && (
        <p className="ticket-halt" role="status">
          {info?.haltReason === 'PRICE_BAND'
            ? `Trading is paused after a sharp price move${info.haltedUntil ? ` and resumes at ${clock(info.haltedUntil)}` : ''}.`
            : 'Trading is paused by the exchange.'}{' '}
          You can still cancel open orders.
        </p>
      )}
      {error && (
        <p className="ticket-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" className={`button ticket-submit ${side === 'BUY' ? 'buy' : 'sell'}`} disabled={busy || halted || !(q > 0)}>
        {busy ? 'Sending' : `${side === 'BUY' ? 'Buy' : 'Sell'} ${q > 0 ? fmtQty(q) : ''} ${symbol}`}
      </button>
    </form>
  )
}
