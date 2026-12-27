import type { TokenRow } from '../../../api/types'

export function tokenRow(over: Partial<TokenRow> = {}): TokenRow {
  return {
    id: 1, userName: '张三', tokenPrefix: 'hub_abcd', enabled: true, expiresAt: null,
    lastUsedAt: null, remark: null, createdAt: '2026-12-01T00:00:00Z', adminId: null, adminName: null,
    ...over,
  }
}
