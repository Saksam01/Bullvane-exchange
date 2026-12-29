import { useEffect, useRef, useState } from 'react'
import './roll.css'

const DIGITS = '0123456789'

type Props = { value: string; numeric?: number; className?: string; flash?: boolean }

export function Roll({ value, numeric, className = '', flash = true }: Props) {
  const previous = useRef(numeric)
  const [tone, setTone] = useState<'' | 'up' | 'down'>('')
  useEffect(() => {
    const before = previous.current
    previous.current = numeric
    if (!flash || before === undefined || numeric === undefined || !Number.isFinite(before) || before === numeric) return
    setTone(numeric > before ? 'up' : 'down')
    const t = setTimeout(() => setTone(''), 900)
    return () => clearTimeout(t)
  }, [numeric, flash])

  const chars = [...value]
  return (
    <span className={`roll num ${tone ? 'tone-' + tone : ''} ${className}`} aria-label={value} role="text">
      {chars.map((c, i) => {
        const key = chars.length - i
        const d = DIGITS.indexOf(c)
        if (d < 0) {
          return (
            <span key={key} className="roll-char" aria-hidden>
              {c}
            </span>
          )
        }
        return (
          <span key={key} className="roll-digit" aria-hidden>
            <span className="roll-strip" style={{ transform: `translateY(${-d * 10}%)` }}>
              {DIGITS.split('').map((x) => (
                <span key={x}>{x}</span>
              ))}
            </span>
            <span className="roll-ghost">{c}</span>
          </span>
        )
      })}
    </span>
  )
}
