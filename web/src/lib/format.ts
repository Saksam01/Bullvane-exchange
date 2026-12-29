const price = new Intl.NumberFormat('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const whole = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 0 })
const compact = new Intl.NumberFormat('en-IN', { notation: 'compact', maximumFractionDigits: 1 })
const time = new Intl.DateTimeFormat('en-IN', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })
const dateTime = new Intl.DateTimeFormat('en-IN', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', hour12: false })

export const toNumber = (v: string | number | null | undefined) => (v === null || v === undefined || v === '' ? NaN : Number(v))

export function money(v: string | number | null | undefined) {
  const n = toNumber(v)
  return Number.isFinite(n) ? price.format(n) : '–'
}

export function rupees(v: string | number | null | undefined) {
  const n = toNumber(v)
  if (!Number.isFinite(n)) return '–'
  return (n < 0 ? '−₹' : '₹') + price.format(Math.abs(n))
}

export function signedRupees(v: number) {
  if (!Number.isFinite(v)) return '–'
  return (v > 0 ? '+₹' : v < 0 ? '−₹' : '₹') + price.format(Math.abs(v))
}

export function qty(v: string | number | null | undefined) {
  const n = toNumber(v)
  return Number.isFinite(n) ? whole.format(n) : '–'
}

export function short(v: number) {
  return Number.isFinite(v) ? compact.format(v) : '–'
}

export function percent(v: number, digits = 2) {
  if (!Number.isFinite(v)) return '–'
  return (v > 0 ? '+' : v < 0 ? '−' : '') + Math.abs(v).toFixed(digits) + '%'
}

export function clock(ms: number | string) {
  return time.format(new Date(ms))
}

export function when(ms: number | string) {
  return dateTime.format(new Date(ms))
}

export function ticksToRupees(ticks: number | null | undefined) {
  return ticks === null || ticks === undefined || ticks <= 0 ? NaN : ticks * 0.05
}

export const SYMBOL_NAMES: Record<string, string> = {
  BHARTIARTL: 'Bharti Airtel',
  HDFCBANK: 'HDFC Bank',
  INFY: 'Infosys',
  ITC: 'ITC',
  ONGC: 'Oil and Natural Gas Corp.',
  RELIANCE: 'Reliance Industries',
  SBIN: 'State Bank of India',
  TATAPOWER: 'Tata Power',
  TCS: 'Tata Consultancy Services',
  WIPRO: 'Wipro',
}

export function idempotencyKey() {
  return crypto.randomUUID()
}
