import { FormEvent, StrictMode, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { api, hasToken, setToken } from './api'
import { Dashboard, History, Payments, Wallets } from './money-pages'
import { Events, Integrity, Journal, Processor, Reconciliation } from './ops-pages'
import { Lab } from './lab'
import { Err, useAction } from './ui'
import './styles.css'

export type Me = { id: string; username: string; role: string }

const staff = ['ADMIN', 'OPERATIONS', 'AUDITOR']
const everyone = [...staff, 'CUSTOMER', 'MERCHANT']
const pages = [
  { path: 'dashboard', title: 'Dashboard', roles: everyone, view: Dashboard },
  { path: 'wallets', title: 'Wallets', roles: [...staff, 'CUSTOMER'], view: Wallets },
  { path: 'payments', title: 'Payments', roles: everyone, view: Payments },
  { path: 'history', title: 'History', roles: ['CUSTOMER'], view: History },
  { path: 'journal', title: 'Ledger journal', roles: staff, view: Journal },
  { path: 'events', title: 'Events & outbox', roles: staff, view: Events },
  { path: 'processor', title: 'Processor sim', roles: staff, view: Processor },
  { path: 'reconciliation', title: 'Reconciliation', roles: staff, view: Reconciliation },
  { path: 'integrity', title: 'Integrity', roles: staff, view: Integrity },
  { path: 'lab', title: 'LedgerProof lab', roles: staff, view: Lab },
]

function Login({ done }: { done: () => void }) {
  const { busy, run, note } = useAction()
  function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const f = new FormData(e.currentTarget)
    run(async () => {
      const r = await api('/auth/login', { username: f.get('username'), password: f.get('password') })
      setToken(r.token)
      done()
    })
  }
  return (
    <div className="card login">
      <h1>LedgerFlow</h1>
      <p className="muted">Sandbox ledger. Synthetic accounts only; no real money.</p>
      <form onSubmit={submit}>
        <label>Username<input name="username" autoComplete="username" required /></label>
        <label>Password<input name="password" type="password" autoComplete="current-password" required /></label>
        <button disabled={busy}>Sign in</button>
      </form>
      {note}
    </div>
  )
}

function App() {
  const [signedIn, setSignedIn] = useState(hasToken())
  const [me, setMe] = useState<Me>()
  const [error, setError] = useState('')
  const [hash, setHash] = useState(location.hash)

  useEffect(() => {
    const onHash = () => setHash(location.hash)
    addEventListener('hashchange', onHash)
    return () => removeEventListener('hashchange', onHash)
  }, [])
  useEffect(() => {
    if (signedIn) api<Me>('/me').then(setMe).catch(e => setError(e.message))
  }, [signedIn])

  if (!signedIn) return <Login done={() => setSignedIn(true)} />
  if (!me) return <main><p className="muted">Loading…</p><Err text={error} /></main>

  const allowed = pages.filter(p => p.roles.includes(me.role))
  const page = allowed.find(p => `#${p.path}` === hash.split('/')[0]) ?? allowed[0]
  const View = page.view

  async function signOut() {
    await api('/auth/logout', undefined, undefined, 'POST').catch(() => {})
    setToken(null)
    location.hash = ''
    location.reload()
  }

  return (
    <>
      <div className="sandbox">SANDBOX — synthetic funds and a simulated processor. Not a bank or payment service.</div>
      <div className="layout">
        <nav aria-label="Main">
          <strong>LedgerFlow</strong>
          <span className="muted">{me.username} · {me.role}</span>
          {allowed.map(p => <a key={p.path} href={`#${p.path}`} className={p === page ? 'active' : ''}>{p.title}</a>)}
          <button className="ghost" onClick={signOut}>Sign out</button>
        </nav>
        <main><h1>{page.title}</h1><View me={me} /></main>
      </div>
    </>
  )
}

createRoot(document.getElementById('root')!).render(<StrictMode><App /></StrictMode>)
