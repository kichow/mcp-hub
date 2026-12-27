import type { ConnectorView, DatasourceView } from '../../../api/types'

export const mysql: ConnectorView = {
  type: 'mysql',
  displayName: 'MySQL',
  toolGroup: 'sql',
  fields: [
    { key: 'host', label: '主机', type: 'STRING', required: true, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
    { key: 'port', label: '端口', type: 'INT', required: true, secret: false, defaultValue: '3306', options: null, hint: null, endpoint: true, exposed: false },
    { key: 'defaultSchema', label: '默认库', type: 'STRING', required: false, secret: false, defaultValue: null, options: null, hint: null, endpoint: false, exposed: true },
    { key: 'allowedSchemas', label: '允许的库', type: 'LIST', required: false, secret: false, defaultValue: null, options: null, hint: null, endpoint: false, exposed: true },
    { key: 'username', label: '用户名', type: 'STRING', required: true, secret: false, defaultValue: null, options: null, hint: '请使用只读数据库账号', endpoint: true, exposed: false },
    { key: 'password', label: '密码', type: 'STRING', required: true, secret: true, defaultValue: null, options: null, hint: null, endpoint: false, exposed: false },
  ],
  notice: null,
  guardOverrideKeys: ['defaultRows', 'maxRows', 'timeoutSeconds', 'precheck', 'fullScanThreshold', 'maxAffectedRows',
    'masking', 'extraMaskRules'],
}

// Nacos 的护栏只有超时生效
export const nacos: ConnectorView = {
  type: 'nacos',
  displayName: 'Nacos',
  toolGroup: 'nacos',
  fields: [
    { key: 'serverAddr', label: '服务地址', type: 'STRING', required: true, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
    { key: 'password', label: '密码', type: 'STRING', required: false, secret: true, defaultValue: null, options: null, hint: null, endpoint: false, exposed: false },
  ],
  notice: null,
  guardOverrideKeys: ['timeoutSeconds'],
}

export const loki: ConnectorView = {
  type: 'loki',
  displayName: 'Loki',
  toolGroup: 'loki',
  fields: [
    { key: 'baseUrl', label: '服务地址', type: 'STRING', required: true, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
    { key: 'tenantId', label: '租户 ID', type: 'STRING', required: false, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
    { key: 'username', label: 'Basic 用户名', type: 'STRING', required: false, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
    { key: 'password', label: '密码或令牌', type: 'STRING', required: false, secret: true, defaultValue: null, options: null, hint: null, endpoint: false, exposed: false },
    { key: 'maxRangeHours', label: '最大跨度（小时）', type: 'INT', required: false, secret: false, defaultValue: '24', options: null, hint: null, endpoint: false, exposed: true },
  ],
  notice: '授权范围是该数据源可读的全部日志和指标。',
  guardOverrideKeys: ['defaultRows', 'maxRows', 'timeoutSeconds', 'extraMaskRules'],
}

export const tempo: ConnectorView = {
  ...loki, type: 'tempo', displayName: 'Tempo', toolGroup: 'trace', notice: '只读查询全部链路。按租户隔离。',
}

export const skywalking: ConnectorView = {
  ...tempo, type: 'skywalking', displayName: 'SkyWalking', notice: '只读查询全部链路。按网关隔离。',
  fields: [
    ...tempo.fields.filter(f => f.key !== 'tenantId'),
    { key: 'timeZone', label: 'OAP 时区', type: 'STRING', required: false, secret: false, defaultValue: 'UTC',
      options: null, hint: null, endpoint: false, exposed: false },
  ],
}

export const xxljob: ConnectorView = {
  ...mysql, type: 'xxljob', displayName: 'XXL-JOB', toolGroup: 'xxljob', prefixTarget: 'appName',
  prefixRule: { allowed: '[a-zA-Z0-9._-]{1,64}', excluded: null, reservedNames: [], message: '执行器前缀格式错误' },
  fields: [
    ...mysql.fields.filter(f => ['host', 'port', 'username', 'password'].includes(f.key)),
    { key: 'database', label: '调度库名', type: 'STRING', required: false, secret: false, defaultValue: 'xxl_job',
      options: null, hint: null, endpoint: true, exposed: false },
    { key: 'timeZone', label: '调度日志时区', type: 'STRING', required: false, secret: false, defaultValue: 'Asia/Shanghai',
      options: null, hint: null, endpoint: false, exposed: false },
    { key: 'allowedAppNamePrefixes', label: '执行器前缀', type: 'LIST', required: false, secret: false, defaultValue: null,
      options: null, hint: null, endpoint: false, exposed: false },
  ],
  guardOverrideKeys: ['defaultRows', 'maxRows', 'timeoutSeconds', 'extraMaskRules'],
  notice: '只读查询调度中心的 MySQL 元数据库。',
}

export function view(over: Partial<DatasourceView> = {}): DatasourceView {
  return {
    id: 7, code: 'orders', name: '订单库', type: 'mysql', env: 'pre', remark: null,
    config: { host: 'db1', port: '3306', username: 'ro' },
    secretsSet: { password: true },
    guard: null, enabled: true, needsSecretReentry: false, loadError: null, version: 1,
    createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:00:00Z',
    ...over,
  }
}
