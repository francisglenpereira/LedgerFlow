import { FormEvent, useState } from 'react'
import { api, mutate } from './api'
import type { Me } from './main'
import { formatPaise, rupeesToPaise } from './money'
import { Card, Err, Table, useAction, useLoad } from './ui'

const values = (e: FormEvent<HTMLFormElement>) => {
  e.preventDefault()
  return Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>
}

function paise(input: string) {
  const v = rupeesToPaise(input)
  if (!v) throw new Error('Enter a positive amount in rupees, up to 2 decimals')
  return v
}

const Amount = () => <label>Amount (₹)<input name="amount" inputMode="decimal" placeholder="10.00" required /></label>

function Pick({ name, label, role, exclude }: { name: string; label: string; role: string; exclude?: string }) {
  const { data } = useLoad<any[]>(() => api('/directory'))
  return (
    <label>{label}
      <select name={name} required>
        {data?.filter(u => u.role === role && u.id !== exclude).map(u => <option key={u.id} value={u.id}>{u.username}</option>)}
      </select>
    </label>
  )
}

const Stat = ({ label, value }: { label: string; value: unknown }) => (
  <div className="card stat"><span className="muted">{label}</span><b>{String(value)}</b></div>
)

export function Dashboard({ me }: { me: Me }) {
  const { data, error } = useLoad<any>(() => api('/dashboard'), [], 5000)
  return (
    <>
      <Err text={error} />
      <div className="grid">
        {data?.balances.map((b: any) => <Stat key={b.kind} label={b.kind.replace(/_/g, ' ').toLowerCase()} value={formatPaise(b.balanceMinor)} />)}
        {data?.system && <>
          <Stat label="Journals posted" value={data.system.journals} />
          <Stat label="Outbox backlog" value={data.system.outboxBacklog} />
          <Stat label="Dead letters" value={data.system.deadLetters} />
          <Stat label="Open discrepancies" value={data.system.openDiscrepancies} />
        </>}
      </div>
      <Card title={me.role === 'CUSTOMER' || me.role === 'MERCHANT' ? 'Your payments by status' : 'Payments by status'}>
        <Table rows={data?.payments} columns={['status', 'count', 'amountMinor']} />
      </Card>
    </>
  )
}

function WalletView({ id }: { id: string }) {
  const { data, error } = useLoad<any>(() => api(`/wallets/${id}`), [id], 4000)
  return (
    <>
      <Err text={error} />
      <div className="grid">
        <Stat label="Available" value={formatPaise(data?.availableMinor)} />
        <Stat label="Held for authorizations" value={formatPaise(data?.heldMinor)} />
        <Stat label="Total" value={formatPaise(data?.totalMinor)} />
      </div>
    </>
  )
}

export function Wallets({ me }: { me: Me }) {
  const action = useAction()
  const directory = useLoad<any[]>(() => api('/directory'))
  const [selected, setSelected] = useState('')
  const customers = directory.data?.filter(u => u.role === 'CUSTOMER') ?? []
  const id = me.role === 'CUSTOMER' ? me.id : selected || customers[0]?.id

  return (
    <>
      {me.role !== 'CUSTOMER' && (
        <label>Customer
          <select value={id ?? ''} onChange={e => setSelected(e.target.value)}>
            {customers.map(c => <option key={c.id} value={c.id}>{c.username}</option>)}
          </select>
        </label>
      )}
      {id ? <WalletView key={id} id={id} /> : <p className="muted">No customers yet.</p>}
      {(me.role === 'ADMIN' || me.role === 'OPERATIONS') && id && (
        <Card title="Add sandbox funds (balanced against sandbox cash)">
          <form onSubmit={e => { const v = values(e); action.run(() => mutate(`/wallets/${id}/fund`, { amountMinor: paise(v.amount) }), 'Funded') }}>
            <Amount /><button disabled={action.busy}>Fund wallet</button>
          </form>
          {action.note}
        </Card>
      )}
      {me.role === 'CUSTOMER' && (
        <Card title="Transfer to another customer">
          <form onSubmit={e => { const v = values(e); action.run(() => mutate('/wallets/transfers', { toCustomerId: v.to, amountMinor: paise(v.amount) }), 'Transferred') }}>
            <Pick name="to" label="Recipient" role="CUSTOMER" exclude={me.id} /><Amount />
            <button disabled={action.busy}>Transfer</button>
          </form>
          {action.note}
        </Card>
      )}
      {me.role === 'ADMIN' && (
        <Card title="Provision a synthetic account">
          <form onSubmit={e => { const v = values(e); action.run(async () => { await api('/admin/users', v); directory.reload() }, 'Created') }}>
            <label>Username<input name="username" required pattern="[a-z0-9_.\-]{3,40}" /></label>
            <label>Password (12+)<input name="password" type="password" minLength={12} autoComplete="new-password" required /></label>
            <label>Role<select name="role">{['CUSTOMER', 'MERCHANT', 'OPERATIONS', 'AUDITOR'].map(r => <option key={r}>{r}</option>)}</select></label>
            <button disabled={action.busy}>Create</button>
          </form>
        </Card>
      )}
    </>
  )
}

