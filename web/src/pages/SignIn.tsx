import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link, useLocation, useNavigate } from 'react-router'
import { BronzeVideo } from '../components/BronzeVideo'
import { Wordmark } from '../components/Wordmark'
import { ApiError, DEMO, signIn, signUp } from '../lib/api'
import { useSession } from '../lib/hooks'
import './signin.css'

type Mode = 'signin' | 'signup'

export function SignIn() {
  const session = useSession()
  const navigate = useNavigate()
  const location = useLocation()
  const state = (location.state ?? {}) as { from?: string; demo?: boolean }
  const destination = state.from && state.from !== '/signin' ? state.from : '/trade'
  const [mode, setMode] = useState<Mode>('signin')
  const [name, setName] = useState('')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState<'' | 'form' | 'demo'>('')
  const [error, setError] = useState('')
  const demoStarted = useRef(false)

  const go = () => {
    const nav = () => navigate(destination, { replace: true })
    if (document.startViewTransition) document.startViewTransition(nav)
    else nav()
  }

  const run = async (kind: 'form' | 'demo', action: () => Promise<void>) => {
    setBusy(kind)
    setError('')
    try {
      await action()
      go()
    } catch (e) {
      setError(e instanceof ApiError ? e.message : 'The exchange did not respond. Check that the services are running.')
      setBusy('')
    }
  }

  useEffect(() => {
    if (session && !busy) navigate(destination, { replace: true })
  }, [session, busy, destination, navigate])

  useEffect(() => {
    if (state.demo && !session && !demoStarted.current) {
      demoStarted.current = true
      run('demo', () => signIn(DEMO.email, DEMO.password))
    }
  })

  const submit = (e: FormEvent) => {
    e.preventDefault()
    run('form', () => (mode === 'signin' ? signIn(email.trim(), password) : signUp(name.trim(), email.trim(), password)))
  }

  return (
    <div className="signin">
      <div className="signin-side">
        <Link to="/" viewTransition className="signin-brand" aria-label="Bullvane home">
          <Wordmark />
        </Link>
        <div className="signin-card">
          <h1>{mode === 'signin' ? 'Welcome back' : 'Open an account'}</h1>
          <p className="signin-lede">
            {mode === 'signin'
              ? 'Sign in to trade, follow your portfolio and read your ledger.'
              : 'New accounts start with ₹10,00,000 of virtual cash.'}
          </p>

          <div className="segmented signin-tabs" role="group" aria-label="Sign in or create an account">
            <span className="thumb" style={{ width: 'calc(50% - 3px)', transform: mode === 'signup' ? 'translateX(100%)' : 'none' }} />
            <button type="button" aria-pressed={mode === 'signin'} onClick={() => setMode('signin')}>
              Sign in
            </button>
            <button type="button" aria-pressed={mode === 'signup'} onClick={() => setMode('signup')}>
              Create account
            </button>
          </div>

          <form onSubmit={submit} className="signin-form" key={mode}>
            {mode === 'signup' && (
              <label className="field">
                <span>Name</span>
                <input className="input" value={name} onChange={(e) => setName(e.target.value)} required maxLength={60} autoComplete="name" />
              </label>
            )}
            <label className="field">
              <span>Email</span>
              <input className="input" type="email" value={email} onChange={(e) => setEmail(e.target.value)} required autoComplete="email" />
            </label>
            <label className="field">
              <span>Password</span>
              <input
                className="input"
                type="password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                required
                minLength={mode === 'signup' ? 8 : undefined}
                autoComplete={mode === 'signin' ? 'current-password' : 'new-password'}
              />
              {mode === 'signup' && <small className="faint">At least 8 characters.</small>}
            </label>
            {error && (
              <p className="signin-error" role="alert">
                {error}
              </p>
            )}
            <button className="button" type="submit" disabled={!!busy}>
              {busy === 'form' ? (mode === 'signin' ? 'Signing in' : 'Creating your account') : mode === 'signin' ? 'Sign in' : 'Create account'}
            </button>
          </form>

          <div className="signin-or">
            <span>or</span>
          </div>
          <button type="button" className="button quiet signin-demo" disabled={!!busy} onClick={() => run('demo', () => signIn(DEMO.email, DEMO.password))}>
            {busy === 'demo' ? 'Opening the demo account' : 'Use the demo account'}
          </button>
        </div>
        <p className="signin-foot faint">Virtual money only. No real securities are bought or sold.</p>
      </div>
      <div className="signin-art" aria-hidden>
        <BronzeVideo name="leaf" className="signin-video" rate={0.55} />
        <img src="/media/statues-1400.webp" alt="" className="signin-statues" />
      </div>
    </div>
  )
}
