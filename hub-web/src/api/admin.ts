import { api } from './http'
import type {
  AdminAccount, AuditOutcome, AuditSummary, AuditView, ConnectorView, CreatedToken, DatasourceDetail, DatasourceRequest,
  DatasourceView, FeishuStart, GuardDefaults, Me, Page, PermissionSet, SubjectType, TestRequest, TestResult, TokenRequest, TokenRow,
} from './types'

export type AuditQuery = {
  from?: string
  to?: string
  requestId?: string
  maxId?: number
  tokenId?: number
  userName?: string
  datasourceCode?: string
  tool?: string
  outcome?: AuditOutcome
  writeOnly?: 'true'
  page: number
  size: number
}

export const login = (username: string, password: string) =>
  api<void>('POST', '/login', { body: { username, password } })
export const logout = () => api<void>('POST', '/logout')
export const me = () => api<Me>('GET', '/me')
// 修改当前管理员的密码；成功后服务端让该管理员的所有会话失效
export const changePassword = (currentPassword: string, newPassword: string) =>
  api<void>('POST', '/me/password', { body: { currentPassword, newPassword } })

// 飞书登录是否已配置，登录页据此决定是否显示二维码；免登录
export const feishuConfig = () => api<{ enabled: boolean }>('GET', '/auth/feishu/config')
// 取飞书授权地址（跳转用和二维码用各一个）；bind 需要已登录
export const feishuStart = (purpose: 'login' | 'bind') =>
  api<FeishuStart>('GET', '/auth/feishu/start', { query: { purpose } })
// 解除当前账号的飞书绑定，登录态不受影响
export const unbindFeishu = () => api<void>('POST', '/me/feishu/unbind')

export const listAdmins = () => api<AdminAccount[]>('GET', '/admins')
export const approveAdmin = (id: number) => api<void>('POST', `/admins/${id}/approve`)
export const rejectAdmin = (id: number) => api<void>('POST', `/admins/${id}/reject`)
export const setAdminEnabled = (id: number, enabled: boolean) =>
  api<void>('POST', `/admins/${id}/${enabled ? 'enable' : 'disable'}`)
export const setAdminRole = (id: number, role: 'ADMIN' | 'MEMBER') =>
  api<void>('PUT', `/admins/${id}/role`, { body: { role } })

export const listConnectors = () => api<ConnectorView[]>('GET', '/connectors')
export const listTools = () => api<string[]>('GET', '/tools')

export const listDatasources = (filter: { type?: string; env?: string; q?: string } = {}) =>
  api<DatasourceView[]>('GET', '/datasources', { query: filter })
// 数据源详情：比列表行多带上次修改人
export const getDatasourceDetail = (id: number) => api<DatasourceDetail>('GET', `/datasources/${id}`)
export const createDatasource = (req: DatasourceRequest) =>
  api<DatasourceView>('POST', '/datasources', { body: req })
export const updateDatasource = (id: number, req: DatasourceRequest) =>
  api<DatasourceView>('PUT', `/datasources/${id}`, { body: req })
export const setDatasourceEnabled = (id: number, enabled: boolean, version: number) =>
  api<void>('POST', `/datasources/${id}/${enabled ? 'enable' : 'disable'}`, { query: { version } })
export const testDatasource = (req: TestRequest) =>
  api<TestResult>('POST', '/datasources/test', { body: req })
// 平台护栏默认值，对话框里护栏项留空时显示
export const getGuardDefaults = () => api<GuardDefaults>('GET', '/guard/defaults')

export const listTokens = () => api<TokenRow[]>('GET', '/tokens')
export const createToken = (req: TokenRequest) => api<CreatedToken>('POST', '/tokens', { body: req })
export const updateToken = (id: number, req: TokenRequest) =>
  api<TokenRow>('PUT', `/tokens/${id}`, { body: req })
export const setTokenEnabled = (id: number, enabled: boolean, revision?: string) =>
  api<void>('POST', `/tokens/${id}/${enabled ? 'enable' : 'disable'}`, { query: { revision } })
// 令牌关联账号（adminId 为 null 表示取消关联）；关联后令牌自己的权限不再生效
export const setTokenAdmin = (tokenId: number, adminId: number | null, revision?: string) =>
  api<void>('PUT', `/tokens/${tokenId}/admin`, { body: { adminId, revision } })

// 账号或独立令牌的数据权限；PUT 整体替换，set.version 为读取时的版本号
export const getPermissions = (subjectType: SubjectType, subjectId: number) =>
  api<PermissionSet>('GET', '/permissions', { query: { subjectType, subjectId } })
export const putPermissions = (subjectType: SubjectType, subjectId: number, set: PermissionSet) =>
  api<void>('PUT', '/permissions', { query: { subjectType, subjectId }, body: set })
// 当前账号自己的权限，成员也能调用
export const getMyPermissions = () => api<PermissionSet>('GET', '/me/permissions')
// 从数据库读出的库名，仅管理员
export const getDatasourceSchemas = (id: number) => api<string[]>('GET', `/datasources/${id}/schemas`)

export const searchAudit = (query: AuditQuery) => api<Page<AuditView>>('GET', '/audit', { query })
export const getAudit = (id: number) => api<AuditView>('GET', `/audit/${id}`)
// 审计概况：from/to 与列表接口同一口径；to 不传时服务端取当前时间
export const getAuditSummary = (range: { from?: string; to?: string }) =>
  api<AuditSummary>('GET', '/audit/summary', { query: range })
