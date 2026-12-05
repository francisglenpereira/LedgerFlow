// Full payment lifecycle load. Run ONLY against lab mode (disposable database).
import http from 'k6/http'
import { check, fail } from 'k6'

const BASE = __ENV.BASE || 'http://host.docker.internal:8090'
export const options = {
  scenarios: { lifecycle: { executor: 'constant-vus', vus: Number(__ENV.VUS || 10), duration: __ENV.DURATION || '60s' } },
  thresholds: { checks: ['rate>0.99'] },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
}

function post(path, body, token, key) {
  const headers = { 'Content-Type': 'application/json' }
  if (token) headers.Authorization = `Bearer ${token}`
  if (key) headers['Idempotency-Key'] = key
  return http.post(`${BASE}${path}`, body ? JSON.stringify(body) : null, { headers, tags: { name: path.replace(/[0-9a-f-]{36}/g, ':id') } })
}
const login = (username, password) => post('/api/auth/login', { username, password }).json()

export function setup() {
  if (!post('/api/auth/login', { username: 'admin', password: __ENV.ADMIN_PASSWORD }).json('token')) fail('admin login failed')
  const admin = login('admin', __ENV.ADMIN_PASSWORD).token
  const run = Date.now().toString(36)
  const pass = `k6-${run}-password`
  const make = (name, role) => {
    post('/api/admin/users', { username: name, password: pass, role }, admin)
    return login(name, pass)
  }
  const merchant = make(`k6-shop-${run}`, 'MERCHANT')
  const customers = []
  for (let i = 0; i < Number(__ENV.VUS || 10); i++) {
    const c = make(`k6-c${i}-${run}`, 'CUSTOMER')
    post(`/api/wallets/${c.userId}/fund`, { amountMinor: 1000000000 }, admin, `fund-${run}-${i}`)
    customers.push(c.token)
  }
  return { merchant, customers, run, admin }
}

export default function (d) {
  const token = d.customers[(__VU - 1) % d.customers.length]
  const key = `${d.run}-${__VU}-${__ITER}`
  const created = post('/api/payments', { merchantId: d.merchant.userId, amountMinor: 100, currency: 'INR' }, token, key)
  if (!check(created, { created: r => r.status === 201 })) return
  const id = created.json('id')
  check(post(`/api/payments/${id}/authorize`, null, token, key), { authorized: r => r.status === 200 })
  check(post(`/api/payments/${id}/capture`, null, d.merchant.token, key), { captured: r => r.status === 200 })
}

export function teardown(d) {
  const r = http.get(`${BASE}/api/verification`, { headers: { Authorization: `Bearer ${d.admin}` } })
  check(r, { 'ledger verification PASS': x => x.json('status') === 'PASS' })
}
