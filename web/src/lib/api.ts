export type User = { id: number; email: string; displayName: string; role: string }

export type Session = { accessToken: string; refreshToken: string; user: User }

export type Order = {
  id: number
  symbol: string
  side: 'BUY' | 'SELL'
  type: 'LIMIT' | 'MARKET'
  tif: 'GTC' | 'IOC' | 'FOK'
  price: string | null
  qty: number
  filledQty: number
  avgPrice: string | null
  status: 'PENDING_NEW' | 'NEW' | 'PARTIALLY_FILLED' | 'FILLED' | 'CANCELLED' | 'REJECTED'
  reason: string | null
  reserved: string
  reserveAsset: string
  createdAt: string
  updatedAt: string
  cancelRequested: boolean
}

export type Fill = {
  id: number
  orderId: number
  symbol: string
  side: 'BUY' | 'SELL'
  price: string
  qty: number
  fee: string
  liquidity: 'MAKER' | 'TAKER'
  tradeId: number
  time: string
}

export type Balance = { asset: string; available: string; reserved: string; total: string }

export type SymbolInfo = {
  symbol: string
  name: string
  refPrice: string
  lastPrice: string | null
  status: 'TRADING' | 'HALTED'
  haltReason: 'PRICE_BAND' | 'MANUAL' | null
  haltedUntil: string | null
}

export type Posting = { account: string; asset: string; amount: string }

export type Journal = {
  id: number
  type: string
  eventRef: string
  orderId: number | null
  description: string
  time: string
  postings: Posting[]
}

export type InvariantReport = { ok: boolean; checks: { name: string; ok: boolean; detail: string }[] }

export type EngineStatus = {
  partitions: {
    partition: number
    state: string
    replayedOnStart: number
    rebuildMillis: number
    restarts: number
    restoredFromOffset: number
    snapshotsWritten: number
  }[]
  symbols: {
    symbol: string
    partition: number
    lastSeq: number
    restingOrders: number
    bestBid: number | null
    bestAsk: number | null
    lastTradeId: number
    stateHash: string
    halted: boolean
    referencePrice: number
  }[]
}

export type BotStatus = {
  level: 'OFF' | 'CALM' | 'BUSY' | 'STRESS'
  bots: number
  orders: number
  accepted: number
  cancels: number
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message)
  }
}

const KEY = 'bullvane.session'
let session: Session | null = read()
const listeners = new Set<(s: Session | null) => void>()

function read(): Session | null {
  try {
    const raw = localStorage.getItem(KEY)
    return raw ? (JSON.parse(raw) as Session) : null
  } catch {
    return null
  }
}

export function currentSession() {
  return session
}

export function setSession(next: Session | null) {
  session = next
  if (next) localStorage.setItem(KEY, JSON.stringify(next))
  else localStorage.removeItem(KEY)
  listeners.forEach((l) => l(next))
}

export function onSession(listener: (s: Session | null) => void) {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

let refreshing: Promise<boolean> | null = null

async function refresh(): Promise<boolean> {
  if (!session) return false
  refreshing ??= (async () => {
    try {
      const res = await fetch('/v1/auth/refresh', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ refreshToken: session!.refreshToken }),
      })
      if (!res.ok) {
        setSession(null)
        return false
      }
      const body = await res.json()
      setSession({ accessToken: body.accessToken, refreshToken: body.refreshToken, user: body.user })
      return true
    } catch {
      return false
    } finally {
      setTimeout(() => (refreshing = null), 0)
    }
  })()
  return refreshing
}

type Options = { method?: string; body?: unknown; idempotencyKey?: string; auth?: boolean }

export async function api<T>(path: string, options: Options = {}): Promise<T> {
  const send = () => {
    const headers: Record<string, string> = {}
    if (options.body !== undefined) headers['Content-Type'] = 'application/json'
    if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey
    if (options.auth !== false && session) headers.Authorization = `Bearer ${session.accessToken}`
    return fetch(path, {
      method: options.method ?? 'GET',
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
    })
  }
  let res = await send()
  if (res.status === 401 && options.auth !== false && session && (await refresh())) {
    res = await send()
  }
  if (res.status === 204) return undefined as T
  const text = await res.text()
  const body = text ? JSON.parse(text) : undefined
  if (!res.ok && !(path.endsWith('/invariants') && body?.checks)) {
    const error = body?.error
    throw new ApiError(res.status, error?.code ?? 'UNAVAILABLE', error?.message ?? 'The exchange did not respond. Check that the services are running.')
  }
  return body as T
}

export async function signIn(email: string, password: string) {
  const body = await api<Session>('/v1/auth/login', { method: 'POST', body: { email, password }, auth: false })
  setSession({ accessToken: body.accessToken, refreshToken: body.refreshToken, user: body.user })
}

export async function signUp(displayName: string, email: string, password: string) {
  const body = await api<Session>('/v1/auth/signup', { method: 'POST', body: { displayName, email, password }, auth: false })
  setSession({ accessToken: body.accessToken, refreshToken: body.refreshToken, user: body.user })
}

export async function signOut() {
  const s = session
  setSession(null)
  if (s) {
    fetch('/v1/auth/logout', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${s.accessToken}` },
      body: JSON.stringify({ refreshToken: s.refreshToken }),
    }).catch(() => {})
  }
}

export const DEMO = { email: 'demo@bullvane.dev', password: 'demo-trader-2026' }
