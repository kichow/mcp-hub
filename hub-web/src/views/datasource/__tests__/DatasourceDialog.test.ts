import { beforeEach, describe, expect, it, vi } from 'vitest'
import { h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { ApiError } from '../../../api/http'
import { deferred } from '../../../__tests__/deferred'

const api = vi.hoisted(() => ({
  createDatasource: vi.fn(),
  updateDatasource: vi.fn(),
  testDatasource: vi.fn(),
  getDatasourceDetail: vi.fn(),
  getGuardDefaults: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

import DatasourceDialog from '../DatasourceDialog.vue'
import { loki, mysql, nacos, skywalking, tempo, view, xxljob } from './fixtures'
import type { ConnectorView, DatasourceView, TestResult } from '../../../api/types'

// 平台护栏默认值（GuardDefaults 的键名）
const DEFAULTS = {
  defaultRows: 200, maxRows: 1000, sqlTimeoutSeconds: 10, redisTimeoutSeconds: 5, fullScanThreshold: 100000,
  maxElements: 1000, maxValueChars: 2000, maxResultBytes: 262144, maxAffectedRows: 1000,
}

// realTransition：让对话框走真实的过渡，才会触发 closed 事件
function mountDialog(
  datasource: DatasourceView | null, realTransition = false, connectors: ConnectorView[] = [mysql], readonly = false,
) {
  return mount(DatasourceDialog, {
    props: { modelValue: true, datasource, connectors, readonly },
    global: { plugins: [ElementPlus], stubs: realTransition ? { transition: false } : {} },
    attachTo: document.body,
  })
}

// 按标签文字找到表单项里的输入框
function inputOf(label: string): HTMLInputElement {
  const item = [...document.body.querySelectorAll('.el-form-item')].find(
    (el) => el.querySelector('.el-form-item__label')?.textContent?.trim().replace(/^\*\s*/, '') === label,
  )
  const input = item?.querySelector('input')
  if (!input) throw new Error('找不到字段 ' + label)
  return input as HTMLInputElement
}

async function type(label: string, value: string) {
  const input = inputOf(label)
  input.value = value
  input.dispatchEvent(new Event('input'))
  await flushPromises()
}

function button(text: string): HTMLButtonElement {
  const b = [...document.body.querySelectorAll('button')].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b as HTMLButtonElement
}

describe('DatasourceDialog', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    api.getGuardDefaults.mockResolvedValue(DEFAULTS)
    api.getDatasourceDetail.mockImplementation((id: number) => Promise.resolve({ ...view({ id }), updatedBy: 'admin' }))
  })

  it('renders fields by type with secret placeholder on edit', async () => {
    mountDialog(view())
    await flushPromises()
    expect(inputOf('密码').placeholder).toBe('已设置，留空则不修改')
    expect(inputOf('密码').type).toBe('password')
    expect(document.body.textContent).not.toContain('清除已保存的')
    expect(inputOf('编码').disabled).toBe(true)
    expect(inputOf('主机').value).toBe('db1')
    expect(document.body.textContent).toContain('请使用只读数据库账号')
    expect(document.body.textContent).toContain('多个值用英文逗号分隔')
  })

  it('shows the connector notice above the connection fields', async () => {
    mountDialog(view(), false, [{ ...mysql, notice: '某提示' }])
    await flushPromises()
    const alerts = [...document.body.querySelectorAll('.el-alert')]
    expect(alerts).toHaveLength(1)
    expect(alerts[0].classList).toContain('el-alert--warning')
    expect(alerts[0].textContent?.trim()).toBe('某提示')
    // 不可关闭
    expect(alerts[0].querySelector('.el-alert__close-btn')).toBeNull()
    // 在连接配置的字段之前
    expect(alerts[0].compareDocumentPosition(inputOf('主机')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()

    for (const notice of [null, '']) {
      document.body.innerHTML = ''
      mountDialog(view(), false, [{ ...mysql, notice }])
      await flushPromises()
      expect(document.body.querySelectorAll('.el-alert')).toHaveLength(0)
    }
  })

  it('marks password required and warns when re-entry is needed', async () => {
    // D3：密文解不开时服务端返回的 secretsSet 全为 false（不知道原来哪些有值）
    mountDialog(view({ needsSecretReentry: true, secretsSet: { password: false } }))
    await flushPromises()
    expect(document.body.textContent).toContain('该数据源的密码需要重新填写')
    expect(inputOf('密码').placeholder).not.toContain('已设置')
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写密码')
  })

  it('M1: shows loadError before the re-entry notice and how to repair it', async () => {
    mountDialog(view({ needsSecretReentry: true, secretsSet: { password: false }, config: {}, loadError: '配置 JSON 无法解析' }))
    await flushPromises()
    const alerts = [...document.body.querySelectorAll('.el-alert')]
    expect(alerts.length).toBeGreaterThanOrEqual(2)
    expect(alerts[0].classList).toContain('el-alert--error')
    expect(alerts[0].textContent).toContain('配置 JSON 无法解析')
    expect(alerts[0].textContent).toContain('重新填写全部字段后保存')
    expect(alerts[1].textContent).toContain('该数据源的密码需要重新填写')

    // 正常的数据源不显示
    document.body.innerHTML = ''
    mountDialog(view())
    await flushPromises()
    expect(document.body.textContent).not.toContain('重新填写全部字段后保存')
  })

  it('D3: re-entry requires every secret field, even optional ones', async () => {
    mountDialog(view({ type: 'nacos', config: { serverAddr: 'n1:8848' }, needsSecretReentry: true, secretsSet: { password: false } }), false, [nacos])
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写密码')
  })

  it('D4: save and test explain that the connector list is missing', async () => {
    mountDialog(view(), false, [])
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(document.body.textContent).toContain('连接器列表未加载，请刷新重试')
    expect(api.updateDatasource).not.toHaveBeenCalled()
    document.body.innerHTML = ''
    mountDialog(view({ type: 'gone' }), false, [mysql])
    await flushPromises()
    button('测试连接').click()
    await flushPromises()
    expect(document.body.textContent).toContain('连接器列表未加载，请刷新重试')
    expect(api.testDatasource).not.toHaveBeenCalled()
  })

  it('D6: sends the version when saving an edit', async () => {
    api.updateDatasource.mockResolvedValue(view())
    mountDialog(view({ version: 4 }))
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).toHaveBeenCalledWith(7, expect.objectContaining({ version: 4 }))
  })

  it('D6: does not send a version when creating', async () => {
    api.createDatasource.mockResolvedValue(view())
    const wrapper = mountDialog(null)
    await flushPromises()
    await type('编码', 'orders')
    await type('名称', '订单库')
    await type('主机', 'db1')
    await type('用户名', 'ro')
    await type('密码', 'pw')
    ;(wrapper.vm as unknown as { form: { env: string } }).form.env = 'pre'
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(api.createDatasource.mock.calls[0][0]).not.toHaveProperty('version')
  })

  it('H3: a duplicate code on create shows the server message and keeps the form', async () => {
    api.createDatasource.mockRejectedValue(new ApiError(409, 'CONFLICT', '数据源编码 orders 已存在'))
    const wrapper = mountDialog(null)
    await flushPromises()
    await type('编码', 'orders')
    await type('名称', '订单库')
    await type('主机', 'db1')
    await type('用户名', 'ro')
    await type('密码', 'pw')
    ;(wrapper.vm as unknown as { form: { env: string } }).form.env = 'pre'
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(document.body.textContent).toContain('数据源编码 orders 已存在')
    expect(document.body.textContent).not.toContain('已被他人修改')
    expect([...document.body.querySelectorAll('button')].some((b) => b.textContent?.trim() === '刷新')).toBe(false)
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(inputOf('编码').value).toBe('orders')
  })

  it('H3: an edit 409 without VERSION_CONFLICT shows the server message verbatim', async () => {
    api.updateDatasource.mockRejectedValue(new ApiError(409, 'CONFLICT', '记录已存在'))
    const wrapper = mountDialog(view())
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(document.body.textContent).toContain('记录已存在')
    expect(document.body.textContent).not.toContain('已被他人修改，请刷新后重试')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('D6: a 409 conflict asks to refresh and the refresh button reloads the list', async () => {
    api.updateDatasource.mockRejectedValue(new ApiError(409, 'VERSION_CONFLICT', '数据源已被他人修改，请刷新后重试'))
    const wrapper = mountDialog(view())
    await flushPromises()
    await type('名称', '新名字')
    button('保存').click()
    await flushPromises()
    expect(document.body.textContent).toContain('已被他人修改，请刷新后重试')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    button('刷新').click()
    await flushPromises()
    expect(wrapper.emitted('refresh')).toHaveLength(1)
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
  })

  it('D7: changing an endpoint field makes the stored password required at once', async () => {
    mountDialog(view())
    await flushPromises()
    expect(inputOf('密码').placeholder).toBe('已设置，留空则不修改')
    await type('主机', 'db2')
    expect(inputOf('密码').placeholder).toBe('连接信息已变更，请重新填写密码')
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写密码')
    // 改回原值后恢复为可留空
    await type('主机', 'db1')
    expect(inputOf('密码').placeholder).toBe('已设置，留空则不修改')
  })

  it.each([loki, tempo])('requires a new credential when switching $type tenants', async (connector) => {
    mountDialog(view({ type: connector.type, config: { baseUrl: 'https://logs', tenantId: 'orders' } }), false, [connector])
    await flushPromises()
    expect(document.body.textContent).toContain('服务地址、租户 ID、Basic 用户名')
    expect(inputOf('密码或令牌').type).toBe('password')
    await type('租户 ID', 'billing')
    expect(inputOf('密码或令牌').placeholder).toBe('连接信息已变更，请重新填写密码或令牌')
    button('测试连接').click()
    await flushPromises()
    expect(api.testDatasource).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写密码或令牌')
    await type('租户 ID', 'orders')
    expect(inputOf('密码或令牌').placeholder).toBe('已设置，留空则不修改')
  })

  it('explicitly clears optional credentials in both test and save and forgets a typed draft', async () => {
    api.testDatasource.mockResolvedValue({ ok: true, message: '成功', elapsedMs: 10 })
    api.updateDatasource.mockResolvedValue(view())
    const ds = view({ type: 'tempo', config: { baseUrl: 'https://old' }, version: 9 })
    mountDialog(ds, false, [tempo])
    await flushPromises()
    await type('服务地址', 'https://new')
    await type('密码或令牌', 'temporary-secret')
    const checkbox = [...document.body.querySelectorAll<HTMLElement>('.el-checkbox')]
      .find(el => el.textContent?.includes('清除已保存的密码或令牌'))?.querySelector('input')
    expect(checkbox).toBeTruthy()
    checkbox!.click()
    await flushPromises()
    expect(inputOf('密码或令牌').value).toBe('')
    expect(inputOf('密码或令牌').disabled).toBe(true)
    expect(inputOf('密码或令牌').placeholder).toContain('清除')
    checkbox!.click()
    await flushPromises()
    expect(inputOf('密码或令牌').disabled).toBe(false)
    expect(inputOf('密码或令牌').value).toBe('')
    button('测试连接').click()
    await flushPromises()
    expect(api.testDatasource).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写密码或令牌')
    checkbox!.click()
    await flushPromises()
    button('测试连接').click()
    await flushPromises()
    const changed = { clearSecrets: ['password'], secrets: {}, config: { baseUrl: 'https://new', maxRangeHours: '24' } }
    expect(api.testDatasource).toHaveBeenCalledWith(expect.objectContaining({ ...changed, id: 7 }))
    expect(api.updateDatasource).not.toHaveBeenCalled()
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).toHaveBeenCalledWith(7, expect.objectContaining({ ...changed, version: 9 }))
  })

  it.each([
    { ds: null, readonly: false },
    { ds: view({ type: 'tempo', secretsSet: { password: false } }), readonly: false },
    { ds: view({ type: 'tempo', needsSecretReentry: true }), readonly: false },
    { ds: view({ type: 'tempo' }), readonly: true },
  ])('hides clear actions when there is no editable saved credential %#', async ({ ds, readonly }) => {
    mountDialog(ds, false, [tempo], readonly)
    await flushPromises()
    expect(document.body.textContent).not.toContain('清除已保存的')
  })

  it('keeps XXL-JOB credentials for time zone changes but not database switches', async () => {
    mountDialog(view({ type: 'xxljob' }), false, [xxljob])
    await flushPromises()
    expect(document.body.textContent).toContain('只读查询调度中心')
    expect(inputOf('调度库名').value).toBe('xxl_job')
    await type('调度日志时区', 'UTC')
    expect(inputOf('密码').placeholder).toContain('留空')
    await type('调度库名', 'other')
    expect(inputOf('密码').placeholder).toContain('重新填写')
    button('测试连接').click()
    await flushPromises()
    expect(api.testDatasource).not.toHaveBeenCalled()
  })

  it('SkyWalking exposes the OAP time zone and keeps credentials only for the same endpoint', async () => {
    mountDialog(view({ type: 'skywalking', config: { baseUrl: 'https://oap', timeZone: 'UTC' } }), false, [skywalking])
    await flushPromises()
    expect(document.body.textContent).not.toContain('租户 ID')
    await type('OAP 时区', 'Asia/Shanghai')
    expect(inputOf('密码或令牌').placeholder).toBe('已设置，留空则不修改')
    await type('服务地址', 'https://other')
    expect(inputOf('密码或令牌').placeholder).toContain('重新填写')
  })

  it('D7: changing a non-endpoint field keeps the stored password', async () => {
    api.updateDatasource.mockResolvedValue(view())
    mountDialog(view())
    await flushPromises()
    await type('默认库', 'shop')
    expect(inputOf('密码').placeholder).toBe('已设置，留空则不修改')
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).toHaveBeenCalled()
  })

  it('keeps dialog open and shows server 400 message', async () => {
    api.updateDatasource.mockRejectedValue(new ApiError(400, 'BAD_REQUEST', '修改了连接地址或账号，请重新填写密码'))
    const wrapper = mountDialog(view())
    await flushPromises()
    await type('主机', 'db2')
    await type('密码', 'pw2')
    button('保存').click()
    await flushPromises()
    expect(document.body.textContent).toContain('修改了连接地址或账号，请重新填写密码')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(wrapper.emitted('saved')).toBeUndefined()
    expect(inputOf('主机').value).toBe('db2')
  })

  it('shows a Chinese fallback for non-API errors', async () => {
    api.testDatasource.mockRejectedValue(new TypeError('Failed to fetch'))
    mountDialog(view())
    await flushPromises()
    button('测试连接').click()
    await flushPromises()
    expect(document.body.textContent).toContain('请求失败，请检查网络后重试')
    expect(document.body.textContent).not.toContain('Failed to fetch')
  })

  it('saves a new datasource without blank secrets and closes', async () => {
    api.createDatasource.mockResolvedValue(view())
    const wrapper = mountDialog(null)
    await flushPromises()
    await type('编码', 'orders')
    await type('名称', '订单库')
    await type('主机', 'db1')
    await type('用户名', 'ro')
    await type('密码', 'pw')
    // 环境下拉在 jsdom 里难以操作，直接设置
    ;(wrapper.vm as unknown as { form: { env: string } }).form.env = 'pre'
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(api.createDatasource).toHaveBeenCalledWith({
      code: 'orders', name: '订单库', type: 'mysql', env: 'pre', remark: null,
      config: { host: 'db1', port: '3306', username: 'ro' },
      secrets: { password: 'pw' }, guard: null,
    })
    expect(wrapper.emitted('saved')).toHaveLength(1)
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
  })

  it('does not send blank secret on edit', async () => {
    api.updateDatasource.mockResolvedValue(view())
    mountDialog(view())
    await flushPromises()
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).toHaveBeenCalledWith(7, expect.objectContaining({ secrets: {}, code: 'orders', type: 'mysql' }))
  })

  it('shows only the guard items the connector declares and drops stored hidden ones on save', async () => {
    // 库里存着 Nacos 不生效的 SQL 护栏项：表单不显示，保存时清掉，只提交超时
    const stored = view({
      type: 'nacos', config: { serverAddr: 'n1:8848' }, secretsSet: {},
      guard: { defaultRows: null, maxRows: 500, timeoutSeconds: 3, precheck: 'REJECT', fullScanThreshold: null,
        masking: false, extraMaskRules: [{ columnPattern: 'phone', strategy: 'PHONE' }], maxAffectedRows: 20 },
    })
    api.updateDatasource.mockResolvedValue(stored)
    mountDialog(stored, false, [mysql, nacos])
    await flushPromises()
    const guardLabels = [...document.body.querySelectorAll('.guard .el-form-item__label')].map((l) => l.textContent?.trim())
    expect(guardLabels).toEqual(['超时（秒）'])
    button('保存').click()
    await flushPromises()
    expect(api.updateDatasource).toHaveBeenCalledWith(7, expect.objectContaining({ type: 'nacos', guard: { timeoutSeconds: 3 } }))
  })

  it('shows test connection result inline', async () => {
    api.testDatasource.mockResolvedValueOnce({ ok: false, message: 'Communications link failure', elapsedMs: 5 })
    mountDialog(view())
    await flushPromises()
    button('测试连接').click()
    await flushPromises()
    expect(document.body.textContent).toContain('Communications link failure')
    api.testDatasource.mockResolvedValueOnce({ ok: true, message: 'ok', elapsedMs: 12 })
    button('测试连接').click()
    await flushPromises()
    expect(document.body.textContent).toContain('连接成功（12 ms）')
    expect(document.body.textContent).not.toContain('Communications link failure')
  })

  it('sends id when testing an existing datasource', async () => {
    api.testDatasource.mockResolvedValue({ ok: true, message: 'ok', elapsedMs: 1 })
    mountDialog(view())
    await flushPromises()
    button('测试连接').click()
    await flushPromises()
    expect(api.testDatasource).toHaveBeenCalledWith(
      expect.objectContaining({ id: 7, type: 'mysql', env: 'pre', secrets: {} }),
    )
  })

  describe('connection results and pending requests', () => {
    const success: TestResult = { ok: true, message: 'ok', elapsedMs: 321, warnings: ['来自数据源 A'] }
    const second = view({ id: 19, code: 'second', type: 'xxljob', config: { host: 'db-two', port: '3306', username: 'ro' } })

    it('invalidates the tested XXL-JOB columns when execution messages are enabled', async () => {
      const connector: ConnectorView = { ...xxljob, fields: [...xxljob.fields, {
        key: 'allowHandleMessage', label: '允许执行结果消息', type: 'BOOLEAN', required: false, secret: false,
        defaultValue: 'false', options: null, hint: null, endpoint: false, exposed: false,
      }] }
      api.testDatasource.mockResolvedValue(success)
      mountDialog(view({ type: 'xxljob' }), false, [connector])
      await flushPromises()
      button('测试连接').click()
      await flushPromises()
      expect(api.testDatasource.mock.calls[0][0].config.allowHandleMessage).toBe('false')
      expect(document.body.textContent).toContain('连接成功（321 ms）')
      await type('名称', '仅修改名称')
      expect(document.body.textContent).toContain('来自数据源 A')
      inputOf('允许执行结果消息').click()
      await flushPromises()
      expect(inputOf('允许执行结果消息').checked).toBe(true)
      expect(document.body.querySelector('.test-banner')).toBeNull()
      expect(api.testDatasource).toHaveBeenCalledTimes(1)
    })

    it('invalidates warnings and failures for env, guard, secret and clearing changes', async () => {
      api.testDatasource.mockResolvedValue(success)
      mountDialog(view({ type: 'tempo', config: { baseUrl: 'https://tempo' } }), false, [tempo])
      await flushPromises()
      for (const change of [
        () => button('生产').click(),
        () => type('密码或令牌', 'new-password'),
        () => document.body.querySelector<HTMLInputElement>('.el-checkbox input')!.click(),
        () => document.body.querySelector<HTMLInputElement>('.el-checkbox input')!.click(),
        () => type('超时（秒）', '17'),
      ]) {
        button('测试连接').click()
        await flushPromises()
        expect(document.body.textContent).toContain('来自数据源 A')
        await change()
        await flushPromises()
        expect(document.body.querySelector('.test-banner')).toBeNull()
      }
      api.testDatasource.mockRejectedValueOnce(new ApiError(400, 'BAD_REQUEST', '旧地址不可达'))
      button('测试连接').click()
      await flushPromises()
      expect(document.body.textContent).toContain('旧地址不可达')
      await type('服务地址', 'https://new')
      expect(document.body.textContent).not.toContain('旧地址不可达')
    })

    it.each(['测试连接', '保存'])('ignores a late %s response in another datasource', async (action) => {
      const pending = deferred<TestResult>()
      const fn = action === '测试连接' ? api.testDatasource : api.updateDatasource
      fn.mockReturnValueOnce(pending.promise)
      const w = mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      button(action).click()
      await flushPromises()
      expect(fn).toHaveBeenCalledTimes(1)
      await w.setProps({ modelValue: false })
      await w.setProps({ modelValue: true, datasource: second })
      await flushPromises()
      expect(inputOf('主机').value).toBe('db-two')
      await type('主机', 'db-two-unsaved')
      const count = w.emitted('update:modelValue')?.length ?? 0
      pending.resolve(success)
      await flushPromises()
      expect(inputOf('主机').value).toBe('db-two-unsaved')
      expect(document.body.textContent).not.toContain('来自数据源 A')
      expect((w.emitted('update:modelValue') ?? []).slice(count)).toEqual([])
      if (action === '保存') expect(w.emitted('saved')).toHaveLength(1)
    })

    it('keeps B open with its draft after A is closed via the real close button and saved in the background', async () => {
      const pending = deferred<DatasourceView>()
      api.updateDatasource.mockReturnValueOnce(pending.promise)
      const open = ref(true)
      const target = ref(view({ type: 'xxljob' }))
      const saved = vi.fn()
      const w = mount({
        setup: () => () => h(DatasourceDialog, {
          modelValue: open.value,
          'onUpdate:modelValue': (v: boolean) => { open.value = v },
          connectors: [xxljob], datasource: target.value, onSaved: saved,
        }),
      }, { global: { plugins: [ElementPlus], stubs: { transition: false } }, attachTo: document.body })
      await flushPromises()
      button('保存').click()
      await flushPromises()
      document.body.querySelector<HTMLButtonElement>('.el-dialog__headerbtn')!.click()
      await vi.waitFor(() => expect(open.value).toBe(false))
      await vi.waitFor(() => expect(document.body.querySelector('.ds-form')).toBeNull())
      target.value = second
      open.value = true
      await flushPromises()
      expect(inputOf('主机').value).toBe('db-two')
      await type('主机', 'db-two-unsaved')
      pending.resolve(view({ type: 'xxljob', version: 2 }))
      await flushPromises()
      expect(saved).toHaveBeenCalledTimes(1)
      expect(open.value).toBe(true)
      expect(inputOf('主机').value).toBe('db-two-unsaved')
      expect(api.updateDatasource).toHaveBeenCalledTimes(1)
      w.unmount()
    })

    it.each([
      ['测试连接', new ApiError(400, 'BAD_REQUEST', '旧测试失败')],
      ['保存', new ApiError(400, 'BAD_REQUEST', '旧保存失败')],
      ['保存', new ApiError(409, 'VERSION_CONFLICT', '旧版本冲突')],
    ] as const)('ignores late %s errors after reopening the same record (%#)', async (action, error) => {
      const pending = deferred()
      const fn = action === '测试连接' ? api.testDatasource : api.updateDatasource
      fn.mockReturnValueOnce(pending.promise)
      const w = mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      button(action).click()
      await flushPromises()
      expect(fn).toHaveBeenCalledTimes(1)
      await w.setProps({ modelValue: false })
      await w.setProps({ modelValue: true })
      await flushPromises()
      pending.reject(error)
      await flushPromises()
      expect(document.body.textContent).not.toContain(error.message)
      expect(document.body.textContent).not.toContain('刷新')
      expect(w.emitted('saved')).toBeUndefined()
    })

    it('can retest edited inputs immediately and ignores a stale completion even after reverting them', async () => {
      const first = deferred<TestResult>()
      const latest = deferred<TestResult>()
      api.testDatasource.mockReturnValueOnce(first.promise).mockReturnValueOnce(latest.promise)
      mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      button('测试连接').click()
      await flushPromises()
      await type('调度日志时区', 'UTC')
      await type('调度日志时区', 'Asia/Shanghai')
      button('测试连接').click()
      await flushPromises()
      expect(api.testDatasource).toHaveBeenCalledTimes(2)
      first.resolve(success)
      await flushPromises()
      expect(document.body.querySelector('.test-banner')).toBeNull()
      expect(button('测试连接').disabled).toBe(true)
      latest.resolve({ ...success, elapsedMs: 15, warnings: [] })
      await flushPromises()
      expect(document.body.textContent).toContain('连接成功（15 ms）')
      expect(button('测试连接').disabled).toBe(false)
    })

    it('locks the submitted draft only while saving and leaves the close button usable', async () => {
      const pending = deferred()
      api.updateDatasource.mockReturnValueOnce(pending.promise)
      mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      button('保存').click()
      button('保存').click()
      await flushPromises()
      expect(api.updateDatasource).toHaveBeenCalledTimes(1)
      expect(inputOf('主机').disabled).toBe(true)
      expect(inputOf('密码').disabled).toBe(true)
      expect(button('生产').disabled).toBe(true)
      expect(document.body.querySelector<HTMLButtonElement>('.el-dialog__headerbtn')!.disabled).toBe(false)
      pending.reject(new ApiError(400, 'BAD_REQUEST', '保存失败'))
      await flushPromises()
      expect(inputOf('主机').disabled).toBe(false)
      expect(button('生产').disabled).toBe(false)
    })

    it('resets on a direct target switch and keeps the original edit version through a list refresh', async () => {
      const first = deferred<TestResult>()
      api.testDatasource.mockReturnValueOnce(first.promise)
      const w = mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      await type('密码', 'only-for-first')
      button('测试连接').click()
      await flushPromises()
      await w.setProps({ datasource: second })
      await flushPromises()
      expect(inputOf('主机').value).toBe('db-two')
      expect(inputOf('密码').value).toBe('')
      await type('名称', '正在修改')
      await w.setProps({ datasource: { ...second, version: 2 } })
      first.resolve(success)
      await flushPromises()
      expect(document.body.querySelector('.test-banner')).toBeNull()
      expect(inputOf('名称').value).toBe('正在修改')
      button('保存').click()
      await flushPromises()
      expect(api.updateDatasource).toHaveBeenCalledWith(19, expect.objectContaining({ version: 1, secrets: {} }))
    })

    it('does not carry a revealed password field into the next edit', async () => {
      const w = mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      await type('密码', 'only-for-first')
      inputOf('密码').closest('.el-input')!.querySelector<HTMLElement>('.el-input__password')!.click()
      await flushPromises()
      expect(inputOf('密码').type).toBe('text')
      await w.setProps({ datasource: second })
      await flushPromises()
      expect(inputOf('密码').type).toBe('password')
      expect(inputOf('密码').value).toBe('')
    })

    it('does not let a late save release the next dialog’s pending request', async () => {
      const first = deferred<DatasourceView>()
      const next = deferred<TestResult>()
      api.updateDatasource.mockReturnValueOnce(first.promise)
      api.testDatasource.mockReturnValueOnce(next.promise)
      const w = mountDialog(view({ type: 'xxljob' }), false, [xxljob])
      await flushPromises()
      button('保存').click()
      await flushPromises()
      await w.setProps({ modelValue: false })
      await w.setProps({ modelValue: true, datasource: second })
      await flushPromises()
      expect(button('测试连接').disabled).toBe(false)
      button('测试连接').click()
      await flushPromises()
      first.resolve(view())
      await flushPromises()
      expect(button('测试连接').disabled).toBe(true)
      expect(button('测试连接').getAttribute('aria-busy')).toBe('true')
      expect(button('保存').disabled).toBe(true)
      next.resolve({ ...success, elapsedMs: 42, warnings: [] })
      await flushPromises()
      expect(document.body.textContent).toContain('连接成功（42 ms）')
      expect(button('保存').disabled).toBe(false)
    })
  })

  it('clears typed secrets after closing', async () => {
    const wrapper = mountDialog(view(), true)
    await flushPromises()
    await type('密码', 'typed-secret-123')
    expect(inputOf('密码').value).toBe('typed-secret-123')
    await wrapper.setProps({ modelValue: false })
    await vi.waitFor(() =>
      expect([...document.body.querySelectorAll('input')].some((i) => i.value === 'typed-secret-123')).toBe(false),
    )
    await wrapper.setProps({ modelValue: true })
    await flushPromises()
    expect(inputOf('密码').value).toBe('')
  })

  it('does not show the previous form when the connector is missing', async () => {
    const wrapper = mountDialog(view(), true)
    await flushPromises()
    expect(inputOf('主机').value).toBe('db1')
    await wrapper.setProps({ modelValue: false })
    await vi.waitFor(() => expect(document.body.querySelector('.el-dialog')).toBeNull())
    await wrapper.setProps({ datasource: view({ type: 'gone', config: { host: 'other' } }), modelValue: true })
    await flushPromises()
    expect([...document.body.querySelectorAll('input')].some((i) => i.value === 'db1')).toBe(false)
  })

  describe('redesign', () => {
    it('groups the form into 基本信息 / 连接 / 护栏 with a note on the connection section', async () => {
      mountDialog(view())
      await flushPromises()
      const titles = [...document.body.querySelectorAll('.ds-section__title')].map((t) => t.textContent?.trim())
      expect(titles).toEqual(['基本信息', '连接', '护栏'])
      const sections = [...document.body.querySelectorAll('.ds-section')]
      expect(sections[1].querySelector('.ds-section__desc')?.textContent).toContain('主机、端口、用户名')
      expect(sections[1].contains(inputOf('主机'))).toBe(true)
    })

    it('picks the env from four options side by side; production is marked', async () => {
      const wrapper = mountDialog(null)
      await flushPromises()
      const options = () => [...document.body.querySelectorAll('.env-option')] as HTMLElement[]
      expect(options().map((o) => o.textContent?.trim())).toEqual(['开发', '测试', '预发', '生产'])
      expect(options().some((o) => o.classList.contains('is-active'))).toBe(false)
      options()[3].click()
      await flushPromises()
      expect((wrapper.vm as unknown as { form: { env: string } }).form.env).toBe('prod')
      expect(options()[3].classList).toContain('is-active')
      expect(options()[3].classList).toContain('is-prod')
      expect(options()[3].getAttribute('aria-checked')).toBe('true')
      options()[2].click()
      await flushPromises()
      expect(options()[2].classList).toContain('is-active')
      expect(options()[2].classList).not.toContain('is-prod')
      expect(document.body.querySelector('.env-option.is-prod')).toBeNull()
    })

    it('the env picker is one tab stop and arrow keys move the choice', async () => {
      const wrapper = mountDialog(null)
      await flushPromises()
      const options = () => [...document.body.querySelectorAll('.env-option')] as HTMLElement[]
      const tabStops = () => options().filter((o) => o.getAttribute('tabindex') === '0')
      const env = () => (wrapper.vm as unknown as { form: { env: string } }).form.env
      const key = async (el: HTMLElement, k: string) => {
        el.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true }))
        await flushPromises()
      }
      // 没选时第一个是唯一的 Tab 停留点
      expect(tabStops()).toEqual([options()[0]])
      expect(options().slice(1).every((o) => o.getAttribute('tabindex') === '-1')).toBe(true)
      options()[2].click()
      await flushPromises()
      expect(tabStops()).toEqual([options()[2]])
      await key(options()[2], 'ArrowRight')
      expect(env()).toBe('prod')
      expect(document.activeElement).toBe(options()[3])
      expect(tabStops()).toEqual([options()[3]])
      // 首尾相接
      await key(options()[3], 'ArrowDown')
      expect(env()).toBe('dev')
      expect(document.activeElement).toBe(options()[0])
      await key(options()[0], 'ArrowLeft')
      expect(env()).toBe('prod')
      await key(options()[3], 'ArrowUp')
      expect(env()).toBe('pre')
      await key(options()[2], 'Home')
      expect(env()).toBe('dev')
      await key(options()[0], 'End')
      expect(env()).toBe('prod')
      expect(document.activeElement).toBe(options()[3])
    })

    it('the precheck default follows the selected env', async () => {
      mountDialog(null)
      await flushPromises()
      const precheck = () => [...document.body.querySelectorAll('.guard-card')]
        .find((c) => c.querySelector('.el-form-item__label')?.textContent?.trim() === '执行前检查')!
        .querySelector('.el-select__placeholder')?.textContent?.trim()
      const pick = async (label: string) => {
        ;([...document.body.querySelectorAll('.env-option')] as HTMLElement[]).find((o) => o.textContent?.trim() === label)!.click()
        await flushPromises()
      }
      expect(precheck()).toBe('默认（按环境）')
      await pick('生产')
      expect(precheck()).toBe('默认 拒绝')
      await pick('测试')
      expect(precheck()).toBe('默认 关闭')
    })

    it('notice, errors and test results share one banner style', async () => {
      api.testDatasource.mockResolvedValueOnce({ ok: true, message: '连接成功', elapsedMs: 9, warnings: ['某提醒'] })
      mountDialog(view({ loadError: '坏了' }), false, [{ ...mysql, notice: '某提示' }])
      await flushPromises()
      button('测试连接').click()
      await flushPromises()
      const banners = [...document.body.querySelectorAll('.el-dialog .el-alert')]
      // 配置损坏、连接器提示、测试成功、测试提醒
      expect(banners.length).toBe(4)
      expect(banners.every((b) => b.closest('.ds-alert') !== null)).toBe(true)
      // 测试结果也是 el-alert，不再是自绘的提示条
      const results = [...document.body.querySelectorAll('.el-dialog .test-banner')]
      expect(results).toHaveLength(2)
      expect(results.every((r) => r.querySelector('.el-alert') !== null)).toBe(true)
    })

    it('puts port on the same row as host', async () => {
      mountDialog(view())
      await flushPromises()
      const row = inputOf('主机').closest('.field-row')
      expect(row).not.toBeNull()
      expect(row).toBe(inputOf('端口').closest('.field-row'))
      expect(row?.contains(inputOf('用户名'))).toBe(false)
    })

    it('uses monospace for the code and endpoint fields only', async () => {
      mountDialog(null)
      await flushPromises()
      const mono = (label: string) => inputOf(label).closest('.hub-mono') !== null
      expect(mono('编码')).toBe(true)
      expect(mono('主机')).toBe(true)
      expect(mono('端口')).toBe(true)
      expect(mono('用户名')).toBe(true)
      expect(mono('名称')).toBe(false)
      expect(mono('默认库')).toBe(false)
      expect(mono('密码')).toBe(false)
    })

    it('shows guard items as cards with the platform default when left empty', async () => {
      mountDialog(view())
      await flushPromises()
      const cards = [...document.body.querySelectorAll('.guard-card')]
      expect(cards).toHaveLength(mysql.guardOverrideKeys.length)
      expect(inputOf('默认返回行数').placeholder).toBe('默认 200')
      expect(inputOf('最大返回行数').placeholder).toBe('默认 1000')
      // SQL 连接器的超时取 sqlTimeoutSeconds
      expect(inputOf('超时（秒）').placeholder).toBe('默认 10')
      expect(inputOf('全表扫描阈值').placeholder).toBe('默认 100000')
      expect(api.getGuardDefaults).toHaveBeenCalled()
    })

    it('takes the timeout default of non-SQL connectors from redisTimeoutSeconds', async () => {
      mountDialog(view({ type: 'nacos', config: { serverAddr: 'n1:8848' }, secretsSet: {} }), false, [nacos])
      await flushPromises()
      expect(inputOf('超时（秒）').placeholder).toBe('默认 5')
    })

    it('shows the test result as a full-width banner, and write-privilege warnings in amber', async () => {
      mountDialog(view())
      await flushPromises()
      api.testDatasource.mockResolvedValueOnce({ ok: true, message: '连接成功', elapsedMs: 12, warnings: [] })
      button('测试连接').click()
      await flushPromises()
      expect(document.body.querySelector('.test-banner.is-ok')?.textContent).toContain('连接成功（12 ms）')
      expect(document.body.querySelector('.test-banner.is-warn')).toBeNull()

      api.testDatasource.mockResolvedValueOnce({ ok: false, message: 'Communications link failure', elapsedMs: 5, warnings: [] })
      button('测试连接').click()
      await flushPromises()
      expect(document.body.querySelector('.test-banner.is-ok')).toBeNull()
      expect(document.body.querySelector('.test-banner.is-error')?.textContent).toContain('Communications link failure')

      api.testDatasource.mockResolvedValueOnce({
        ok: true, message: '连接成功', elapsedMs: 85,
        warnings: ['账号有写权限（INSERT、UPDATE），建议改用只读账号', '另一条提醒'],
      })
      button('测试连接').click()
      await flushPromises()
      expect(document.body.querySelector('.test-banner.is-ok')?.textContent).toContain('连接成功（85 ms）')
      const items = [...document.body.querySelectorAll('.test-banner.is-warn li')].map((li) => li.textContent?.trim())
      expect(items).toEqual(['账号有写权限（INSERT、UPDATE），建议改用只读账号', '另一条提醒'])
    })

    it('shows who changed it last at the bottom left when editing', async () => {
      api.getDatasourceDetail.mockResolvedValue({ ...view({ updatedAt: '2026-12-10T01:12:00Z' }), updatedBy: 'admin' })
      mountDialog(view({ updatedAt: '2026-12-10T01:12:00Z' }))
      await flushPromises()
      expect(api.getDatasourceDetail).toHaveBeenCalledWith(7)
      expect(document.body.querySelector('.ds-dialog__meta')?.textContent?.trim()).toBe('上次修改：2026-12-10 09:12，admin')
    })

    it('leaves out the name when nobody is on record', async () => {
      api.getDatasourceDetail.mockResolvedValue({ ...view({ updatedAt: '2026-12-10T01:12:00Z' }), updatedBy: null })
      mountDialog(view({ updatedAt: '2026-12-10T01:12:00Z' }))
      await flushPromises()
      expect(document.body.querySelector('.ds-dialog__meta')?.textContent?.trim()).toBe('上次修改：2026-12-10 09:12')
    })

    it('does not show the last change when creating', async () => {
      mountDialog(null)
      await flushPromises()
      expect(document.body.querySelector('.ds-dialog__meta')).toBeNull()
      expect(api.getDatasourceDetail).not.toHaveBeenCalled()
    })
  })

  describe('read-only (members viewing)', () => {
    const buttonTexts = () => [...document.body.querySelectorAll('button')].map((b) => b.textContent?.replace(/\s/g, ''))

    it('shows the details with every input disabled and no 测试连接 / 保存', async () => {
      mountDialog(view({ guard: { extraMaskRules: [{ columnPattern: 'phone', strategy: 'PHONE' }] } as never }), false, [mysql], true)
      await flushPromises()
      expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe('查看数据源')
      expect(inputOf('主机').value).toBe('db1')
      const inputs = [...document.body.querySelectorAll('.ds-dialog input, .ds-dialog textarea')] as HTMLInputElement[]
      expect(inputs.length).toBeGreaterThan(5)
      expect(inputs.every((i) => i.disabled)).toBe(true)
      // 环境选项和脱敏规则的增删按钮也不能点
      const formButtons = [...document.body.querySelectorAll('.ds-form button')] as HTMLButtonElement[]
      expect(formButtons.length).toBeGreaterThan(0)
      expect(formButtons.every((b) => b.disabled)).toBe(true)
      expect(buttonTexts()).not.toContain('测试连接')
      expect(buttonTexts()).not.toContain('保存')
      expect(buttonTexts()).toContain('关闭')
    })

    it('has no password value and no 留空则不修改 hint', async () => {
      mountDialog(view(), false, [mysql], true)
      await flushPromises()
      expect(inputOf('密码').value).toBe('')
      expect(inputOf('密码').placeholder).toBe('')
    })

    it('never calls the admin-only endpoints', async () => {
      const w = mountDialog(view(), false, [mysql], true)
      await flushPromises()
      // 表单里按回车也不会提交
      inputOf('名称').dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter' }))
      document.body.querySelector('.ds-form')!.dispatchEvent(new Event('submit'))
      await flushPromises()
      button('关闭').click()
      await flushPromises()
      expect(w.emitted('update:modelValue')?.at(-1)).toEqual([false])
      expect(api.createDatasource).not.toHaveBeenCalled()
      expect(api.updateDatasource).not.toHaveBeenCalled()
      expect(api.testDatasource).not.toHaveBeenCalled()
    })
  })
})
