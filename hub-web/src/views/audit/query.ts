import type { AuditQuery } from '../../api/admin'
import type { AuditOutcome } from '../../api/types'
import { toIsoUtc } from '../../utils/time'

export type AuditFilters = {
  range: [Date, Date] | null
  requestId?: string
  tokenId: number | null
  datasourceCode: string
  tool: string
  outcome: AuditOutcome | ''
  // 只看写操作
  writeOnly?: boolean
}

export const OUTCOME_LABELS: Record<AuditOutcome, string> = {
  SUCCESS: '成功',
  REJECTED: '护栏拒绝',
  DENIED: '无权限',
  ERROR: '出错',
}

export type OutcomeTone = 'ok' | 'warn' | 'denied' | 'danger'

// 结果标签的色调，对应 OutcomeTag 的 is-* 类：成功绿、护栏拒绝琥珀、无权限紫、出错红
export const OUTCOME_TONES: Record<AuditOutcome, OutcomeTone> = {
  SUCCESS: 'ok',
  REJECTED: 'warn',
  DENIED: 'denied',
  ERROR: 'danger',
}

// 当天 0 点（UTC），页头「今天」概况的开始时间；与浏览器和服务端时区都无关
export function startOfUtcDay(now: Date): string {
  return new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate())).toISOString()
}

export type TimeWindow = { from?: string; to?: string }

// 查询时间窗口：相对时间段只发开始时间，结束时间由服务端取当前时间，不用浏览器的时钟
export function timeWindow(range: [Date, Date] | null, relative: boolean): TimeWindow {
  if (!range) return {}
  const w: TimeWindow = { from: toIsoUtc(range[0]) }
  if (!relative) w.to = toIsoUtc(range[1])
  return w
}

// 把筛选条件转成接口参数：时间转带 Z 的 ISO，空值不带；给了时间窗口时用它代替筛选里的时间范围
export function buildAuditQuery(f: AuditFilters, page: number, size: number, window?: TimeWindow): AuditQuery {
  const q: AuditQuery = { page, size }
  const w = window ?? timeWindow(f.range, false)
  if (w.from) q.from = w.from
  if (w.to) q.to = w.to
  const requestId = f.requestId?.trim()
  if (requestId) q.requestId = requestId
  if (f.tokenId !== null) q.tokenId = f.tokenId
  if (f.datasourceCode) q.datasourceCode = f.datasourceCode
  if (f.tool) q.tool = f.tool
  if (f.outcome) q.outcome = f.outcome
  if (f.writeOnly) q.writeOnly = 'true'
  return q
}

const WRITE_KINDS = ['INSERT', 'UPDATE', 'DELETE']

// 写操作：调用的是 sql_execute（被拒绝或回滚的也算），或语句类型是写类
export function isWriteRow(row: { tool: string; statementKind: string | null }): boolean {
  return row.tool === 'sql_execute' || (row.statementKind !== null && WRITE_KINDS.includes(row.statementKind))
}
