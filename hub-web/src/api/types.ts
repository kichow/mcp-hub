export type EnvCode = 'dev' | 'test' | 'pre' | 'prod'
export type FieldType = 'STRING' | 'INT' | 'BOOLEAN' | 'LIST' | 'SELECT'

export interface FieldSpec {
  key: string
  label: string
  type: FieldType
  required: boolean
  secret: boolean
  defaultValue: string | null
  options: string[] | null
  hint: string | null
  endpoint: boolean
  exposed: boolean
}

export interface ConnectorView {
  type: string
  displayName: string
  toolGroup: string
  supportsWrite?: boolean
  schemaCaseSensitive?: boolean
  fields: FieldSpec[]
  notice: string | null
  // 对该连接器生效的护栏覆盖项（GuardOverrides 的键名）
  guardOverrideKeys: string[]
  // 前缀作用于 Redis key、Nacos dataId、Kafka/RocketMQ topic 或 XXL-JOB appName，其余为 null
  prefixTarget?: string | null
  // 由连接器声明，allowed 匹配整段，excluded 忽略大小写查找禁用片段。
  prefixRule?: {
    allowed: string
    excluded: string | null
    reservedNames: string[]
    message: string
  } | null
}

export interface MaskRule {
  columnPattern: string
  strategy: 'PHONE' | 'ID_CARD' | 'EMAIL' | 'FULL'
}

export interface GuardOverrides {
  defaultRows: number | null
  maxRows: number | null
  timeoutSeconds: number | null
  precheck: 'OFF' | 'WARN' | 'REJECT' | null
  fullScanThreshold: number | null
  masking: boolean | null
  extraMaskRules: MaskRule[] | null
  // 一条写语句最多影响的行数，超过时回滚
  maxAffectedRows: number | null
}

// GET /guard/defaults：平台护栏默认值，键名是 GuardDefaults 的，与 GuardOverrides 不完全一致
export interface GuardDefaults {
  defaultRows: number
  maxRows: number
  sqlTimeoutSeconds: number
  redisTimeoutSeconds: number
  fullScanThreshold: number
  maxElements: number
  maxValueChars: number
  maxResultBytes: number
  maxAffectedRows: number
}

export interface DatasourceView {
  id: number
  code: string
  name: string
  type: string
  env: EnvCode
  remark: string | null
  config: Record<string, string>
  secretsSet: Record<string, boolean>
  guard: GuardOverrides | null
  enabled: boolean
  needsSecretReentry: boolean
  // 库里这一行的配置读不出来时的原因（如 JSON 损坏），正常为 null；不为空时数据源不可用，重新填写全部字段并保存即可修复
  loadError: string | null
  version: number
  createdAt: string
  updatedAt: string
}

// GET /datasources/{id} 的返回：比列表行多一个上次修改人，没有操作记录时为 null
export interface DatasourceDetail extends DatasourceView {
  updatedBy: string | null
}

export interface DatasourceRequest {
  code: string
  name: string
  type: string
  env: EnvCode
  remark: string | null
  config: Record<string, string>
  secrets: Record<string, string>
  // 编辑时明确移除的可选凭据。省略时保留已有凭据。
  clearSecrets?: string[]
  guard: GuardOverrides | null
  // 编辑时带上读取时的版本号，用于乐观锁；新建不带
  version?: number
}

export interface TestRequest {
  id?: number | null
  type: string
  env: EnvCode
  config: Record<string, string>
  secrets: Record<string, string>
  clearSecrets?: string[]
  guard: GuardOverrides | null
}

export interface TestResult {
  ok: boolean
  message: string
  elapsedMs: number
  // 测试连接返回的提醒（如 MySQL 账号有写权限），没有时为空数组；旧后端不带这个键
  warnings?: string[]
}

