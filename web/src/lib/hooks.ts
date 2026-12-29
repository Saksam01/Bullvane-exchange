import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { api, currentSession, onSession } from './api'

export function useSession() {
  return useSyncExternalStore(onSession, currentSession)
}

export function usePoll<T>(path: string | null, every = 0) {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const alive = useRef(true)
  const load = useCallback(async () => {
    if (!path) return
    try {
      const next = await api<T>(path)
      if (alive.current) {
        setData(next)
        setError(null)
      }
    } catch (e) {
      if (alive.current) setError(e as Error)
    }
  }, [path])
  useEffect(() => {
    alive.current = true
    load()
    if (!every) return () => void (alive.current = false)
    const id = setInterval(() => {
      if (document.visibilityState === 'visible') load()
    }, every)
    return () => {
      alive.current = false
      clearInterval(id)
    }
  }, [load, every])
  return { data, error, reload: load }
}

export function usePrevious<T>(value: T) {
  const ref = useRef<T>(value)
  const prev = ref.current
  useEffect(() => {
    ref.current = value
  }, [value])
  return prev
}

export function useReducedMotion() {
  const query = '(prefers-reduced-motion: reduce)'
  return useSyncExternalStore(
    (cb) => {
      const m = matchMedia(query)
      m.addEventListener('change', cb)
      return () => m.removeEventListener('change', cb)
    },
    () => matchMedia(query).matches,
  )
}
