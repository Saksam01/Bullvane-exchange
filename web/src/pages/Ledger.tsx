import { useState } from 'react'
import type { Balance, Journal } from '../lib/api'
import { usePoll } from '../lib/hooks'
import { money, qty, rupees, toNumber, when } from '../lib/format'
import './pages.css'

const TYPES: Record<string, string> = {
  MINT: 'Cash issued',
  ISSUE: 'Shares issued',
  RESERVE: 'Reserved',
  RELEASE: 'Released',
  TRADE: 'Trade',
}

function amount(asset: string, v: string) {
  return asset === 'INR' ? money(v) : qty(v)
}

const OWNER: Record<string, string> = { you: 'Your', counterparty: 'Counterparty', platform: 'Exchange' }

function account(name: string) {
  const [owner, ...rest] = name.split(':')
  return [OWNER[owner] ?? owner, ...rest].join(' ')
}

function Entry({ j }: { j: Journal }) {
  const [open, setOpen] = useState(false)
  const assets = [...new Set(j.postings.map((p) => p.asset))]
  const balanced = assets.every((a) => j.postings.filter((p) => p.asset === a).reduce((s, p) => s + Math.round(toNumber(p.amount) * 100), 0) === 0)
  return (
    <li className={`entry ${open ? 'open' : ''}`}>
      <button type="button" className="entry-head" onClick={() => setOpen((o) => !o)} aria-expanded={open}>
        <span className="faint num">{when(j.time)}</span>
        <span className={`entry-type t-${j.type.toLowerCase()}`}>{TYPES[j.type] ?? j.type}</span>
        <span className="entry-desc">{j.description}</span>
        <span className={`entry-check ${balanced ? 'ok' : 'bad'}`}>{balanced ? 'Balanced' : 'Unbalanced'}</span>
        <svg className="entry-caret" width="12" height="12" viewBox="0 0 12 12" aria-hidden>
          <path d="M3 4.5l3 3 3-3" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
        </svg>
      </button>
      <div className="entry-body">
        <div>
          <table className="table postings">
            <thead>
              <tr>
                <th>Account</th>
                <th>Asset</th>
                <th className="r">Debit</th>
                <th className="r">Credit</th>
              </tr>
            </thead>
            <tbody>
              {j.postings.map((p, i) => {
                const n = toNumber(p.amount)
                return (
                  <tr key={i}>
                    <td>{account(p.account)}</td>
                    <td className="faint">{p.asset === 'INR' ? 'Rupees' : p.asset}</td>
                    <td className="r num up">{n > 0 ? amount(p.asset, p.amount) : ''}</td>
                    <td className="r num down">{n < 0 ? amount(p.asset, String(-n)) : ''}</td>
                  </tr>
                )
              })}
            </tbody>
          </table>
          <p className="faint entry-ref num">Reference {j.eventRef}</p>
        </div>
      </div>
    </li>
  )
}

export function Ledger() {
  const balances = usePoll<Balance[]>('/v1/balances', 3000)
  const journal = usePoll<Journal[]>('/v1/ledger', 4000)
  return (
    <div className="page-wrap">
      <header className="page-head">
        <div>
          <h1>Ledger</h1>
          <p className="muted">Every movement of your money and shares, as balanced double-entry journals.</p>
        </div>
      </header>

      <section className="panel">
        <div className="panel-head">
          <h2>Balances</h2>
          <span className="faint">Reserved amounts are held for your open orders</span>
        </div>
        <table className="table">
          <thead>
            <tr>
              <th>Asset</th>
              <th className="r">Available</th>
              <th className="r">Reserved</th>
              <th className="r">Total</th>
              <th className="r" aria-label="Reserved share" />
            </tr>
          </thead>
          <tbody>
            {(balances.data ?? []).map((b) => {
              const total = toNumber(b.total)
              const reserved = toNumber(b.reserved)
              const fmt = (v: string) => (b.asset === 'INR' ? rupees(v) : qty(v))
              return (
                <tr key={b.asset}>
                  <td>{b.asset === 'INR' ? 'Rupees' : b.asset}</td>
                  <td className="r num">{fmt(b.available)}</td>
                  <td className="r num">{reserved ? fmt(b.reserved) : <span className="faint">–</span>}</td>
                  <td className="r num">{fmt(b.total)}</td>
                  <td className="r">
                    <span className="weight">
                      <span className="weight-track"><span className="weight-bar reserved" style={{ transform: `scaleX(${total ? reserved / total : 0})` }} /></span>
                    </span>
                  </td>
                </tr>
              )
            })}
          </tbody>
        </table>
      </section>

      <section className="panel">
        <div className="panel-head">
          <h2>Journal</h2>
          <span className="faint">Open an entry to see its postings. Debits and credits of each asset always sum to zero.</span>
        </div>
        {journal.data?.length ? (
          <ol className="journal">
            {journal.data.map((j) => (
              <Entry key={j.id} j={j} />
            ))}
          </ol>
        ) : (
          <p className="empty">{journal.data ? 'No journal entries yet.' : 'Loading the journal'}</p>
        )}
      </section>
    </div>
  )
}
