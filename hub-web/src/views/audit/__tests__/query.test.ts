import { describe, expect, it } from 'vitest'
import { buildAuditQuery, isWriteRow, OUTCOME_LABELS, OUTCOME_TONES, startOfUtcDay, timeWindow, type AuditFilters } from '../query'

const empty: AuditFilters = { range: null, tokenId: null, datasourceCode: '', tool: '', outcome: '' }

describe('buildAuditQuery', () => {
  it('converts range to ISO UTC and drops empty filters', () => {
    // 测试环境时区为 Asia/Shanghai（UTC+8）
    const q = buildAuditQuery(
      { ...empty, range: [new Date(2026, 11, 9, 8, 0, 0), new Date(2026, 11, 10, 8, 30, 0)] },
      1, 50,
    )
    expect(q).toEqual({ from: '2026-12-09T00:00:00.000Z', to: '2026-12-10T00:30:00.000Z', page: 1, size: 50 })
    expect(Object.keys(q)).not.toContain('tokenId')
    expect(Object.keys(q)).not.toContain('tool')
  })

  it('includes non-empty filters', () => {
    const q = buildAuditQuery(
      { range: null, tokenId: 7, datasourceCode: 'order-db', tool: 'sql_query', outcome: 'REJECTED' }, 2, 20,
    )
    expect(q).toEqual({ tokenId: 7, datasourceCode: 'order-db', tool: 'sql_query', outcome: 'REJECTED', page: 2, size: 20 })
  })

  it('D2: a given time window overrides the range and drops a missing end', () => {
    const q = buildAuditQuery(
      { ...empty, range: [new Date(2026, 11, 9, 8, 0, 0), new Date(2026, 11, 10, 8, 30, 0)], tool: 'sql_query' },
      2, 50, { from: '2026-12-01T00:00:00.000Z' },
    )
    expect(q).toEqual({ from: '2026-12-01T00:00:00.000Z', tool: 'sql_query', page: 2, size: 50 })
  })

  it('D2: timeWindow sends only from for relative ranges', () => {
    const range: [Date, Date] = [new Date('2026-12-09T00:00:00Z'), new Date('2026-12-10T00:00:00Z')]
    expect(timeWindow(range, true)).toEqual({ from: '2026-12-09T00:00:00.000Z' })
    expect(timeWindow(range, false)).toEqual({ from: '2026-12-09T00:00:00.000Z', to: '2026-12-10T00:00:00.000Z' })
    expect(timeWindow(null, false)).toEqual({})
  })

  it('keeps paging values', () => {
    expect(buildAuditQuery(empty, 3, 100)).toEqual({ page: 3, size: 100 })
  })

  it('has labels for every outcome', () => {
    expect(OUTCOME_LABELS).toEqual({ SUCCESS: '成功', REJECTED: '护栏拒绝', DENIED: '无权限', ERROR: '出错' })
  })

  it('maps each outcome to a tag tone: ok, warn, denied, danger', () => {
    expect(OUTCOME_TONES).toEqual({ SUCCESS: 'ok', REJECTED: 'warn', DENIED: 'denied', ERROR: 'danger' })
  })
})

describe('startOfUtcDay', () => {
  // 测试环境时区为 Asia/Shanghai（UTC+8），本地零点与 UTC 零点不同，用来区分两者
  it('uses the UTC date just before UTC midnight, even though it is already the next day locally', () => {
    expect(startOfUtcDay(new Date('2026-12-09T23:59:59.999Z'))).toBe('2026-12-09T00:00:00.000Z')
  })

  it('moves to the new UTC day right after UTC midnight', () => {
    expect(startOfUtcDay(new Date('2026-12-10T00:00:00.000Z'))).toBe('2026-12-10T00:00:00.000Z')
    expect(startOfUtcDay(new Date('2026-12-10T00:00:01Z'))).toBe('2026-12-10T00:00:00.000Z')
  })

  it('ignores the local midnight', () => {
    // 本地 2026-12-10 00:30（UTC+8）仍是 UTC 的 12 月 9 日
    expect(startOfUtcDay(new Date(2026, 11, 10, 0, 30))).toBe('2026-12-09T00:00:00.000Z')
  })

  it('adds writeOnly only when on', () => {
    expect(buildAuditQuery({ ...empty, writeOnly: true }, 1, 50)).toEqual({ writeOnly: 'true', page: 1, size: 50 })
    expect(buildAuditQuery({ ...empty, writeOnly: false }, 1, 50)).toEqual({ page: 1, size: 50 })
  })

  it('isWriteRow: sql_execute or a write kind', () => {
    expect(isWriteRow({ tool: 'sql_execute', statementKind: null })).toBe(true)
    expect(isWriteRow({ tool: 'sql_query', statementKind: 'DELETE' })).toBe(true)
    expect(isWriteRow({ tool: 'sql_query', statementKind: 'SELECT' })).toBe(false)
    expect(isWriteRow({ tool: 'sql_query', statementKind: null })).toBe(false)
  })
})