export interface TokenRow {
  id: number
  // 服务端生成的版本标识。编辑、关联和启停时原样传回，旧版列表不带。
  revision?: string
  userName: string
  tokenPrefix: string
  enabled: boolean
  expiresAt: string | null
  lastUsedAt: string | null
  remark: string | null
  createdAt: string
  // 列表接口每行带已授权的数据源个数；发放、编辑接口返回的行没有这个字段
  grantCount?: number
  // 关联的后台账号：关联后权限来自账号；独立令牌为 null。列表接口带显示名，发放、编辑接口返回的行没有 adminName
  adminId: number | null
  adminName?: string | null
  // 列表返回关联账号是否可用。独立令牌为 null，旧版接口没有这个字段。
  adminActive?: boolean | null
}

export interface TokenRequest {
  userName: string
  revision?: string
  expiresAt?: string | null
  remark?: string | null
  // 只在管理员创建令牌时生效：关联的账号，不传为独立令牌；成员创建时服务端忽略
  adminId?: number | null
}

export interface CreatedToken {
  token: TokenRow
  rawToken: string
  clientConfig: Record<string, unknown>
}

// Redis、Nacos、Kafka、RocketMQ 在 readSchemas 存前缀，日志、指标和链路按整个数据源授权。
export interface Permission {
  datasourceId: number
  // 新增或扩大写权限时，带上打开授权页时看到的数据源版本。
  datasourceVersion?: number
  // 允许的语句，大写关键字
  statements: string[]
  // 可查的库，为空表示数据源允许的全部库
  readSchemas: string[]
  // 可改的库，含写类语句时必须非空，否则必须为空
  writeSchemas: string[]
  allowUnconditional: boolean
  // 是否可查系统库；数据源开启了「允许查询系统库」才生效，缺省为 false
  readSystemSchemas?: boolean
}

// 主体（账号或独立令牌）的全部权限；保存时带回读取时的 version
export interface PermissionSet {
  version: number
  items: Permission[]
}

export type SubjectType = 'ADMIN' | 'TOKEN'

export type AuditOutcome = 'SUCCESS' | 'REJECTED' | 'DENIED' | 'ERROR'

export interface AuditView {
  id: number
  createdAt: string
  tokenId: number | null
  userName: string | null
  tool: string
  datasourceId: number | null
  datasourceCode: string | null
  env: string | null
  statement: string | null
  durationMs: number | null
  rowCount: number | null
  outcome: AuditOutcome
  rule: string | null
  errorMessage: string | null
  clientIp: string | null
  // 请求编号，与调用方看到的「请求编号 …」一致；升级前的旧记录为 null
  requestId: string | null
  // 语句类型（大写关键字）；旧记录或无语句时为 null
  statementKind: string | null
  // 影响行数，只有写操作有值
  affectedRows: number | null
  // 调用时令牌关联的账号；独立令牌为 null
  adminId: number | null
  adminName: string | null
}

// 审计概况：时间范围内的调用总数和四种结果各自的条数
export interface AuditSummary {
  total: number
  success: number
  rejected: number
  denied: number
  error: number
}

export interface Page<T> {
  items: T[]
  total: number
  page: number
  size: number
}

export interface Me {
  id: number
  username: string
  displayName: string
  role: 'ADMIN' | 'MEMBER'
  // 账号是否设置了密码；仅用飞书登录的账号没有
  hasPassword: boolean
  feishuBound: boolean
  avatar: string | null
  // 本次会话的签发时间与到期时间，ISO-8601 UTC
  loginAt: string
  sessionExpiresAt: string
}

// 发起飞书授权的结果：两个地址的 state 和 PKCE challenge 相同
export interface FeishuStart {
  // 整页跳转用的授权地址（新版），「在飞书页面登录」和「绑定飞书」用它
  authorizeUrl: string
  // 二维码用的授权地址（旧版），飞书二维码 SDK 只接受旧版
  qrAuthorizeUrl: string
}

// 管理员页的一行；status 为账号审批状态
export interface AdminAccount {
  id: number
  displayName: string
  // 飞书 union_id 的后 8 位，没有绑定飞书时为 null；姓名和头像本人可改，靠它分辨是谁
  feishuId: string | null
  role: 'ADMIN' | 'MEMBER'
  status: 'PENDING' | 'ACTIVE' | 'REJECTED' | 'DISABLED'
  hasPassword: boolean
  feishuBound: boolean
  avatar: string | null
  appliedAt: string | null
}
