import { describe, expect, it } from 'vitest'
import { buildRequest, emptyForm, endpointChanged, formFromView, secretRequired } from '../form'
import { loki, mysql, nacos, skywalking, tempo, view, xxljob } from './fixtures'

const passwordField = mysql.fields.find((f) => f.key === 'password')!

describe('form', () => {
  it('emptyForm fills defaults', () => {
    const f = emptyForm(mysql)
    expect(f.values.port).toBe('3306')
    expect(f.values.host).toBe('')
    expect(f.type).toBe('mysql')
  })

  it('buildRequest splits config and secrets and trims', () => {
    const f = emptyForm(mysql)
    Object.assign(f, { code: ' orders ', name: ' 订单 ', env: 'pre' })
    Object.assign(f.values, { host: ' db ', username: 'ro', password: 'p' })
    const r = buildRequest(f, mysql)
    expect(r.code).toBe('orders')
    expect(r.config.host).toBe('db')
    expect(r.secrets.password).toBe('p')
    expect(r.config.password).toBeUndefined()
    expect(r.remark).toBeNull()
  })

  it('keeps Unicode spaces that the server treats as part of a schema name', () => {
    const config = { defaultSchema: '\u3000shop', allowedSchemas: '\u3000shop,shop\u00a0' }
    const form = formFromView(view({ config }), mysql)
    form.remark = '仅修改备注'
    expect(buildRequest(form, mysql).config).toMatchObject(config)
  })

  it('keeps Loki credentials separate and binds them to the gateway, tenant and login', () => {
    const f = emptyForm(loki)
    Object.assign(f.values, { baseUrl: ' https://logs/gw ', tenantId: 'billing', password: 'fixture-token' })
    const { config, secrets } = buildRequest(f, loki)
    expect(config).toEqual({ baseUrl: 'https://logs/gw', tenantId: 'billing', maxRangeHours: '24' })
    expect(secrets).toEqual({ password: 'fixture-token' })
    const stored = view({ type: 'loki', config })
    const password = loki.fields.find(field => field.secret)!
    for (const key of ['baseUrl', 'tenantId', 'username']) {
      const edit = formFromView(stored, loki)
      expect(buildRequest(edit, loki).secrets).toEqual({})
      edit.values.maxRangeHours = '8'
      expect(endpointChanged(edit, stored, loki)).toBe(false)
      edit.values[key] = 'changed'
      expect(secretRequired(password, stored, endpointChanged(edit, stored, loki))).toBe(true)
    }
  })

  it('buildRequest sends secrets exactly as typed', () => {
    const f = emptyForm(mysql)
    Object.assign(f.values, { host: 'db', username: 'ro', password: ' p ' })
    expect(buildRequest(f, mysql).secrets).toEqual({ password: ' p ' })
  })

  it('buildRequest omits blank secrets and blank config', () => {
    const f = emptyForm(mysql)
    Object.assign(f.values, { host: 'db', username: 'ro', password: '', defaultSchema: '' })
    const r = buildRequest(f, mysql)
    expect(r.secrets).toEqual({})
    expect('defaultSchema' in r.config).toBe(false)
  })

  it('buildRequest sends only set guard fields', () => {
    const f = emptyForm(mysql)
    expect(buildRequest(f, mysql).guard).toBeNull()
    f.guard.maxRows = 500
    expect(buildRequest(f, mysql).guard).toEqual({ maxRows: 500 })
    f.guard.extraMaskRules = [{ columnPattern: 'phone', strategy: 'PHONE' }]
    expect(buildRequest(f, mysql).guard).toEqual({
      maxRows: 500, extraMaskRules: [{ columnPattern: 'phone', strategy: 'PHONE' }],
    })
  })

  it.each([loki, { ...loki, type: 'prometheus' }, tempo, skywalking, xxljob])(
    'keeps the exact patterns and their order when editing a $type remark', (connector) => {
      const extraMaskRules = [
        { columnPattern: ' ^businessRef$|invoice ', strategy: 'FULL' as const },
        { columnPattern: ' ', strategy: 'PHONE' as const },
        { columnPattern: '^businessRef$', strategy: 'FULL' as const },
      ]
      for (const masking of [null, false, true]) {
        const stored = view({ type: connector.type, guard: { defaultRows: null, maxRows: null, timeoutSeconds: null,
          precheck: null, fullScanThreshold: null, maxAffectedRows: null, masking, extraMaskRules } })
        const edit = formFromView(stored, connector)
        edit.remark = '只改备注'
        expect(buildRequest(edit, connector).guard).toEqual(
          masking === null ? { extraMaskRules } : { masking, extraMaskRules })
        edit.guard.extraMaskRules[0]!.columnPattern = 'other'
        expect(extraMaskRules[0]!.columnPattern).toBe(' ^businessRef$|invoice ')
      }
    })

  it('does not carry a disabled SQL masking switch into a new Loki datasource', () => {
    const f = emptyForm(mysql)
    f.guard.masking = false
    expect(buildRequest(f, loki).guard).toBeNull()
  })

  it('buildRequest drops guard fields the connector does not declare', () => {
    // 换成 Nacos 后，之前填过的 SQL 护栏项不再提交，只留超时
    const f = emptyForm(mysql)
    f.guard.maxRows = 500
    f.guard.masking = false
    f.guard.extraMaskRules = [{ columnPattern: 'phone', strategy: 'PHONE' }]
    f.guard.timeoutSeconds = 3
    expect(buildRequest(f, nacos).guard).toEqual({ timeoutSeconds: 3 })
    f.guard.timeoutSeconds = null
    expect(buildRequest(f, nacos).guard).toBeNull()
  })

  it('buildRequest sends the max affected rows and formFromView reads it back', () => {
    const f = emptyForm(mysql)
    f.guard.maxAffectedRows = 50
    expect(buildRequest(f, mysql).guard).toEqual({ maxAffectedRows: 50 })
    // 连接器没声明这一项（如达梦）时不提交
    expect(buildRequest(f, { ...mysql, guardOverrideKeys: ['maxRows'] }).guard).toBeNull()
    const g = formFromView(view({ guard: { defaultRows: null, maxRows: null, timeoutSeconds: null, precheck: null,
      fullScanThreshold: null, masking: null, extraMaskRules: null, maxAffectedRows: 20 } }), mysql).guard
    expect(g.maxAffectedRows).toBe(20)
  })

  it('formFromView never carries secrets', () => {
    const f = formFromView(view(), mysql)
    expect(f.values.password).toBe('')
    expect(f.values.host).toBe('db1')
    expect(f.code).toBe('orders')
  })

  it('emits explicit clear instructions only for optional secret fields and omits conflicting drafts', () => {
    const f = formFromView(view({ type: 'loki', config: { baseUrl: 'https://logs' } }), loki)
    expect(buildRequest(f, loki)).not.toHaveProperty('clearSecrets')
    f.values.password = 'typed-before-clear'
    f.clearSecrets = ['password', 'baseUrl', 'unknown', 'password']
    const req = buildRequest(f, loki)
    expect(req.clearSecrets).toEqual(['password'])
    expect(req.secrets).toEqual({})
    expect(req.config.baseUrl).toBe('https://logs')
    expect(buildRequest(f, mysql)).not.toHaveProperty('clearSecrets')
    expect(emptyForm(loki).clearSecrets).toEqual([])
  })

  it('secretRequired is true on edit only when re-entry is needed', () => {
    // D3：密文解不开时服务端给出的 secretsSet 全为 false，此时每个密文字段都必填
    expect(secretRequired(passwordField, view({ needsSecretReentry: true, secretsSet: { password: false } }))).toBe(true)
    expect(secretRequired(passwordField, view({ needsSecretReentry: true, secretsSet: {} }))).toBe(true)
    expect(secretRequired(passwordField, view({ needsSecretReentry: false }))).toBe(false)
    expect(secretRequired(passwordField, null)).toBe(true)
  })

  it('D3: re-entry makes optional secret fields required too', () => {
    const nacosPassword = nacos.fields.find((f) => f.key === 'password')!
    expect(secretRequired(nacosPassword, view({ type: 'nacos', needsSecretReentry: true, secretsSet: {} }))).toBe(true)
    expect(secretRequired(nacosPassword, null)).toBe(false)
  })

  it('D7: secretRequired is true when an endpoint field changed and the secret was set', () => {
    expect(secretRequired(passwordField, view(), true)).toBe(true)
    expect(secretRequired(passwordField, view({ secretsSet: { password: false } }), true)).toBe(false)
    expect(secretRequired(passwordField, view(), false)).toBe(false)
  })

  it('D7: endpointChanged compares endpoint fields only, with defaults filled on both sides', () => {
    const v = view({ config: { host: 'db1', username: 'ro' } })
    const f = formFromView(v, mysql)
    // 库里没存端口、表单里是默认值 3306：视为没改
    expect(endpointChanged(f, v, mysql)).toBe(false)
    f.values.defaultSchema = 'shop'
    expect(endpointChanged(f, v, mysql)).toBe(false)
    f.values.host = ' db1 '
    expect(endpointChanged(f, v, mysql)).toBe(false)
    f.values.host = 'db2'
    expect(endpointChanged(f, v, mysql)).toBe(true)
    f.values.host = 'db1'
    f.values.port = '3307'
    expect(endpointChanged(f, v, mysql)).toBe(true)
    f.values.port = ''
    expect(endpointChanged(f, v, mysql)).toBe(false)
    f.values.username = 'rw'
    expect(endpointChanged(f, v, mysql)).toBe(true)
  })

  it('D7: endpointChanged treats a missing boolean as its default', () => {
    const redis = {
      ...mysql, type: 'redis', guardOverrideKeys: [],
      fields: [
        { key: 'host', label: '主机', type: 'STRING' as const, required: true, secret: false, defaultValue: null, options: null, hint: null, endpoint: true, exposed: false },
        { key: 'ssl', label: 'SSL', type: 'BOOLEAN' as const, required: false, secret: false, defaultValue: 'false', options: null, hint: null, endpoint: true, exposed: false },
        { key: 'password', label: '密码', type: 'STRING' as const, required: false, secret: true, defaultValue: null, options: null, hint: null, endpoint: false, exposed: false },
      ],
    }
    const v = view({ type: 'redis', config: { host: 'r1' } })
    const f = formFromView(v, redis)
    expect(endpointChanged(f, v, redis)).toBe(false)
    f.values.ssl = true
    expect(endpointChanged(f, v, redis)).toBe(true)
  })

  it('D7: endpointChanged is false when creating', () => {
    expect(endpointChanged(emptyForm(mysql), null, mysql)).toBe(false)
  })
})
