import { useEffect, useRef, useState, useSyncExternalStore } from 'react'

export type Ticker = {
  symbol: string
  last: string | null
  open: string | null
  high: string | null
  low: string | null
  volume: number
  trades: number
  status: 'TRADING' | 'HALTED'
  haltReason: string | null
}

export type Level = [price: string, qty: number]
export type Trade = { symbol: string; id: number; price: string; qty: number; side: 'BUY' | 'SELL'; time: number }
export type Candle = [time: number, open: string, high: string, low: string, close: string, volume: number]
export type FeedState = 'connecting' | 'live' | 'reconnecting'

type Message = { type: string; [key: string]: any }
type Handler = (m: Message) => void

class Feed {
  private socket: WebSocket | null = null
  private handlers = new Map<string, Set<Handler>>()
  private attempts = 0
  private stateListeners = new Set<() => void>()
  state: FeedState = 'connecting'
  resyncs = 0
  messages = 0

  private setState(s: FeedState) {
    this.state = s
    this.stateListeners.forEach((l) => l())
  }

  onState = (l: () => void) => {
    this.stateListeners.add(l)
    return () => {
      this.stateListeners.delete(l)
    }
  }

  private connect() {
    const proto = location.protocol === 'https:' ? 'wss' : 'ws'
    const ws = new WebSocket(`${proto}://${location.host}/ws`)
    this.socket = ws
    ws.onopen = () => {
      this.attempts = 0
      this.setState('live')
      const channels = [...this.handlers.keys()]
      if (channels.length) ws.send(JSON.stringify({ op: 'subscribe', channels }))
    }
    ws.onmessage = (e) => {
      this.messages++
      const m = JSON.parse(e.data) as Message
      const channel = channelOf(m)
      if (channel) this.handlers.get(channel)?.forEach((h) => h(m))
    }
    ws.onclose = () => {
      this.socket = null
      if (!this.handlers.size) return
      this.setState('reconnecting')
      const delay = Math.min(8000, 400 * 2 ** this.attempts++)
      setTimeout(() => this.handlers.size && !this.socket && this.connect(), delay)
    }
  }

  subscribe(channel: string, handler: Handler) {
    let set = this.handlers.get(channel)
    const fresh = !set
    if (!set) this.handlers.set(channel, (set = new Set()))
    set.add(handler)
    if (!this.socket) this.connect()
    else if (fresh && this.socket.readyState === WebSocket.OPEN) {
      this.socket.send(JSON.stringify({ op: 'subscribe', channels: [channel] }))
    }
    return () => {
      set!.delete(handler)
      if (set!.size) return
      this.handlers.delete(channel)
      if (this.socket?.readyState === WebSocket.OPEN) {
        this.socket.send(JSON.stringify({ op: 'unsubscribe', channels: [channel] }))
      }
    }
  }

  resync(channel: string) {
    this.resyncs++
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ op: 'resync', channel }))
  }
}

function channelOf(m: Message): string | null {
  switch (m.type) {
    case 'book.snapshot':
    case 'book.delta':
      return `book.${m.symbol}`
    case 'trade':
    case 'trades.snapshot':
      return `trades.${m.symbol}`
    case 'candle':
    case 'candles.snapshot':
      return `candles.${m.symbol}.${m.interval}`
    case 'ticker':
    case 'tickers.snapshot':
      return 'tickers'
    default:
      return null
  }
}

export const feed = new Feed()

export function useFeedState() {
  return useSyncExternalStore(feed.onState, () => feed.state)
}

function useFrameState<T>(initial: T): [T, (next: T) => void] {
  const [value, setValue] = useState(initial)
  const pending = useRef<{ v: T } | null>(null)
  const frame = useRef(0)
  useEffect(
    () => () => {
      cancelAnimationFrame(frame.current)
      frame.current = 0
    },
    [],
  )
  const set = (next: T) => {
    pending.current = { v: next }
    if (frame.current) return
    frame.current = requestAnimationFrame(() => {
      frame.current = 0
      if (pending.current) setValue(pending.current.v)
      pending.current = null
    })
  }
  return [value, set]
}

export function useTickers() {
  const [tickers, setTickers] = useFrameState<Record<string, Ticker>>({})
  useEffect(() => {
    let map: Record<string, Ticker> = {}
    return feed.subscribe('tickers', (m) => {
      if (m.type === 'tickers.snapshot') {
        map = Object.fromEntries((m.tickers as Ticker[]).map((t) => [t.symbol, t]))
      } else {
        const { type: _, ...t } = m
        map = { ...map, [m.symbol]: t as Ticker }
      }
      setTickers(map)
    })
  }, [])
  return tickers
}

export type Book = { bids: Level[]; asks: Level[]; seq: number; ready: boolean }

export function useBook(symbol: string, depth = 12) {
  const [book, setBook] = useFrameState<Book>({ bids: [], asks: [], seq: 0, ready: false })
  useEffect(() => {
    const bids = new Map<string, number>()
    const asks = new Map<string, number>()
    let seq = -1
    let waiting = true
    const publish = () => {
      const sort = (m: Map<string, number>, desc: boolean) =>
        [...m.entries()].sort((a, b) => (desc ? Number(b[0]) - Number(a[0]) : Number(a[0]) - Number(b[0]))).slice(0, depth) as Level[]
      setBook({ bids: sort(bids, true), asks: sort(asks, false), seq, ready: true })
    }
    setBook({ bids: [], asks: [], seq: 0, ready: false })
    return feed.subscribe(`book.${symbol}`, (m) => {
      if (m.type === 'book.snapshot') {
        bids.clear()
        asks.clear()
        for (const [p, q] of m.bids as Level[]) bids.set(p, q)
        for (const [p, q] of m.asks as Level[]) asks.set(p, q)
        seq = m.seq
        waiting = false
        publish()
        return
      }
      if (waiting) return
      if (m.seq !== seq + 1) {
        waiting = true
        feed.resync(`book.${symbol}`)
        return
      }
      seq = m.seq
      for (const [side, p, q] of m.changes as ['B' | 'S', string, number][]) {
        const target = side === 'B' ? bids : asks
        if (q === 0) target.delete(p)
        else target.set(p, q)
      }
      publish()
    })
  }, [symbol, depth])
  return book
}

export function useTrades(symbol: string, keep = 60) {
  const [trades, setTrades] = useFrameState<Trade[]>([])
  useEffect(() => {
    let list: Trade[] = []
    setTrades([])
    return feed.subscribe(`trades.${symbol}`, (m) => {
      if (m.type === 'trades.snapshot') list = [...(m.trades as Trade[])].reverse().slice(0, keep)
      else {
        const { type: _, ...t } = m
        list = [t as Trade, ...list].slice(0, keep)
      }
      setTrades(list)
    })
  }, [symbol, keep])
  return trades
}

export function useCandles(symbol: string, interval: string) {
  const [candles, setCandles] = useFrameState<Candle[]>([])
  useEffect(() => {
    let list: Candle[] = []
    setCandles([])
    return feed.subscribe(`candles.${symbol}.${interval}`, (m) => {
      if (m.type === 'candles.snapshot') list = m.candles as Candle[]
      else {
        const c = m.candle as Candle
        const last = list[list.length - 1]
        list = last && last[0] === c[0] ? [...list.slice(0, -1), c] : [...list, c].slice(-400)
      }
      setCandles(list)
    })
  }, [symbol, interval])
  return candles
}
