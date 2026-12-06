import { useState } from 'react'
import { api } from './api'
import type { Me } from './main'
import { formatPaise } from './money'
import { Badge, Card, Err, Table, useAction, useLoad } from './ui'

function download(name: string, text: string, type: string) {
  const a = document.createElement('a')
  a.href = URL.createObjectURL(new Blob([text], { type }))
  a.download = name
  a.click()
  URL.revokeObjectURL(a.href)
}

function markdown(e: any) {
  const r = e.report
  return [
    `# LedgerProof evidence: ${r.title}`, '',
    `- Status: **${r.status}**`, `- Run: ${r.runId}`, `- Scenario: ${r.scenario} (${r.faultType})`,
    `- Injected: ${r.faultInjected}`, `- Started: ${r.startedAt}  Finished: ${r.finishedAt}`,
    `- Application ${r.environment.applicationVersion}, commit ${r.environment.gitCommit}, Java ${r.environment.java}`,
    `- Checksum: ${e.checksum} (detects accidental change only)`, '',
    '## Expected vs observed', '', '| Check | Expected | Observed | Passed |', '|---|---|---|---|',
    ...r.expectations.map((x: any) => `| ${x.check} | ${x.expected} | ${x.observed} | ${x.passed} |`), '',
    `## Integrity verification: ${r.verification.status}`, '',
    ...r.verification.checks.map((c: any) => `- ${c.name}: ${c.violations} violations`), '',
    '## Reconciliation findings', '', ...(r.reconciliationFindings.length
      ? r.reconciliationFindings.map((f: any) => `- ${f.severity} ${f.type}: ${f.evidence}`) : ['- none']), '',
    '## Limitations', '', ...r.limitations.map((l: string) => `- ${l}`), '',
  ].join('\n')
}

function Evidence({ evidence }: { evidence: any }) {
  const r = evidence.report
  return (
    <Card title={`Evidence: ${r.title}`} actions={<span>
      <button className="ghost" onClick={() => download(`ledgerproof-${r.runId}.json`, JSON.stringify(evidence, null, 2), 'application/json')}>JSON</button>{' '}
      <button className="ghost" onClick={() => download(`ledgerproof-${r.runId}.md`, markdown(evidence), 'text/markdown')}>Markdown</button>{' '}
      <button className="ghost" onClick={() => print()}>Print / PDF</button>
    </span>}>
      <p><Badge value={r.status} /> {r.faultType} — {r.faultInjected}</p>
      <p className="muted">Run {r.runId} · checksum {evidence.checksum.slice(0, 16)}… {evidence.checksumMatches ? 'matches stored report' : 'DOES NOT MATCH'}</p>
      <h3>Expected vs observed</h3>
      <Table rows={r.expectations.map((x: any) => ({ ...x, status: x.passed ? 'PASS' : 'FAIL' }))} columns={['check', 'expected', 'observed', 'status']} />
      <h3>Balances before and after</h3>
      <Table rows={Object.keys(r.before).map(k => ({ account: k.replace('Minor', ''), before: formatPaise(r.before[k]), after: formatPaise(r.after[k]) }))}
        columns={['account', 'before', 'after']} />
      {Object.entries(r.timelines).map(([id, rows]) => (
        <div key={id}><h3>Timeline of payment {id.slice(0, 8)}</h3><Table rows={rows as any[]} columns={['at', 'stage', 'detail']} /></div>
      ))}
      <h3>Steps</h3>
      <ul>{r.steps.map((s: string) => <li key={s}><code>{s}</code></li>)}</ul>
      <h3>Independent verification: <Badge value={r.verification.status} /></h3>
      <Table rows={r.verification.checks} columns={['name', 'violations']} />
      <h3>Reconciliation findings for this run</h3>
      <Table rows={r.reconciliationFindings} columns={['severity', 'type', 'evidence', 'nextAction']} />
      <h3>Limitations</h3>
      <ul>{r.limitations.map((l: string) => <li key={l}>{l}</li>)}</ul>
    </Card>
  )
}

export function Lab({ me }: { me: Me }) {
  const action = useAction()
  const catalogue = useLoad<any>(() => api('/lab/scenarios'))
  const runs = useLoad<any[]>(() => api('/lab/runs'))
  const [evidence, setEvidence] = useState<any>()
  const open = async (id: string) => setEvidence(await api(`/lab/runs/${id}`))
  const enabled = catalogue.data?.enabled && me.role !== 'AUDITOR'

  const start = (id: string) => {
    setEvidence(undefined)
    action.run(async () => {
      const report = await api(`/lab/scenarios/${id}/run`, undefined, undefined, 'POST')
      await open(report.runId)
      runs.reload()
    }, 'Experiment finished; see evidence below')
  }

  return (
    <>
      <Err text={catalogue.error} />
      {catalogue.data && !catalogue.data.enabled && (
        <p className="note bad">Experiments are disabled against this database. Start the disposable lab with <code>.\run.ps1 -Mode lab</code>.</p>
      )}
      <div className="grid no-print">
        {catalogue.data?.scenarios.map((s: any) => (
          <div className="card" key={s.id}>
            <h2>{s.title}</h2>
            <p>{s.injects}</p>
            <p className="muted">{s.faultType}{s.needsEvents ? ' · needs Kafka' : ''}</p>
            <button disabled={!enabled || action.busy} onClick={() => start(s.id)}>Run experiment</button>
          </div>
        ))}
      </div>
      {action.busy && <p role="status" className="muted">Running against the real backend…</p>}
      {action.note}
      {evidence && <Evidence evidence={evidence} />}
      <div className="no-print"><Card title="Previous runs">
        <Table rows={runs.data} columns={['createdAt', 'scenario', 'status', 'id']}
          actions={row => <button className="ghost" onClick={() => open(row.id)}>Open</button>} />
      </Card></div>
    </>
  )
}
