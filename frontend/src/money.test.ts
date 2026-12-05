import { describe, expect, it } from 'vitest'
import { formatPaise, rupeesToPaise } from './money'

describe('money', () => {
  it('keeps precision beyond Number.MAX_SAFE_INTEGER', () => {
    expect(formatPaise('900719925474099301')).toMatch(/\.01$/)
    expect(formatPaise('900719925474099301').replace(/[^0-9]/g, '')).toBe('900719925474099301')
  })
  it('formats small and negative values', () => {
    expect(formatPaise('5')).toBe('₹0.05')
    expect(formatPaise('-1250')).toBe('-₹12.50')
  })
  it('parses rupees exactly', () => {
    expect(rupeesToPaise('0.07')).toBe('7')
    expect(rupeesToPaise('12.5')).toBe('1250')
    for (const bad of ['0', '-1', '1.001', '1e3', '', 'abc']) expect(rupeesToPaise(bad)).toBeNull()
  })
})
