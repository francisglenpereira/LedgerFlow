/** Money is integer paise carried as strings; BigInt only, never floating point. */
export function formatPaise(minor: string | number | bigint | undefined): string {
  if (minor === undefined || minor === null) return '—'
  let v = BigInt(minor)
  const sign = v < 0n ? '-' : ''
  if (v < 0n) v = -v
  return `${sign}₹${(v / 100n).toLocaleString('en-IN')}.${(v % 100n).toString().padStart(2, '0')}`
}

/** "12.5" -> "1250". Returns null for anything that is not a positive rupee amount with at most 2 decimals. */
export function rupeesToPaise(input: string): string | null {
  const m = /^(\d{1,10})(?:\.(\d{1,2}))?$/.exec(input.trim())
  if (!m) return null
  const v = BigInt(m[1]) * 100n + BigInt((m[2] ?? '').padEnd(2, '0'))
  return v > 0n ? v.toString() : null
}
