import { createContext, useCallback, useContext, useState, type ReactNode } from 'react'
import './toasts.css'

type Tone = 'fill' | 'info' | 'error'
type Toast = { id: number; tone: Tone; title: string; body?: string; leaving?: boolean }

const Ctx = createContext<(t: Omit<Toast, 'id' | 'leaving'>) => void>(() => {})

let next = 1

export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<Toast[]>([])
  const dismiss = useCallback((id: number) => {
    setToasts((all) => all.map((t) => (t.id === id ? { ...t, leaving: true } : t)))
    setTimeout(() => setToasts((all) => all.filter((t) => t.id !== id)), 320)
  }, [])
  const notify = useCallback(
    (t: Omit<Toast, 'id' | 'leaving'>) => {
      const id = next++
      setToasts((all) => [...all.slice(-3), { ...t, id }])
      setTimeout(() => dismiss(id), t.tone === 'error' ? 7000 : 4500)
    },
    [dismiss],
  )
  return (
    <Ctx.Provider value={notify}>
      {children}
      <div className="toasts" role="status" aria-live="polite">
        {toasts.map((t) => (
          <div key={t.id} className={`toast ${t.tone} ${t.leaving ? 'leaving' : ''}`}>
            {t.tone === 'fill' ? <Seal /> : <span className={`toast-bar ${t.tone}`} />}
            <div>
              <p className="toast-title">{t.title}</p>
              {t.body && <p className="toast-body">{t.body}</p>}
            </div>
            <button type="button" className="toast-close" onClick={() => dismiss(t.id)} aria-label="Dismiss">
              <svg width="12" height="12" viewBox="0 0 12 12" aria-hidden>
                <path d="M2 2l8 8M10 2l-8 8" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
              </svg>
            </button>
          </div>
        ))}
      </div>
    </Ctx.Provider>
  )
}

function Seal() {
  return (
    <svg className="seal" width="36" height="36" viewBox="0 0 36 36" aria-hidden>
      <circle cx="18" cy="18" r="16" className="seal-ring" />
      <circle cx="18" cy="18" r="12.5" className="seal-inner" />
      <path d="M12.5 18.5l3.8 3.8 7.4-8" className="seal-tick" />
    </svg>
  )
}

export function useNotify() {
  return useContext(Ctx)
}