export function Payments({ me }: { me: Me }) {
  const action = useAction()
  const list = useLoad<any[]>(() => api('/payments?limit=100'), [], 3000)
  const [timeline, setTimeline] = useState<{ id: string; rows: any[] }>()
  const [refunding, setRefunding] = useState<any>()
  const isStaff = !['CUSTOMER', 'MERCHANT'].includes(me.role)
  const act = (fn: () => Promise<unknown>, done: string) => action.run(async () => { await fn(); list.reload() }, done)

  const buttons = (p: any) => {
    const open = p.status === 'CREATED' || p.status === 'AUTHORIZED'
    const button = (text: string, fn: () => Promise<unknown>) =>
      <button className="ghost" disabled={action.busy} onClick={() => act(fn, `${text} done`)}>{text}</button>
    return (
      <>
        {me.role === 'CUSTOMER' && p.status === 'CREATED' && button('Authorize', () => mutate(`/payments/${p.id}/authorize`))}
        {me.role === 'MERCHANT' && p.status === 'AUTHORIZED' && button('Capture', () => mutate(`/payments/${p.id}/capture`))}
        {!isStaff && open && button('Cancel', () => mutate(`/payments/${p.id}/cancel`))}
        {me.role === 'MERCHANT' && ['CAPTURED', 'PARTIALLY_REFUNDED'].includes(p.status) &&
          <button className="ghost" onClick={() => setRefunding(p)}>Refund</button>}
        {isStaff && <button className="ghost" onClick={() => api(`/timeline/${p.id}`).then(rows => setTimeline({ id: p.id, rows }))}>Timeline</button>}
      </>
    )
  }

  return (
    <>
      {me.role === 'CUSTOMER' && (
        <Card title="New payment">
          <form onSubmit={e => { const v = values(e); act(() => mutate('/payments', { merchantId: v.merchant, amountMinor: paise(v.amount), currency: 'INR' }), 'Payment created') }}>
            <Pick name="merchant" label="Merchant" role="MERCHANT" /><Amount />
            <button disabled={action.busy}>Create payment</button>
          </form>
        </Card>
      )}
      {action.note}<Err text={list.error} />
      {refunding && (
        <Card title={`Refund payment ${refunding.id.slice(0, 8)} (captured ${formatPaise(refunding.amountMinor)}, already refunded ${formatPaise(refunding.refundedMinor)})`}>
          <form onSubmit={e => {
            const v = values(e)
            act(async () => {
              await mutate(`/payments/${refunding.id}/refunds`, { amountMinor: paise(v.amount), reason: v.reason })
              setRefunding(undefined)
            }, 'Refund done')
          }}>
            <Amount />
            <label>Reason<input name="reason" maxLength={200} required /></label>
            <button disabled={action.busy}>Confirm refund</button>
            <button type="button" className="ghost" onClick={() => setRefunding(undefined)}>Close</button>
          </form>
        </Card>
      )}
      <Card title="Payments">
        <Table rows={list.data} columns={['id', 'amountMinor', 'refundedMinor', 'status', 'failureReason']} actions={buttons} />
      </Card>
      {timeline && (
        <Card title={`Timeline ${timeline.id.slice(0, 8)} (recorded rows in time order)`}>
          <Table rows={timeline.rows} columns={['at', 'stage', 'detail', 'correlationId']} />
        </Card>
      )}
    </>
  )
}

export function History({ me }: { me: Me }) {
  const { data, error } = useLoad<any[]>(() => api(`/wallets/${me.id}/history?limit=200`), [], 5000)
  return (
    <Card title="Your ledger entries">
      <Err text={error} />
      <Table rows={data} columns={['postedAt', 'type', 'account', 'direction', 'amountMinor', 'journalId']} />
    </Card>
  )
}
