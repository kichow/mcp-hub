import { afterEach, describe, expect, it, vi } from 'vitest'
import { getAuditSummary } from '../admin'

afterEach(() => vi.unstubAllGlobals())

describe('getAuditSummary', () => {
  it('GETs /audit/summary with from only when to is not given', async () => {
    const body = { total: 7, success: 3, rejected: 2, denied: 1, error: 1 }
    const fetchMock = vi.fn(() => Promise.resolve(new Response(JSON.stringify(body), { status: 200 })))
    vi.stubGlobal('fetch', fetchMock)
    const res = await getAuditSummary({ from: '2026-12-10T00:00:00.000Z' })
    expect(res).toEqual(body)
    const url = (fetchMock.mock.calls[0] as unknown as [string])[0]
    expect(url).toBe('/admin/api/audit/summary?from=2026-12-10T00%3A00%3A00.000Z')
  })
})
