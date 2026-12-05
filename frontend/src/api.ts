let token = sessionStorage.getItem('token')

export const hasToken = () => token !== null

export function setToken(value: string | null) {
  token = value
  if (value) sessionStorage.setItem('token', value)
  else sessionStorage.removeItem('token')
}

export class ApiError extends Error {
  constructor(public status: number, message: string) { super(message) }
}

export async function api<T = any>(path: string, body?: unknown, key?: string, method?: string): Promise<T> {
  const headers: Record<string, string> = {}
  if (token) headers.Authorization = `Bearer ${token}`
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (key) headers['Idempotency-Key'] = key
  const res = await fetch(`/api${path}`, {
    method: method ?? (body !== undefined || key ? 'POST' : 'GET'),
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const text = await res.text()
  const data = text ? JSON.parse(text) : undefined
  if (res.status === 401 && token) {
    setToken(null)
    location.reload()
  }
  if (!res.ok) throw new ApiError(res.status, data?.detail ?? `Request failed (${res.status})`)
  return data as T
}

const keys = new Map<string, string>()

/**
 * Money-moving call. The idempotency key is reused until the server gives a definitive answer,
 * so retrying after a network error or timeout cannot move money twice.
 */
export async function mutate<T = any>(path: string, body?: unknown): Promise<T> {
  const intent = `${path}|${JSON.stringify(body ?? null)}`
  const key = keys.get(intent) ?? crypto.randomUUID()
  keys.set(intent, key)
  try {
    const result = await api<T>(path, body, key, 'POST')
    keys.delete(intent)
    return result
  } catch (e) {
    if (e instanceof ApiError && e.status < 500) keys.delete(intent)
    throw e
  }
}
