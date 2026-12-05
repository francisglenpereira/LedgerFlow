import { api } from './api'
import type { Me } from './main'
import { Badge, Card, Err, Table, useAction, useLoad } from './ui'

const canOperate = (me: Me) => me.role === 'ADMIN' || me.role === 'OPERATIONS'

export function Journal() {
  const { data, error } = useLoad<any[]>(() => api('/journals?limit=100'), [], 5000)
  return (
    <Card title="Journal entries (append-only; debits equal credits per journal)">
      <Err text={error} />
      <Table rows={data} columns={['postedAt', 'type', 'journalId', 'businessRef', 'account', 'owner', 'direction', 'amountMinor']} />
    </Card>
  )
}

export function Events({ me }: { me: Me }) {
  const action = useAction()
  const { data, error, reload } = useLoad<any>(() => api('/events'), [], 3000)
  return (
    <>
      <Err text={error} />{action.note}
      <Card title="Outbox (at-least-once delivery; consumers deduplicate)">
        <Table rows={data?.outbox} columns={['occurredAt', 'type', 'id', 'aggregateId', 'correlationId', 'status', 'attempts', 'lastError']}
          actions={canOperate(me) ? row => (
            <button className="ghost" disabled={action.busy}
              onClick={() => action.run(async () => { await api(`/events/${row.id}/replay`, undefined, undefined, 'POST'); reload() }, 'Re-queued')}>Replay</button>
          ) : undefined} />
      </Card>
      <Card title="Dead letters"><Table rows={data?.deadLetters} columns={['at', 'source', 'eventId', 'error']} /></Card>
    </>
  )
}

export function Processor({ me }: { me: Me }) {
  const action = useAction()
  const { data, error } = useLoad<any>(() => api('/processor'), [], 3000)
  const payments = useLoad<any[]>(() => api('/payments?limit=100'), [], 5000)
  const pending = payments.data?.filter(p => p.status === 'CREATED' || p.status === 'AUTHORIZED') ?? []
  return (
    <>
      <Err text={error} />
      {canOperate(me) && (
        <Card title="Choose how the simulator treats a payment (set before capture)">
          <form onSubmit={e => {
            e.preventDefault()
            const body = Object.fromEntries(new FormData(e.currentTarget))
            action.run(() => api('/processor/plans', body), 'Behaviour saved')
          }}>
            <label>Uncaptured payment<select name="paymentId" required>{pending.map(p => <option key={p.id} value={p.id}>{p.id.slice(0, 8)} · {p.status}</option>)}</select></label>
            <label>Behaviour<select name="behaviour">{data?.behaviours.map((b: string) => <option key={b}>{b}</option>)}</select></label>
            <button disabled={action.busy || !pending.length}>Save</button>
          </form>
          {action.note}
        </Card>
      )}
      <Card title="Our settlement view"><Table rows={data?.settlements} columns={['paymentId', 'amountMinor', 'status', 'attempts', 'lastError', 'updatedAt']} /></Card>
      <Card title="Simulated processor statement"><Table rows={data?.records} columns={['paymentId', 'amountMinor', 'status', 'at']} /></Card>
      <Card title="Callbacks sent"><Table rows={data?.callbacks} columns={['paymentId', 'status', 'attempts', 'deliveredAt', 'lastError', 'dead']} /></Card>
      <Card title="Signed webhooks received"><Table rows={data?.webhooks} columns={['receivedAt', 'paymentId', 'status', 'outcome', 'detail', 'duplicates']} /></Card>
    </>
  )
}

export function Reconciliation({ me }: { me: Me }) {
  const action = useAction()
  const { data, error, reload } = useLoad<any[]>(() => api('/reconciliation/discrepancies'))
  return (
    <>
      <Err text={error} />
      <Card title="Discrepancies" actions={canOperate(me) && (
        <button disabled={action.busy} onClick={() => action.run(async () => { await api('/reconciliation/runs', undefined, undefined, 'POST'); reload() }, 'Reconciliation run complete')}>Run reconciliation</button>
      )}>
        {action.note}
        <p className="muted">Reconciliation never edits financial records. A condition is marked resolved only when a later run no longer observes it.</p>
        <Table rows={data} columns={['severity', 'type', 'subjectId', 'status', 'evidence', 'nextAction', 'note']}
          actions={canOperate(me) ? row => row.status === 'OPEN' && (
            <button className="ghost" onClick={() => {
              const note = prompt('Investigation note')
              if (note) action.run(async () => { await api(`/reconciliation/discrepancies/${row.id}/acknowledge`, { note }); reload() }, 'Acknowledged')
            }}>Acknowledge</button>
          ) : undefined} />
      </Card>
    </>
  )
}

export function Integrity() {
  const { data, error, reload } = useLoad<any>(() => api('/verification'))
  return (
    <Card title="Independent integrity verification" actions={<button onClick={reload}>Verify now</button>}>
      <Err text={error} />
      {data && <p>Overall: <Badge value={data.status} /> <span className="muted">read-only SQL over one database snapshot</span></p>}
      <Table rows={data?.checks.map((c: any) => ({ check: c.name, status: c.violations ? 'FAIL' : 'PASS', violations: c.violations, sample: c.sample.join(', ') }))}
        columns={['check', 'status', 'violations', 'sample']} />
    </Card>
  )
}
