import { ReactNode, useCallback, useEffect, useState } from 'react'
import { formatPaise } from './money'

/** Loads data from the backend, optionally polling. Nothing shown on screen is hardcoded status. */
export function useLoad<T>(load: () => Promise<T>, deps: unknown[] = [], pollMs = 0) {
  const [data, setData] = useState<T>()
  const [error, setError] = useState('')
  const reload = useCallback(() => {
    load().then(d => { setData(d); setError('') }).catch(e => setError(e.message))
    // The caller states when to reload through `deps`; `load` is a fresh closure on every render.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps)
  useEffect(() => {
    reload()
    if (!pollMs) return
    const id = setInterval(reload, pollMs)
    return () => clearInterval(id)
  }, [reload, pollMs])
  return { data, error, reload }
}

export function useAction() {
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState<{ ok: boolean; text: string }>()
  async function run(action: () => Promise<unknown>, success = 'Done') {
    setBusy(true)
    setMessage(undefined)
    try {
      await action()
      setMessage({ ok: true, text: success })
    } catch (e) {
      setMessage({ ok: false, text: (e as Error).message })
    } finally {
      setBusy(false)
    }
  }
  const note = message && <p role="status" className={message.ok ? 'note ok' : 'note bad'}>{message.text}</p>
  return { busy, run, note }
}

export const Card = ({ title, children, actions }: { title: string; children: ReactNode; actions?: ReactNode }) => (
  <section className="card"><header><h2>{title}</h2>{actions}</header>{children}</section>
)

const good = ['PASS', 'SETTLED', 'CAPTURED', 'CONSUMED', 'APPLIED', 'RESOLVED', 'AUTHORIZED']
const bad = ['FAIL', 'DEAD', 'DECLINED', 'FAILED', 'REJECTED', 'CRITICAL', 'HIGH', 'OPEN']

export const Badge = ({ value }: { value: string }) => (
  <span className={`badge ${good.includes(value) ? 'ok' : bad.includes(value) ? 'bad' : ''}`}>{value}</span>
)

const badgeColumns = ['status', 'outcome', 'severity']

function cell(column: string, value: unknown): ReactNode {
  if (value === null || value === undefined) return '—'
  if (column.endsWith('Minor')) return formatPaise(value as string)
  if (badgeColumns.includes(column)) return <Badge value={String(value)} />
  const text = String(value)
  if (/^[0-9a-f]{8}-[0-9a-f-]{27}$/.test(text)) return <code title={text}>{text.slice(0, 8)}</code>
  if (/^\d{4}-\d\d-\d\d[ T]\d\d:/.test(text)) return new Date(text.replace(' ', 'T').replace(/\+(\d\d)$/, '+$1:00')).toLocaleTimeString()
  return text
}

export function Table({ rows, columns, actions }: {
  rows?: any[]; columns: string[]; actions?: (row: any) => ReactNode
}) {
  if (!rows) return <p className="muted">Loading…</p>
  if (!rows.length) return <p className="muted">Nothing here yet.</p>
  const label = (c: string) => c.replace(/Minor$/, '').replace(/([A-Z])/g, ' $1').toLowerCase()
  return (
    <div className="scroll">
      <table>
        <thead><tr>{columns.map(c => <th key={c}>{label(c)}</th>)}{actions && <th />}</tr></thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={row.id ?? i}>
              {columns.map(c => <td key={c}>{cell(c, row[c])}</td>)}
              {actions && <td className="actions">{actions(row)}</td>}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export const Err = ({ text }: { text: string }) => (text ? <p className="note bad" role="alert">{text}</p> : null)
