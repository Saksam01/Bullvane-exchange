import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Link, NavLink, Navigate, Outlet, useLocation } from 'react-router'
import { signOut, type Balance } from '../lib/api'
import { usePoll, useSession } from '../lib/hooks'
import { useFeedState } from '../lib/market'
import { rupees } from '../lib/format'
import { Wordmark } from './Wordmark'
import './shell.css'

const LINKS = [
  { to: '/trade', label: 'Trade' },
  { to: '/portfolio', label: 'Portfolio' },
  { to: '/ledger', label: 'Ledger' },
  { to: '/system', label: 'System' },
]

function NavIndicator({ nav }: { nav: React.RefObject<HTMLElement | null> }) {
  const { pathname } = useLocation()
  const [rect, setRect] = useState<{ x: number; w: number } | null>(null)
  useLayoutEffect(() => {
    const place = () => {
      const active = nav.current?.querySelector<HTMLElement>('a.active')
      if (!active || !nav.current) return setRect(null)
      const base = nav.current.getBoundingClientRect()
      const r = active.getBoundingClientRect()
      setRect({ x: r.left - base.left, w: r.width })
    }
    place()
    window.addEventListener('resize', place)
    return () => window.removeEventListener('resize', place)
  }, [pathname, nav])
  return <span className="nav-indicator" style={rect ? { transform: `translateX(${rect.x}px)`, width: rect.w } : { opacity: 0 }} />
}

function RouteSweep() {
  const { pathname } = useLocation()
  const [run, setRun] = useState(0)
  const first = useRef(true)
  useEffect(() => {
    if (first.current) {
      first.current = false
      return
    }
    setRun((r) => r + 1)
  }, [pathname])
  return run ? <span key={run} className="route-sweep" aria-hidden /> : null
}

function FeedStatus() {
  const state = useFeedState()
  const label = state === 'live' ? 'Live' : state === 'connecting' ? 'Connecting' : 'Reconnecting'
  return (
    <span className={`feed-status ${state}`} title="Market data connection">
      <span className={`dot ${state === 'live' ? 'pulse' : ''}`} />
      {label}
    </span>
  )
}

function Cash() {
  const { data } = usePoll<Balance[]>('/v1/balances', 4000)
  const inr = data?.find((b) => b.asset === 'INR')
  return (
    <Link to="/ledger" viewTransition className="cash" title="Available cash">
      <span className="faint">Cash</span>
      <span className="num">{inr ? rupees(inr.available) : '–'}</span>
    </Link>
  )
}

function Account() {
  const session = useSession()
  const [open, setOpen] = useState(false)
  const ref = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (!open) return
    const close = (e: MouseEvent) => !ref.current?.contains(e.target as Node) && setOpen(false)
    const esc = (e: KeyboardEvent) => e.key === 'Escape' && setOpen(false)
    document.addEventListener('mousedown', close)
    document.addEventListener('keydown', esc)
    return () => {
      document.removeEventListener('mousedown', close)
      document.removeEventListener('keydown', esc)
    }
  }, [open])
  const name = session?.user.displayName ?? ''
  return (
    <div className="account" ref={ref}>
      <button type="button" className="avatar" onClick={() => setOpen((o) => !o)} aria-expanded={open} aria-haspopup="menu">
        {name.slice(0, 1).toUpperCase()}
      </button>
      {open && (
        <div className="account-menu" role="menu">
          <p className="account-name">{name}</p>
          <p className="account-email faint">{session?.user.email}</p>
          <button type="button" role="menuitem" className="account-item" onClick={() => signOut()}>
            Sign out
          </button>
        </div>
      )}
    </div>
  )
}

export function Shell() {
  const session = useSession()
  const nav = useRef<HTMLElement>(null)
  const location = useLocation()
  if (!session) return <Navigate to="/signin" replace state={{ from: location.pathname }} />
  return (
    <div className="shell">
      <header className="topbar">
        <Link to="/" viewTransition className="topbar-brand" aria-label="Bullvane home">
          <Wordmark />
        </Link>
        <nav ref={nav} className="topnav" aria-label="Main">
          {LINKS.map((l) => (
            <NavLink key={l.to} to={l.to} viewTransition>
              {l.label}
            </NavLink>
          ))}
          <NavIndicator nav={nav} />
        </nav>
        <div className="topbar-right">
          <FeedStatus />
          <Cash />
          <Account />
        </div>
        <RouteSweep />
      </header>
      <main className="page">
        <Outlet />
      </main>
    </div>
  )
}
