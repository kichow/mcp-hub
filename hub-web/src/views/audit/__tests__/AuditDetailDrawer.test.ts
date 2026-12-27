import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import AuditDetailDrawer from '../AuditDetailDrawer.vue'
import { auditRow } from './fixtures'

afterEach(() => {
  document.body.innerHTML = ''
})

async function open(row = auditRow()) {
  const wrapper = mount(AuditDetailDrawer, {
    props: { modelValue: true, row },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

describe('AuditDetailDrawer', () => {
  it('shows full statement and error with wrapping', async () => {
    const statement = 'select * from t where a = 1\n' + 'x'.repeat(5000)
    const error = 'boom\n' + 'e'.repeat(3000)
    await open(auditRow({ statement, errorMessage: error, outcome: 'ERROR' }))
    const stmt = document.body.querySelector('.audit-text.stmt') as HTMLElement
    expect(stmt.textContent).toBe(statement)
    expect(stmt.className).toContain('audit-text')
    const err = document.body.querySelector('.audit-text.err') as HTMLElement
    expect(err.textContent).toBe(error)
  })

  it('shows all fields', async () => {
    await open(auditRow({ outcome: 'REJECTED', rule: 'STATEMENT_TYPE' }))
    const text = document.body.textContent ?? ''
    expect(text).toContain('2026-12-09 10:03:04')
    expect(text).toContain('张三')
    expect(text).toContain('order-db')
    expect(text).toContain('生产')
    expect(text).toContain('12 ms')
    expect(text).toContain('护栏拒绝')
    expect(text).toContain('STATEMENT_TYPE')
    expect(text).toContain('10.0.0.8')
  })

  it('shows dashes for empty values', async () => {
    await open(auditRow({ statement: null, errorMessage: null, rule: null, clientIp: null, userName: null, rowCount: null }))
    expect(document.body.querySelector('.audit-text.stmt')).toBeNull()
    expect(document.body.textContent).toContain('-')
  })

  it('copies over plain HTTP through the textarea fallback', async () => {
    Object.defineProperty(window, 'isSecureContext', { value: false, configurable: true })
    Object.defineProperty(document, 'execCommand', { value: vi.fn(() => true), configurable: true, writable: true })
    const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => ({ close() {} })) as never)
    await open(auditRow({ statement: 'select 2' }))
    const copy = [...document.body.querySelectorAll('button')].find((b) => b.textContent?.trim() === '复制') as HTMLButtonElement
    copy.click()
    await flushPromises()
    expect(success).toHaveBeenCalledWith('已复制')
    expect(document.body.querySelector('textarea')).toBeNull()
    Object.defineProperty(window, 'isSecureContext', { value: true, configurable: true })
    Reflect.deleteProperty(document, 'execCommand')
    success.mockRestore()
  })

  it('lists the fields in order: result, statement, user, tool, datasource, duration, IP, request id', async () => {
    await open()
    const labels = [...document.body.querySelectorAll('.el-drawer .audit-field__label')].map((x) => x.textContent?.trim())
    expect(labels).toEqual(['结果', '语句', '使用者', '工具', '数据源', '耗时', '来源 IP', '请求编号'])
  })

  it('shows the result tag with the guard rule as the reason', async () => {
    await open(auditRow({ outcome: 'REJECTED', rule: 'STATEMENT_TYPE' }))
    const field = document.body.querySelector('[data-field="result"]') as HTMLElement
    expect(field.querySelector('.hub-outcome-tag.is-warn')?.textContent?.trim()).toBe('护栏拒绝')
    expect(field.textContent).toContain('STATEMENT_TYPE')
  })

  it('shows the error message as the reason of a failed call', async () => {
    await open(auditRow({ outcome: 'ERROR', errorMessage: '连接超时' }))
    const field = document.body.querySelector('[data-field="result"]') as HTMLElement
    expect(field.querySelector('.hub-outcome-tag.is-danger')).not.toBeNull()
    expect(field.querySelector('.audit-text.err')?.textContent).toBe('连接超时')
  })

  it('uses the purple tone for 无权限', async () => {
    await open(auditRow({ outcome: 'DENIED' }))
    const tag = document.body.querySelector('[data-field="result"] .hub-outcome-tag') as HTMLElement
    expect(tag.textContent?.trim()).toBe('无权限')
    expect(tag.className).toContain('is-denied')
  })

  it('shows the statement in monospace', async () => {
    await open(auditRow({ statement: 'select 9' }))
    const stmt = document.body.querySelector('[data-field="statement"] .audit-text.stmt') as HTMLElement
    expect(stmt.className).toContain('hub-mono')
  })

  it('shows the datasource code with its environment and the duration with the row count', async () => {
    await open()
    const ds = document.body.querySelector('[data-field="datasource"]') as HTMLElement
    expect(ds.querySelector('.hub-mono')?.textContent?.trim()).toBe('order-db')
    expect(ds.textContent).toContain('生产')
    const dur = document.body.querySelector('[data-field="duration"]') as HTMLElement
    expect(dur.textContent).toContain('12 ms')
    expect(dur.textContent).toContain('3 行')
  })

  it('shows the request id in monospace and copies it', async () => {
    Object.defineProperty(window, 'isSecureContext', { value: true, configurable: true })
    const writeText = vi.fn(() => Promise.resolve())
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => ({ close() {} })) as never)
    await open()
    const field = document.body.querySelector('[data-field="requestId"]') as HTMLElement
    const id = field.querySelector('.audit-request-id') as HTMLElement
    expect(id.textContent?.trim()).toBe('5f0c2a9e-1b2c-4d3e-8f90-123456789abc')
    expect(id.className).toContain('hub-mono')
    ;(field.querySelector('button[aria-label="复制请求编号"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith('5f0c2a9e-1b2c-4d3e-8f90-123456789abc')
    expect(success).toHaveBeenCalledWith('已复制')
    Reflect.deleteProperty(navigator, 'clipboard')
    success.mockRestore()
  })

  it('shows a dash and no copy button for records without a request id', async () => {
    await open(auditRow({ requestId: null }))
    const field = document.body.querySelector('[data-field="requestId"]') as HTMLElement
    expect(field.textContent).toContain('-')
    expect(field.querySelector('button')).toBeNull()
  })

  it('shows affected rows and the account behind the token', async () => {
    await open(auditRow({ tool: 'sql_execute', statementKind: 'UPDATE', affectedRows: 5, adminId: 2, adminName: '李四' }))
    const text = document.body.textContent ?? ''
    expect(text).toContain('影响 5 行')
    expect(text).toContain('张三（账号：李四）')
    expect(document.body.querySelector('.hub-write-tag')).not.toBeNull()
  })

  it('says 独立令牌 when the token has no account, and hides 影响 for reads', async () => {
    await open(auditRow())
    const text = document.body.textContent ?? ''
    expect(text).toContain('张三（独立令牌）')
    expect(text).not.toContain('影响')
    expect(document.body.querySelector('.hub-write-tag')).toBeNull()
  })
})
