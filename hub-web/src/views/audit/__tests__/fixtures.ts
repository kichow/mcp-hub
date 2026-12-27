import type { AuditView } from '../../../api/types'

export function auditRow(over: Partial<AuditView> = {}): AuditView {
  return {
    id: 1, createdAt: '2026-12-09T02:03:04Z', tokenId: 1, userName: '张三', tool: 'sql_query',
    datasourceId: 1, datasourceCode: 'order-db', env: 'prod', statement: 'select 1',
    durationMs: 12, rowCount: 3, outcome: 'SUCCESS', rule: null, errorMessage: null, clientIp: '10.0.0.8',
    requestId: '5f0c2a9e-1b2c-4d3e-8f90-123456789abc',
    statementKind: 'SELECT', affectedRows: null, adminId: null, adminName: null,
    ...over,
  }
}
