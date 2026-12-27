import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { mysql, nacos, skywalking, tempo, view } from './fixtures'
import { account } from '../../../session'
import { deferred } from '../../../__tests__/deferred'
import { ApiError } from '../../../api/http'
import type { TestResult } from '../../../api/types'

const api = vi.hoisted(() => ({
  listConnectors: vi.fn(),
  listDatasources: vi.fn(),
  setDatasourceEnabled: vi.fn(),
  testDatasource: vi.fn(),
  createDatasource: vi.fn(),
  updateDatasource: vi.fn(),
  getDatasourceDetail: vi.fn(),
  getGuardDefaults: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

import DatasourceListView from '../DatasourceListView.vue'

async function mountList() {
  const wrapper = mount(DatasourceListView, { global: { plugins: [ElementPlus] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

function setWidth(width: number) {
  Object.defineProperty(window, 'innerWidth', { configurable: true, value: width })
  window.dispatchEvent(new Event('resize'))
}

// 五个数据源，两个在生产环境；覆盖已启用、已停用、需重填密码、配置损坏
const FIVE = () => [
  view(),
  view({ id: 8, code: 'bad', name: '失效库', needsSecretReentry: true, enabled: false }),
  view({ id: 9, code: 'shop-prod', name: '商城订单库', env: 'prod' }),
  view({ id: 10, code: 'cfg-prod', name: '配置中心', type: 'nacos', env: 'prod', enabled: false }),
  view({ id: 11, code: 'broken', name: '坏配置', env: 'dev', needsSecretReentry: true, loadError: '配置 JSON 无法解析' }),
]

// 按行找到某一列的单元格：0 数据源、1 类型、2 环境、3 状态、4 操作
const cells = (wrapper: Awaited<ReturnType<typeof mountList>>, col: number) =>
  wrapper.findAll('tbody tr').map((r) => r.findAll('td')[col])

// 打开某一行的「···」菜单，返回这一行菜单里的项（每行的菜单都挂在 body 上，按 aria-controls 找）
async function openMore(row: ReturnType<Awaited<ReturnType<typeof mountList>>['find']>) {
  const trigger = row.find('button[aria-label="更多操作"]')
  await trigger.trigger('click')
  await flushPromises()
  const menu = document.getElementById(trigger.attributes('aria-controls')!)!
  return [...menu.querySelectorAll('.el-dropdown-menu__item')] as HTMLElement[]
}

describe('DatasourceListView', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    api.listConnectors.mockResolvedValue([mysql, nacos])
    api.listDatasources.mockResolvedValue(FIVE())
    api.getGuardDefaults.mockResolvedValue({})
    account.me = { id: 1, username: 'admin', displayName: 'admin', role: 'ADMIN' } as never
  })
  afterEach(() => {
    setWidth(1024)
    account.me = null
    vi.restoreAllMocks()
  })

  it('shows a page header with the title, the summary and the only primary button', async () => {
    const wrapper = await mountList()
    expect(wrapper.find('.hub-page-header__title').text()).toBe('数据源')
    expect(wrapper.find('.hub-page-header__summary').text()).toBe('共 5 个，2 个在生产环境')
    expect(wrapper.find('.hub-page-header__actions').text()).toContain('新增数据源')
    expect(wrapper.find('.hub-filter-bar').exists()).toBe(true)
  })

  it('draws a 3 px env bar on every row and marks production rows', async () => {
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows).toHaveLength(5)
    expect(rows[0].attributes('style')).toContain('--hub-env-pre')
    expect(rows[2].attributes('style')).toContain('--hub-env-prod')
    expect(rows[4].attributes('style')).toContain('--hub-env-dev')
    expect(rows.map((r) => r.classes().includes('is-prod'))).toEqual([false, false, true, true, false])
  })

  it('shows code (monospace) over name, and the type with its icon', async () => {
    const wrapper = await mountList()
    const first = cells(wrapper, 0)[0]
    expect(first.find('.hub-mono').text()).toBe('orders')
    expect(first.find('.ds-name').text()).toBe('订单库')
    const types = cells(wrapper, 1)
    expect(types[0].text()).toContain('MySQL')
    expect(types[0].find('svg.hub-type-icon').attributes('data-icon')).toBe('database')
    expect(types[3].text()).toContain('Nacos')
    expect(types[3].find('svg.hub-type-icon').attributes('data-icon')).toBe('config')
    expect(cells(wrapper, 2)[2].find('.hub-env-badge.is-prod').text()).toBe('生产')
  })

  it('status is 已启用 / 已停用 / 需重填密码 / 配置损坏, with loadError first', async () => {
    const wrapper = await mountList()
    const status = cells(wrapper, 3)
    expect(status[0].find('.hub-status-dot.is-ok').text()).toBe('已启用')
    expect(status[3].find('.hub-status-dot.is-off').text()).toBe('已停用')
    expect(status[1].find('.hub-status-dot.is-warn').text()).toBe('需重填密码')
    // 需重填密码且已停用：两条信息都在
    expect(status[1].text()).toContain('已停用')
    expect(status[4].find('.hub-status-dot.is-danger').text()).toBe('配置损坏')
    expect(status[4].text()).not.toContain('需重填密码')
    expect(status[4].text()).not.toContain('已启用')
    // 原因放在悬停提示里
    const tips = wrapper.findAllComponents({ name: 'ElTooltip' }).filter((t) => t.props('content') === '配置 JSON 无法解析')
    expect(tips).toHaveLength(1)
    expect(tips[0].text()).toContain('配置损坏')
  })

  it('only shows 测试 and 编辑, the rest is in the ··· menu', async () => {
    const wrapper = await mountList()
    const ops = cells(wrapper, 4)[0]
    const visible = ops.findAll('button').map((b) => b.text())
    expect(visible.filter((t) => t !== '')).toEqual(['测试', '编辑'])
    expect(ops.find('button[aria-label="更多操作"]').exists()).toBe(true)
    expect(ops.text()).not.toContain('停用')
  })

  it('confirms before disabling from the ··· menu', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    api.setDatasourceEnabled.mockResolvedValue(undefined)
    const wrapper = await mountList()
    const items = await openMore(wrapper.findAll('tbody tr')[0])
    const item = items.find((i) => i.textContent?.trim() === '停用')!
    item.click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledWith(expect.stringContaining('停用后客户端几秒内无法再访问该数据源'), expect.anything(), expect.anything())
    expect(api.setDatasourceEnabled).toHaveBeenCalledWith(7, false, 1)
  })

  it('marks 停用 in the ··· menu with the shared danger class, 启用 stays plain', async () => {
    const wrapper = await mountList()
    const disable = (await openMore(wrapper.findAll('tbody tr')[0])).find((i) => i.textContent?.trim() === '停用')!
    expect(disable.classList).toContain('hub-menu-danger')
    const enable = (await openMore(wrapper.findAll('tbody tr')[3])).find((i) => i.textContent?.trim() === '启用')!
    expect(enable.classList).not.toContain('hub-menu-danger')
  })

  it('does not disable when confirmation is cancelled', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    const wrapper = await mountList()
    const items = await openMore(wrapper.findAll('tbody tr')[0])
    items.find((i) => i.textContent?.trim() === '停用')!.click()
    await flushPromises()
    expect(api.setDatasourceEnabled).not.toHaveBeenCalled()
  })

  it('ignores a real confirmation that outlives the datasource page', async () => {
    const w = await mountList()
    const items = await openMore(w.findAll('tbody tr')[0])
    items.find((i) => i.textContent?.trim() === '停用')!.click()
    await flushPromises()
    w.unmount()
    const confirm = document.body.querySelector<HTMLButtonElement>('.el-message-box button.el-button--primary')
    expect(confirm?.textContent?.trim()).toBe('停用')
    confirm!.click()
    await flushPromises()
    expect(api.setDatasourceEnabled).not.toHaveBeenCalled()
  })

  it('enables a disabled datasource from the ··· menu without asking', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm')
    api.setDatasourceEnabled.mockResolvedValue(undefined)
    const wrapper = await mountList()
    const items = await openMore(wrapper.findAll('tbody tr')[3])
    expect(items.some((i) => i.textContent?.trim() === '停用')).toBe(false)
    items.find((i) => i.textContent?.trim() === '启用')!.click()
    await flushPromises()
    expect(confirm).not.toHaveBeenCalled()
    expect(api.setDatasourceEnabled).toHaveBeenCalledWith(10, true, 1)
  })

  it('ignores a delayed confirmation when a reload replaced the row', async () => {
    const approval = deferred<'confirm'>()
    vi.spyOn(ElMessageBox, 'confirm').mockReturnValue(approval.promise as never)
    const w = await mountList()
    const items = await openMore(w.findAll('tbody tr')[0])
    items.find((i) => i.textContent?.trim() === '停用')!.click()
    await flushPromises()
    api.listDatasources.mockResolvedValueOnce([view({ name: '新生产库', env: 'prod', version: 2 })])
    await w.get('.hub-filter-bar button').trigger('click')
    await flushPromises()
    approval.resolve('confirm')
    await flushPromises()
    expect(w.text()).toContain('新生产库')
    expect(api.setDatasourceEnabled).not.toHaveBeenCalled()
  })

  it.each([600, 1280])('prevents repeated confirmations and toggles at width %s', async (width) => {
    setWidth(width)
    const approval = deferred<'confirm'>()
    const pending = deferred<void>()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValue(approval.promise as never)
    api.setDatasourceEnabled.mockReturnValue(pending.promise)
    const w = await mountList()
    const row = w.findAll(width === 600 ? '.ds-card' : 'tbody tr')[0]
    const trigger = row.get<HTMLButtonElement>('button[aria-label="更多操作"]')
    const items = await openMore(row)
    const disable = items.find((i) => i.textContent?.trim() === '停用')!
    disable.click()
    disable.click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(trigger.element.disabled).toBe(true)
    expect(trigger.attributes('aria-busy')).toBe('true')
    approval.resolve('confirm')
    await flushPromises()
    expect(trigger.element.disabled).toBe(true)
    expect(api.setDatasourceEnabled).toHaveBeenCalledTimes(1)
    pending.resolve()
    await flushPromises()
    expect(trigger.element.disabled).toBe(false)
    expect(trigger.attributes('aria-busy')).toBe('false')
    w.unmount()
  })

  it('refreshes a stale datasource on version conflict without retrying the action', async () => {
    const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listDatasources.mockResolvedValueOnce([view({ enabled: false, version: 8 })])
      .mockResolvedValueOnce([view({ enabled: false, version: 9, name: '最新名称', env: 'prod' })])
    api.setDatasourceEnabled.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '数据源已被他人修改'))
    const w = await mountList()
    const items = await openMore(w.findAll('tbody tr')[0])
    items.find((i) => i.textContent?.trim() === '启用')!.click()
    await flushPromises()
    expect(api.setDatasourceEnabled).toHaveBeenCalledTimes(1)
    expect(api.setDatasourceEnabled).toHaveBeenCalledWith(7, true, 8)
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ message: expect.stringContaining('数据源已被他人修改') }))
    expect(w.text()).toContain('最新名称')
    expect(cells(w, 3)[0].text()).toContain('已停用')
  })

  it('tests a row with its saved secrets and shows warnings from the server', async () => {
    const warn = vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    api.testDatasource.mockResolvedValue({ ok: true, message: '连接成功', elapsedMs: 85, warnings: ['账号有写权限（INSERT），建议改用只读账号'] })
    const wrapper = await mountList()
    const btn = cells(wrapper, 4)[0].findAll('button').find((b) => b.text() === '测试')!
    await btn.trigger('click')
    await flushPromises()
    expect(api.testDatasource).toHaveBeenCalledWith(expect.objectContaining({ id: 7, secrets: {} }))
    expect(warn).toHaveBeenCalledWith(expect.stringContaining('账号有写权限（INSERT），建议改用只读账号'))
  })

  it.each([600, 1280])('tracks concurrent tests per datasource at width %s', async (width) => {
    setWidth(width)
    const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
    const first = deferred<TestResult>()
    const next = deferred<TestResult>()
    api.testDatasource.mockReturnValueOnce(first.promise).mockReturnValueOnce(next.promise)
    const w = await mountList()
    const buttons = w.findAll<HTMLButtonElement>('.row-btn').filter((b) => b.text() === '测试')
    await buttons[0].trigger('click')
    await buttons[2].trigger('click')
    expect(buttons[0].element.disabled).toBe(true)
    expect(buttons[2].element.disabled).toBe(true)
    expect(buttons[2].attributes('aria-busy')).toBe('true')
    first.resolve({ ok: true, message: 'ok', elapsedMs: 5 })
    await flushPromises()
    expect(success).toHaveBeenCalledWith(expect.stringContaining('orders'))
    expect(buttons[0].element.disabled).toBe(false)
    expect(buttons[2].element.disabled).toBe(true)
    next.resolve({ ok: true, message: 'ok', elapsedMs: 6 })
    await flushPromises()
    expect(success).toHaveBeenCalledWith(expect.stringContaining('shop-prod'))
    expect(buttons[2].element.disabled).toBe(false)
    w.unmount()
  })

  it('ignores a late row result after loading a newer datasource version', async () => {
    const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
    const first = deferred<TestResult>()
    api.testDatasource.mockReturnValueOnce(first.promise)
    const w = await mountList()
    await cells(w, 4)[0].find('.row-btn').trigger('click')
    api.listDatasources.mockResolvedValueOnce([view({ version: 2 })])
    await w.get('.hub-filter-bar button').trigger('click')
    await flushPromises()
    expect(api.listDatasources).toHaveBeenCalledTimes(2)
    expect(cells(w, 4)[0].find<HTMLButtonElement>('.row-btn').element.disabled).toBe(false)
    first.resolve({ ok: true, message: 'ok', elapsedMs: 5 })
    await flushPromises()
    expect(success).not.toHaveBeenCalled()
  })

  it('shows the env legend below the table', async () => {
    const wrapper = await mountList()
    const legend = wrapper.find('.env-legend')
    expect(legend.exists()).toBe(true)
    expect(legend.findAll('.env-legend__item').map((i) => i.text())).toEqual(['开发', '测试', '预发', '生产'])
  })

  it('shows a guide to register the first datasource when there is none', async () => {
    api.listConnectors.mockResolvedValue([mysql, nacos, tempo, skywalking])
    api.listDatasources.mockResolvedValue([])
    const wrapper = await mountList()
    const empty = wrapper.find('.ds-empty')
    expect(empty.exists()).toBe(true)
    expect(empty.text()).toContain('登记第一个数据源')
    expect(empty.text()).toContain('MySQL、Nacos、Tempo、SkyWalking')
    expect(empty.text()).not.toContain('Redis')
    expect(wrapper.find('table').exists()).toBe(false)
    const btn = empty.findAll('button').find((b) => b.text().includes('新增数据源'))!
    await btn.trigger('click')
    expect(wrapper.findComponent({ name: 'DatasourceDialog' }).props('modelValue')).toBe(true)
    expect(wrapper.findComponent({ name: 'DatasourceDialog' }).props('datasource')).toBeNull()
  })

  it('an empty filtered result is not the first-run guide', async () => {
    const wrapper = await mountList()
    api.listDatasources.mockResolvedValue([])
    await wrapper.find('input[placeholder="按编码或名称搜索"]').setValue('nothing')
    await wrapper.find('input[placeholder="按编码或名称搜索"]').trigger('keyup.enter')
    await flushPromises()
    expect(wrapper.find('.ds-empty').exists()).toBe(false)
    expect(wrapper.text()).toContain('没有符合条件的数据源')
  })

  it('shows a loading state, not an empty result, until the first load finishes', async () => {
    let resolveConnectors!: (v: unknown) => void
    let resolveList!: (v: unknown) => void
    api.listConnectors.mockReturnValue(new Promise((r) => { resolveConnectors = r }))
    api.listDatasources.mockReturnValue(new Promise((r) => { resolveList = r }))
    const wrapper = await mountList()
    // 连接器还没回来就已经在加载
    expect(wrapper.find('.el-loading-mask').exists()).toBe(true)
    expect(wrapper.text()).toContain('正在加载')
    expect(wrapper.text()).not.toContain('没有符合条件的数据源')
    expect(wrapper.find('.ds-empty').exists()).toBe(false)
    resolveConnectors([mysql, nacos])
    await flushPromises()
    expect(wrapper.find('.el-loading-mask').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('没有符合条件的数据源')
    resolveList(FIVE())
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(5)
    expect(wrapper.text()).not.toContain('正在加载')
  })

  it('waits for connector fields before opening a new datasource', async () => {
    const pending = deferred<typeof mysql[]>()
    api.listConnectors.mockReturnValueOnce(pending.promise)
    const wrapper = await mountList()
    const create = wrapper.get<HTMLButtonElement>('.hub-page-header__actions button')
    expect(create.element.disabled).toBe(true)
    pending.resolve([mysql])
    await flushPromises()
    expect(create.element.disabled).toBe(false)
    await create.trigger('click')
    await flushPromises()
    expect(document.body.querySelector('.ds-form')?.textContent).toContain('主机')
    wrapper.unmount()
  })

  it('offers a retry after connector failure without opening an unusable form', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listConnectors.mockRejectedValueOnce(new Error('offline'))
    api.listDatasources.mockResolvedValue([])
    const wrapper = await mountList()
    const buttons = () => wrapper.findAll('button').filter((b) => b.text().includes('新增数据源'))
    expect(buttons()).toHaveLength(2)
    expect(buttons().every((b) => b.element.disabled)).toBe(true)
    await wrapper.findAll('button').find((b) => b.text().includes('重试'))!.trigger('click')
    await flushPromises()
    expect(buttons().every((b) => !b.element.disabled)).toBe(true)
    await buttons()[1].trigger('click')
    await flushPromises()
    expect(document.body.querySelector('.ds-form')?.textContent).toContain('主机')
    wrapper.unmount()
  })

  it('a failed first load says so and can be retried, instead of looking empty', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listDatasources.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('数据源列表加载失败')
    expect(wrapper.text()).not.toContain('没有符合条件的数据源')
    expect(wrapper.find('.ds-empty').exists()).toBe(false)
    expect(wrapper.find('.hub-page-header__summary').text()).not.toContain('还没有')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(5)
    expect(wrapper.text()).not.toContain('数据源列表加载失败')
  })

  it('row cards also show loading and load failure instead of an empty result', async () => {
    setWidth(600)
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    let rejectList!: (e: unknown) => void
    api.listDatasources.mockReturnValueOnce(new Promise((_, r) => { rejectList = r }))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('正在加载')
    expect(wrapper.text()).not.toContain('没有符合条件的数据源')
    rejectList(new Error('boom'))
    await flushPromises()
    expect(wrapper.text()).toContain('数据源列表加载失败')
    expect(wrapper.find('.ds-empty').exists()).toBe(false)
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('.ds-card')).toHaveLength(5)
  })

  it('renders row cards with 测试 and 编辑 on narrow screens', async () => {
    setWidth(600)
    const wrapper = await mountList()
    expect(wrapper.find('table').exists()).toBe(false)
    const cards = wrapper.findAll('.ds-card')
    expect(cards).toHaveLength(5)
    for (const card of cards) {
      const texts = card.findAll('button').map((b) => b.text())
      expect(texts).toContain('测试')
      expect(texts).toContain('编辑')
      expect(card.find('button[aria-label="更多操作"]').exists()).toBe(true)
    }
    expect(cards[2].classes()).toContain('is-prod')
    expect(cards[2].attributes('style')).toContain('--hub-env-prod')
    // 卡片里配置损坏的原因直接写出来（触屏没有悬停）
    expect(cards[4].text()).toContain('配置 JSON 无法解析')
    // 卡片里的「编辑」能打开对话框
    await cards[0].findAll('button').find((b) => b.text() === '编辑')!.trigger('click')
    expect(wrapper.findComponent({ name: 'DatasourceDialog' }).props('modelValue')).toBe(true)
  })

  it('passes filters to listDatasources', async () => {
    const wrapper = await mountList()
    const selects = wrapper.findAllComponents({ name: 'ElSelect' })
    selects[0].vm.$emit('update:modelValue', 'mysql')
    selects[1].vm.$emit('update:modelValue', 'prod')
    await wrapper.find('input[placeholder="按编码或名称搜索"]').setValue('abc')
    await wrapper.find('input[placeholder="按编码或名称搜索"]').trigger('keyup.enter')
    await flushPromises()
    expect(api.listDatasources).toHaveBeenLastCalledWith({ type: 'mysql', env: 'prod', q: 'abc' })
  })

  it('D5: ignores a stale list response that arrives after a newer one', async () => {
    let resolveOld!: (v: unknown) => void
    const wrapper = await mountList()
    api.listDatasources
      .mockReturnValueOnce(new Promise((r) => { resolveOld = r }))
      .mockResolvedValueOnce([view({ id: 9, code: 'fresh', name: '新结果' })])
    const query = wrapper.findAll('button').find((b) => b.text() === '查询')!
    await query.trigger('click')
    await query.trigger('click')
    await flushPromises()
    resolveOld([view({ id: 10, code: 'stale', name: '旧结果' })])
    await flushPromises()
    expect(wrapper.text()).toContain('新结果')
    expect(wrapper.text()).not.toContain('旧结果')
  })

  it('D6: reloads the list when the dialog asks for a refresh', async () => {
    const wrapper = await mountList()
    const calls = api.listDatasources.mock.calls.length
    wrapper.findComponent({ name: 'DatasourceDialog' }).vm.$emit('refresh')
    await flushPromises()
    expect(api.listDatasources.mock.calls.length).toBe(calls + 1)
  })

  it('keeps the 操作 column fixed to the right', async () => {
    const wrapper = await mountList()
    const fixed = wrapper.findAll('th.el-table-fixed-column--right').map((h) => h.text())
    expect(fixed.some((t) => t.includes('操作'))).toBe(true)
  })

  describe('as a member', () => {
    beforeEach(() => {
      account.me = { id: 2, username: 'm', displayName: 'm', role: 'MEMBER' } as never
    })

    // 每行的操作按钮文字
    const actionTexts = (wrapper: Awaited<ReturnType<typeof mountList>>) =>
      wrapper.findAll('.row-actions').map((a) => a.findAll('button').map((b) => b.text()))

    it('table: no 新增 button, each row only has 查看 (no 测试 / 编辑 / ···)', async () => {
      const wrapper = await mountList()
      expect(wrapper.findAll('tbody tr')).toHaveLength(5)
      expect(wrapper.text()).not.toContain('新增数据源')
      expect(actionTexts(wrapper)).toEqual(Array(5).fill(['查看']))
      expect(wrapper.find('button[aria-label="更多操作"]').exists()).toBe(false)
    })

    it('card layout: only 查看 as well', async () => {
      setWidth(500)
      const wrapper = await mountList()
      expect(wrapper.findAll('.ds-card')).toHaveLength(5)
      expect(actionTexts(wrapper)).toEqual(Array(5).fill(['查看']))
      expect(wrapper.find('button[aria-label="更多操作"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('新增数据源')
    })

    it('查看 opens the dialog read-only for that row, in the table and in the cards', async () => {
      api.getDatasourceDetail.mockResolvedValue({ ...view({ id: 9 }), updatedBy: 'admin' })
      let wrapper = await mountList()
      await wrapper.findAll('tbody tr')[2].find('.row-actions button').trigger('click')
      await flushPromises()
      let dialog = wrapper.findComponent({ name: 'DatasourceDialog' })
      expect(dialog.props('modelValue')).toBe(true)
      expect(dialog.props('readonly')).toBe(true)
      expect((dialog.props('datasource') as { id: number }).id).toBe(9)
      expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe('查看数据源')
      wrapper.unmount()

      document.body.innerHTML = ''
      setWidth(500)
      wrapper = await mountList()
      await wrapper.findAll('.ds-card')[2].find('.row-actions button').trigger('click')
      await flushPromises()
      dialog = wrapper.findComponent({ name: 'DatasourceDialog' })
      expect(dialog.props('readonly')).toBe(true)
      expect((dialog.props('datasource') as { id: number }).id).toBe(9)
      expect(api.testDatasource).not.toHaveBeenCalled()
      expect(api.updateDatasource).not.toHaveBeenCalled()
    })

    it('empty list shows no create button', async () => {
      api.listDatasources.mockResolvedValue([])
      const wrapper = await mountList()
      expect(wrapper.text()).not.toContain('新增数据源')
    })
  })

  it('hides admin actions while account.me is still null', async () => {
    account.me = null
    const wrapper = await mountList()
    expect(wrapper.find('.row-actions').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('新增数据源')
  })

  it('admin still sees the actions', async () => {
    const wrapper = await mountList()
    expect(wrapper.find('.row-actions').exists()).toBe(true)
    expect(wrapper.text()).toContain('新增数据源')
    expect(wrapper.text()).not.toContain('查看')
  })

  it('编辑 opens the dialog editable for admins', async () => {
    const wrapper = await mountList()
    await wrapper.findAll('tbody tr')[0].findAll('.row-actions button').find((b) => b.text() === '编辑')!.trigger('click')
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DatasourceDialog' }).props('readonly')).toBe(false)
  })
})
