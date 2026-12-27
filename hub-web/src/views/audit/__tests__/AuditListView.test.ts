import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElDatePicker } from 'element-plus'
import { auditRow } from './fixtures'
import type { AuditView, Page } from '../../../api/types'

const api = vi.hoisted(() => ({
  searchAudit: vi.fn(),
  getAudit: vi.fn(),
  listTokens: vi.fn(),
  listDatasources: vi.fn(),
  listTools: vi.fn(),
  getAuditSummary: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

const message = vi.hoisted(() => ({ error: vi.fn() }))
vi.mock('element-plus', async (orig) => ({
  ...(await orig<typeof import('element-plus')>()),
  ElMessage: message,
}))

import AuditListView from '../AuditListView.vue'

const page = (items: AuditView[], total = items.length, p = 1, size = 50): Page<AuditView> =>
  ({ items, total, page: p, size })

// 每个用例挂载的页面在用例结束时卸载：否则旧实例一直响应窗口宽度变化（共享的 useViewport 状态），
// 越积越多，整个文件跑到后面会内存溢出
const mounted: { unmount(): void }[] = []

async function mountList() {
  const wrapper = mount(AuditListView, { global: { plugins: [ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

function button(text: string): HTMLButtonElement {
  const b = [...document.body.querySelectorAll('button')].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b as HTMLButtonElement
}

describe('AuditListView', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    message.error.mockReset()
    api.searchAudit.mockResolvedValue(page([auditRow()]))
    api.listTokens.mockResolvedValue([{ id: 1, userName: '张三', tokenPrefix: 'hub_abcd' }])
    api.listDatasources.mockResolvedValue([{ id: 1, code: 'order-db', name: '订单库', env: 'prod' }])
    api.listTools.mockResolvedValue(['list_datasources', 'sql_query', 'foo_bar'])
    api.getAuditSummary.mockResolvedValue({ total: 7, success: 3, rejected: 2, denied: 1, error: 1 })
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    document.body.innerHTML = ''
  })

  it('queries last 24 hours by default', async () => {
    const before = Date.now()
    await mountList()
    expect(api.searchAudit).toHaveBeenCalledTimes(1)
    const q = api.searchAudit.mock.calls[0][0]
    expect(q.page).toBe(1)
    expect(q.size).toBe(50)
    expect(q.from).toMatch(/Z$/)
    const day = 24 * 3600 * 1000
    expect(Math.abs(new Date(q.from).getTime() - (before - day))).toBeLessThan(60_000)
    // D2：相对时间段只发 from，结束时间由服务端按当前时间算
    expect(Object.keys(q).sort()).toEqual(['from', 'page', 'size'])
  })

  describe('relative ranges', () => {
    afterEach(() => vi.useRealTimers())

    const query = () => api.searchAudit.mock.calls.at(-1)![0]

    it('slides the default 24h range on each query', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
      await mountList()
      expect(query().to).toBeUndefined()
      expect(query().from).toBe('2026-12-08T00:00:00.000Z')
      vi.setSystemTime(new Date('2026-12-09T02:00:00Z'))
      button('查询').click()
      await flushPromises()
      expect(query().to).toBeUndefined()
      expect(query().from).toBe('2026-12-08T02:00:00.000Z')
    })

    it('D2: paging and page size keep the window of the last query', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
      api.searchAudit.mockResolvedValue(page([auditRow()], 500))
      await mountList()
      vi.setSystemTime(new Date('2026-12-09T01:00:00Z'))
      ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
      await flushPromises()
      expect(query()).toMatchObject({ page: 2, from: '2026-12-08T00:00:00.000Z' })
      expect(query().to).toBeUndefined()
      ;(document.body.querySelector('.el-pagination .el-select__wrapper') as HTMLElement).click()
      await flushPromises()
      ;([...document.body.querySelectorAll('.el-select-dropdown__item')]
        .find((x) => x.textContent?.includes('200')) as HTMLElement).click()
      await flushPromises()
      expect(query()).toMatchObject({ page: 1, size: 200, from: '2026-12-08T00:00:00.000Z' })
      // 重置重新计算
      button('重置').click()
      await flushPromises()
      expect(query().from).toBe('2026-12-08T01:00:00.000Z')
    })

    it('D2: paging keeps a manual range even after picking a new one without querying', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
      api.searchAudit.mockResolvedValue(page([auditRow()], 500))
      const wrapper = await mountList()
      const picker = wrapper.findComponent(ElDatePicker)
      picker.vm.$emit('update:modelValue', [new Date('2026-12-01T00:00:00Z'), new Date('2026-12-02T00:00:00Z')])
      await flushPromises()
      button('查询').click()
      await flushPromises()
      picker.vm.$emit('update:modelValue', [new Date('2026-12-05T00:00:00Z'), new Date('2026-12-06T00:00:00Z')])
      await flushPromises()
      ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
      await flushPromises()
      expect(query()).toMatchObject({ page: 2, from: '2026-12-01T00:00:00.000Z', to: '2026-12-02T00:00:00.000Z' })
    })

    it('slides a chosen shortcut', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
      await mountList()
      ;(document.body.querySelector('.el-date-editor') as HTMLElement).dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
      ;(document.body.querySelector('.el-date-editor input') as HTMLElement).focus()
      await flushPromises()
      const sc = [...document.body.querySelectorAll('.el-picker-panel__shortcut')]
        .find((x) => x.textContent?.trim() === '最近 1 小时') as HTMLElement
      sc.click()
      await flushPromises()
      button('查询').click()
      await flushPromises()
      expect(query().from).toBe('2026-12-08T23:00:00.000Z')
      vi.setSystemTime(new Date('2026-12-09T03:00:00Z'))
      button('查询').click()
      await flushPromises()
      expect(query().to).toBeUndefined()
      expect(query().from).toBe('2026-12-09T02:00:00.000Z')
    })

    it('refuses to query when the start is after the end, even within the same day', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-11T00:00:00Z'))
      const wrapper = await mountList()
      const calls = api.searchAudit.mock.calls.length
      const summaries = api.getAuditSummary.mock.calls.length
      wrapper.findComponent(ElDatePicker).vm.$emit('update:modelValue', [
        new Date('2026-12-10T10:30:00Z'), new Date('2026-12-10T09:15:00Z'),
      ])
      await flushPromises()
      button('查询').click()
      await flushPromises()
      expect(message.error).toHaveBeenCalledWith('开始时间不能晚于结束时间')
      expect(api.searchAudit.mock.calls.length).toBe(calls)
      expect(api.getAuditSummary.mock.calls.length).toBe(summaries)
      // 翻页仍沿用上次成功查询的条件，不会带上颠倒的范围
      expect(api.searchAudit.mock.calls.every((c) => !c[0].to || c[0].from <= c[0].to)).toBe(true)
    })

    it('keeps a manually picked range fixed', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
      const wrapper = await mountList()
      wrapper.findComponent(ElDatePicker).vm.$emit('update:modelValue', [
        new Date('2026-12-01T00:00:00Z'), new Date('2026-12-02T00:00:00Z'),
      ])
      await flushPromises()
      vi.setSystemTime(new Date('2026-12-09T05:00:00Z'))
      button('查询').click()
      await flushPromises()
      expect(query().from).toBe('2026-12-01T00:00:00.000Z')
      expect(query().to).toBe('2026-12-02T00:00:00.000Z')
    })
  })

  it('renders row values, env label and time', async () => {
    const wrapper = await mountList()
    const text = wrapper.find('tbody tr').text()
    expect(text).toContain('2026-12-09 10:03:04')
    expect(text).toContain('张三')
    expect(text).toContain('sql_query')
    expect(text).toContain('order-db')
    expect(text).toContain('生产')
    expect(text).toContain('12')
    expect(text).toContain('成功')
  })

  it('renders outcome labels and rule', async () => {
    api.searchAudit.mockResolvedValue(page([
      auditRow({ id: 1, outcome: 'REJECTED', rule: 'STATEMENT_TYPE' }),
      auditRow({ id: 2, outcome: 'DENIED' }),
      auditRow({ id: 3, outcome: 'ERROR', errorMessage: 'x' }),
    ]))
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].text()).toContain('护栏拒绝')
    expect(rows[0].text()).toContain('STATEMENT_TYPE')
    expect(rows[0].find('.hub-outcome-tag.is-warn').exists()).toBe(true)
    expect(rows[1].text()).toContain('无权限')
    expect(rows[1].find('.hub-outcome-tag.is-denied').exists()).toBe(true)
    expect(rows[2].text()).toContain('出错')
    expect(rows[2].find('.hub-outcome-tag.is-danger').exists()).toBe(true)
  })

  it('colors the success tag with is-ok', async () => {
    const wrapper = await mountList()
    const tag = wrapper.find('tbody tr .hub-outcome-tag')
    expect(tag.text()).toBe('成功')
    expect(tag.classes()).toContain('is-ok')
  })

  it('truncates long statements in the table', async () => {
    const long = 'select ' + 'a'.repeat(5000)
    api.searchAudit.mockResolvedValue(page([auditRow({ statement: long })]))
    const wrapper = await mountList()
    const cell = wrapper.find('tbody td .stmt-cell')
    expect(cell.classes()).toContain('ellipsis')
    expect(cell.classes()).toContain('hub-mono')
    expect(cell.attributes('title')).toBe(long)
  })

  it('changes page size and refetches', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow()], 500))
    await mountList()
    ;(document.body.querySelector('.el-pagination .el-select__wrapper') as HTMLElement).click()
    await flushPromises()
    const opt = [...document.body.querySelectorAll('.el-select-dropdown__item')]
      .find((x) => x.textContent?.includes('200')) as HTMLElement
    opt.click()
    await flushPromises()
    const last = api.searchAudit.mock.calls.at(-1)![0]
    expect(last.size).toBe(200)
    expect(last.page).toBe(1)
  })

  it('shows total and goes to the requested page', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow()], 120))
    const wrapper = await mountList()
    expect(wrapper.find('.el-pagination').text()).toContain('120')
    ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
    await flushPromises()
    expect(api.searchAudit.mock.calls.at(-1)![0].page).toBe(2)
  })

  it('searches by the pasted request ID, keeps the first ID while paging and resets both', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow({ id: 123 })], 120))
    const wrapper = await mountList()
    const input = wrapper.get('input[aria-label="请求编号"]')
    const requestId = auditRow().requestId!
    await input.setValue('  ' + requestId + '  ')
    await input.trigger('keydown.enter')
    await flushPromises()
    const latest = () => api.searchAudit.mock.calls.at(-1)![0]
    expect(latest()).toMatchObject({ requestId, page: 1 })
    expect(latest().maxId).toBeUndefined()
    await input.setValue('')
    await wrapper.get('.el-pagination .btn-next').trigger('click')
    await flushPromises()
    expect(latest()).toMatchObject({ requestId, maxId: 123, page: 2 })
    button('重置').click()
    await flushPromises()
    expect(latest().requestId).toBeUndefined()
    expect(latest().maxId).toBeUndefined()
    expect(latest().page).toBe(1)
  })

  it('reports an incomplete request ID before querying and leaves the previous results intact', async () => {
    const wrapper = await mountList()
    await wrapper.get('input[aria-label="请求编号"]').setValue(auditRow().requestId!.slice(0, -1))
    button('查询').click()
    await flushPromises()
    expect(message.error).toHaveBeenCalledWith(expect.stringContaining('完整的请求编号'))
    expect(api.searchAudit).toHaveBeenCalledTimes(1)
    expect(api.getAuditSummary).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('张三')
  })

  it('explains the time filter when a request is missing and clears the hint on reset', async () => {
    api.searchAudit.mockResolvedValue(page([]))
    const wrapper = await mountList()
    const input = wrapper.get('input[aria-label="请求编号"]')
    await input.setValue(auditRow().requestId!.toUpperCase())
    button('查询').click()
    await flushPromises()
    await input.setValue('')
    expect(wrapper.text()).toContain('请检查请求编号和时间范围')
    button('重置').click()
    await flushPromises()
    expect(wrapper.text()).toContain('暂无审计记录')
    expect(wrapper.text()).not.toContain('请检查请求编号和时间范围')
  })

  it('hides rows from the previous search on failure and retries the submitted filters', async () => {
    const wrapper = await mountList()
    const id = auditRow().requestId!
    await wrapper.get('input[aria-label="请求编号"]').setValue(id)
    api.searchAudit.mockRejectedValueOnce(new Error('offline'))
    button('查询').click()
    await flushPromises()
    expect(wrapper.text()).not.toContain('张三')
    expect(wrapper.text()).toContain('审计记录加载失败')
    button('重试').click()
    await flushPromises()
    expect(api.searchAudit.mock.calls.at(-1)![0].requestId).toBe(id)
    expect(wrapper.text()).toContain('张三')
  })

  it('sends selected filters and resets to page 1 on query', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow()], 120))
    await mountList()
    ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
    await flushPromises()
    // 选择结果筛选
    const outcome = document.body.querySelector('[data-test="outcome"] .el-select__wrapper') as HTMLElement
    outcome.click()
    await flushPromises()
    const opt = [...document.body.querySelectorAll('.el-select-dropdown__item')]
      .find((x) => x.textContent?.trim() === '护栏拒绝') as HTMLElement
    opt.click()
    await flushPromises()
    button('查询').click()
    await flushPromises()
    const last = api.searchAudit.mock.calls.at(-1)![0]
    expect(last.outcome).toBe('REJECTED')
    expect(last.page).toBe(1)
  })

  it('H3: paging uses the filters of the last query, not ones changed since', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow()], 120))
    await mountList()
    const outcome = document.body.querySelector('[data-test="outcome"] .el-select__wrapper') as HTMLElement
    outcome.click()
    await flushPromises()
    ;([...document.body.querySelectorAll('.el-select-dropdown__item')]
      .find((x) => x.textContent?.trim() === '出错') as HTMLElement).click()
    await flushPromises()
    ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
    await flushPromises()
    const last = api.searchAudit.mock.calls.at(-1)![0]
    expect(last.page).toBe(2)
    expect(last.outcome).toBeUndefined()
    button('查询').click()
    await flushPromises()
    expect(api.searchAudit.mock.calls.at(-1)![0]).toMatchObject({ page: 1, outcome: 'ERROR' })
  })

  it('resets filters', async () => {
    await mountList()
    const outcome = document.body.querySelector('[data-test="outcome"] .el-select__wrapper') as HTMLElement
    outcome.click()
    await flushPromises()
    ;([...document.body.querySelectorAll('.el-select-dropdown__item')]
      .find((x) => x.textContent?.trim() === '出错') as HTMLElement).click()
    await flushPromises()
    button('重置').click()
    await flushPromises()
    const last = api.searchAudit.mock.calls.at(-1)![0]
    expect(last.outcome).toBeUndefined()
    expect(last.page).toBe(1)
  })

  it('populates filter options from tokens and datasources', async () => {
    await mountList()
    expect(api.listTokens).toHaveBeenCalledTimes(1)
    expect(api.listDatasources).toHaveBeenCalledTimes(1)
    ;(document.body.querySelector('[data-test="token"] .el-select__wrapper') as HTMLElement).click()
    await flushPromises()
    const labels = [...document.body.querySelectorAll('.el-select-dropdown__item')].map((x) => x.textContent?.trim())
    expect(labels).toContain('张三（hub_abcd）')
  })

  // 打开工具筛选的下拉，返回其中的选项文字
  async function toolOptions(): Promise<string[]> {
    ;(document.body.querySelector('[data-test="tool"] .el-select__wrapper') as HTMLElement).click()
    await flushPromises()
    // 按输入框的 aria-controls 找到这个下拉框自己的选项列表，页面上还有其他下拉框
    const listId = document.body.querySelector('[data-test="tool"] input')!.getAttribute('aria-controls')!
    const list = document.getElementById(listId)
    return [...(list?.querySelectorAll('.el-select-dropdown__item') ?? [])].map((x) => x.textContent?.trim() ?? '')
  }

  it('loads the tool filter options from the server once', async () => {
    await mountList()
    expect(api.listTools).toHaveBeenCalledTimes(1)
    expect(await toolOptions()).toEqual(['list_datasources', 'sql_query', 'foo_bar'])
  })

  it('shows the error and leaves the tool options empty when tools fail to load', async () => {
    const { ApiError } = await import('../../../api/http')
    api.listTools.mockRejectedValue(new ApiError(500, 'X', '工具加载失败'))
    const wrapper = await mountList()
    expect(message.error).toHaveBeenCalledWith({ message: '工具加载失败', grouping: true })
    expect(await toolOptions()).toEqual([])
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
  })

  it('still works and shows the error when option lists fail', async () => {
    const { ApiError } = await import('../../../api/http')
    api.listTokens.mockRejectedValue(new ApiError(500, 'X', '令牌加载失败'))
    const wrapper = await mountList()
    expect(message.error).toHaveBeenCalledWith({ message: '令牌加载失败', grouping: true })
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
  })

  it('shows search errors', async () => {
    const { ApiError } = await import('../../../api/http')
    api.searchAudit.mockRejectedValue(new ApiError(400, 'BAD', '时间范围不合法'))
    await mountList()
    expect(message.error).toHaveBeenCalledWith({ message: '时间范围不合法', grouping: true })
  })

  it('ignores stale responses', async () => {
    let resolveFirst!: (p: Page<AuditView>) => void
    api.searchAudit.mockReturnValueOnce(new Promise((r) => { resolveFirst = r }))
    api.searchAudit.mockResolvedValueOnce(page([auditRow({ id: 2, userName: '新结果' })]))
    const wrapper = await mountList()
    button('查询').click()
    await flushPromises()
    resolveFirst(page([auditRow({ id: 1, userName: '旧结果' })]))
    await flushPromises()
    expect(wrapper.text()).toContain('新结果')
    expect(wrapper.text()).not.toContain('旧结果')
  })

  it('opens the detail drawer with the full statement on row click', async () => {
    const long = 'select ' + 'b'.repeat(5000)
    api.searchAudit.mockResolvedValue(page([auditRow({ statement: long })]))
    const wrapper = await mountList()
    await wrapper.find('tbody tr').trigger('click')
    await flushPromises()
    const stmt = document.body.querySelector('.el-drawer .audit-text.stmt') as HTMLElement
    expect(stmt.textContent).toBe(long)
  })

  it('keeps the 结果 column fixed to the right', async () => {
    const wrapper = await mountList()
    const fixed = wrapper.findAll('th.el-table-fixed-column--right').map((h) => h.text())
    expect(fixed.some((t) => t.includes('结果'))).toBe(true)
  })

  it('shows the duration with its unit in the cell', async () => {
    const wrapper = await mountList()
    const cells = wrapper.findAll('.el-table__body tr td').map((td) => td.text())
    expect(cells).toContain('12 ms')
  })

  it('merges the table into five columns: time, call, datasource, duration, outcome', async () => {
    const wrapper = await mountList()
    const headers = wrapper.findAll('.el-table__header-wrapper th')
    // 可见表头五项；最后一列「详情」的表头只给读屏用
    const visible = headers.filter((h) => h.find('.sr-only').exists() === false).map((h) => h.text()).filter((t) => t !== '')
    expect(visible).toEqual(['时间', '调用', '数据源', '耗时', '结果'])
    const hidden = headers.map((h) => h.find('.sr-only')).filter((x) => x.exists())
    expect(hidden.map((x) => x.text())).toEqual(['操作'])
  })

  it('D11: each row has a 详情 button that opens the drawer', async () => {
    const long = 'select ' + 'c'.repeat(100)
    api.searchAudit.mockResolvedValue(page([auditRow({ statement: long })]))
    const wrapper = await mountList()
    const btn = wrapper.findAll('tbody tr').at(0)!.findAll('button').find((b) => b.text() === '详情')!
    await btn.trigger('click')
    await flushPromises()
    const stmt = document.body.querySelector('.el-drawer .audit-text.stmt') as HTMLElement
    expect(stmt.textContent).toBe(long)
  })

  it('shows 使用者 · 工具 under the statement in the call column', async () => {
    const wrapper = await mountList()
    const cell = wrapper.find('tbody td .call-meta')
    expect(cell.text()).toBe('张三 · sql_query')
  })

  it('shows the account a call belongs to next to the user name; standalone tokens stay plain', async () => {
    api.searchAudit.mockResolvedValue(page([
      auditRow({ id: 1, adminId: 5, adminName: '李四' }),
      auditRow({ id: 2 }),
    ]))
    const wrapper = await mountList()
    const metas = wrapper.findAll('tbody td .call-meta').map((m) => m.text())
    expect(metas).toEqual(['张三（账号：李四） · sql_query', '张三 · sql_query'])
  })

  it('shows a dash for a call without user', async () => {
    api.searchAudit.mockResolvedValue(page([auditRow({ userName: null, statement: null })]))
    const wrapper = await mountList()
    expect(wrapper.find('tbody td .call-meta').text()).toBe('- · sql_query')
    expect(wrapper.find('tbody td .stmt-cell').text()).toBe('-')
  })

  it('paints production datasources red and others plain', async () => {
    api.searchAudit.mockResolvedValue(page([
      auditRow({ id: 1, datasourceCode: 'order-db', env: 'prod' }),
      auditRow({ id: 2, datasourceCode: 'order-test', env: 'test' }),
    ]))
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].find('.ds-code').text()).toBe('order-db')
    expect(rows[0].find('.ds-code').classes()).toContain('is-prod')
    expect(rows[0].find('.ds-code').classes()).toContain('hub-mono')
    expect(rows[1].find('.ds-code').text()).toBe('order-test')
    expect(rows[1].find('.ds-code').classes()).not.toContain('is-prod')
    expect(rows[1].text()).toContain('测试')
  })

  it('a failed load says so and can be retried, instead of looking empty', async () => {
    api.searchAudit.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('审计记录加载失败')
    expect(wrapper.text()).not.toContain('暂无审计记录')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(api.searchAudit).toHaveBeenCalledTimes(2)
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    expect(wrapper.text()).not.toContain('审计记录加载失败')
  })

  describe('page header summary', () => {
    afterEach(() => vi.useRealTimers())

    const summaryText = () => document.body.querySelector('.hub-page-header__summary')?.textContent?.trim()

    it('shows the page title and today\'s counts', async () => {
      await mountList()
      expect(document.body.querySelector('.hub-page-header__title')?.textContent?.trim()).toBe('审计')
      expect(summaryText()).toBe('今天 调用 7 · 被拒绝 2 · 出错 1')
    })

    it('asks for today from UTC midnight without an end, before and after midnight', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      // 上海时间已是 12 月 10 日 07:59，UTC 仍是 12 月 9 日
      vi.setSystemTime(new Date('2026-12-09T23:59:00Z'))
      await mountList()
      expect(api.getAuditSummary).toHaveBeenCalledTimes(1)
      expect(api.getAuditSummary.mock.calls[0][0]).toEqual({ from: '2026-12-09T00:00:00.000Z' })
      // 跨过 UTC 零点后点查询，概况换成新的一天
      vi.setSystemTime(new Date('2026-12-10T00:01:00Z'))
      button('查询').click()
      await flushPromises()
      expect(api.getAuditSummary).toHaveBeenCalledTimes(2)
      expect(api.getAuditSummary.mock.calls[1][0]).toEqual({ from: '2026-12-10T00:00:00.000Z' })
    })

    it('keeps the summary line in place before it loads, so the page does not jump', async () => {
      api.getAuditSummary.mockReturnValueOnce(new Promise(() => {}))
      await mountList()
      const line = document.body.querySelector('.hub-page-header__summary') as HTMLElement
      expect(line).not.toBeNull()
      expect(line.textContent?.trim()).toBe('')
      expect(line.classList).toContain('audit-summary')
    })

    it('explains that today starts at UTC midnight', async () => {
      await mountList()
      expect(document.body.querySelector('.hub-page-header__summary')?.getAttribute('title')).toBe('今天按 UTC 0 点起算')
    })

    it('refreshes on reset', async () => {
      await mountList()
      api.getAuditSummary.mockResolvedValue({ total: 9, success: 4, rejected: 3, denied: 1, error: 1 })
      button('重置').click()
      await flushPromises()
      expect(api.getAuditSummary).toHaveBeenCalledTimes(2)
      expect(summaryText()).toBe('今天 调用 9 · 被拒绝 3 · 出错 1')
    })

    it('does not refresh when paging', async () => {
      api.searchAudit.mockResolvedValue(page([auditRow()], 120))
      await mountList()
      ;(document.body.querySelector('.el-pagination .btn-next') as HTMLElement).click()
      await flushPromises()
      expect(api.getAuditSummary).toHaveBeenCalledTimes(1)
    })

    it('hides the summary quietly when it fails and keeps the list', async () => {
      const { ApiError } = await import('../../../api/http')
      api.getAuditSummary.mockRejectedValueOnce(new ApiError(500, 'X', '概况失败'))
      const wrapper = await mountList()
      // 概况行保留占位，只是没有内容
      expect(summaryText()).toBe('')
      expect(message.error).not.toHaveBeenCalled()
      expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    })

    it('ignores a stale summary response', async () => {
      let resolveFirst!: (v: unknown) => void
      api.getAuditSummary.mockReturnValueOnce(new Promise((r) => { resolveFirst = r }))
      api.getAuditSummary.mockResolvedValueOnce({ total: 1, success: 1, rejected: 0, denied: 0, error: 0 })
      await mountList()
      button('查询').click()
      await flushPromises()
      resolveFirst({ total: 99, success: 0, rejected: 99, denied: 0, error: 0 })
      await flushPromises()
      expect(summaryText()).toBe('今天 调用 1 · 被拒绝 0 · 出错 0')
    })
  })

  it('keeps one range picker with shortcuts on wide screens', async () => {
    const wrapper = await mountList()
    const pickers = wrapper.findAllComponents(ElDatePicker)
    expect(pickers).toHaveLength(1)
    expect(pickers[0].props('type')).toBe('datetimerange')
    expect((pickers[0].props('shortcuts') as unknown[]).length).toBe(3)
    expect(document.body.querySelector('[data-test="preset"]')).toBeNull()
  })

  it('puts all filters in the filter bar', async () => {
    await mountList()
    const bar = document.body.querySelector('.hub-filter-bar') as HTMLElement
    expect(bar).not.toBeNull()
    expect(bar.querySelector('.el-date-editor')).not.toBeNull()
    expect(bar.querySelector('input[aria-label="请求编号"]')).not.toBeNull()
    for (const k of ['token', 'datasource', 'tool', 'outcome']) {
      expect(bar.querySelector(`[data-test="${k}"]`)).not.toBeNull()
    }
  })

  describe('compact (600 px) row cards', () => {
    const setWidth = (w: number) => {
      Object.defineProperty(window, 'innerWidth', { configurable: true, value: w })
      window.dispatchEvent(new Event('resize'))
    }
    beforeEach(() => setWidth(600))
    afterEach(() => setWidth(1024))

    const query = () => api.searchAudit.mock.calls.at(-1)![0]

    it('supports request ID lookup on narrow screens', async () => {
      const wrapper = await mountList()
      const id = auditRow().requestId!
      await wrapper.get('input[aria-label="请求编号"]').setValue(id)
      button('查询').click()
      await flushPromises()
      expect(query().requestId).toBe(id)
      button('重置').click()
      await flushPromises()
      expect((wrapper.get('input[aria-label="请求编号"]').element as HTMLInputElement).value).toBe('')
    })

    it('splits the range into separate start and end pickers without shortcuts', async () => {
      const wrapper = await mountList()
      const bar = document.body.querySelector('.hub-filter-bar') as HTMLElement
      expect(bar.querySelectorAll('.el-date-editor')).toHaveLength(2)
      expect(bar.querySelector('.el-date-editor--datetimerange')).toBeNull()
      const pickers = wrapper.findAllComponents(ElDatePicker)
      expect(pickers.map((p) => p.props('type'))).toEqual(['datetime', 'datetime'])
      expect(pickers.every((p) => !(p.props('shortcuts') as unknown[] | undefined)?.length)).toBe(true)
      expect(bar.querySelector('[data-test="preset"]')).not.toBeNull()
    })

    describe('with a fixed clock', () => {
      afterEach(() => vi.useRealTimers())

      it('makes the range manual once the start time is picked', async () => {
        vi.useFakeTimers({ toFake: ['Date'] })
        vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
        const wrapper = await mountList()
        const [start] = wrapper.findAllComponents(ElDatePicker)
        start.vm.$emit('update:modelValue', new Date('2026-12-08T12:00:00Z'))
        await flushPromises()
        vi.setSystemTime(new Date('2026-12-09T05:00:00Z'))
        button('查询').click()
        await flushPromises()
        // 手选后不再滑动：发 from 和原来的结束时间
        expect(query().from).toBe('2026-12-08T12:00:00.000Z')
        expect(query().to).toBe('2026-12-09T00:00:00.000Z')
      })

      it('keeps the start when the end time is picked and sends both', async () => {
        vi.useFakeTimers({ toFake: ['Date'] })
        vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
        const wrapper = await mountList()
        const [, end] = wrapper.findAllComponents(ElDatePicker)
        end.vm.$emit('update:modelValue', new Date('2026-12-08T20:00:00Z'))
        await flushPromises()
        button('查询').click()
        await flushPromises()
        expect(query()).toMatchObject({ from: '2026-12-08T00:00:00.000Z', to: '2026-12-08T20:00:00.000Z' })
      })

      it('sends only from after choosing a preset', async () => {
        vi.useFakeTimers({ toFake: ['Date'] })
        vi.setSystemTime(new Date('2026-12-09T00:00:00Z'))
        const wrapper = await mountList()
        wrapper.findAllComponents(ElDatePicker)[0].vm.$emit('update:modelValue', new Date('2026-12-01T00:00:00Z'))
        await flushPromises()
        ;(document.body.querySelector('[data-test="preset"] .el-select__wrapper') as HTMLElement).click()
        await flushPromises()
        // 按输入框的 aria-controls 找这个下拉框自己的选项，前面用例留下的下拉框里也有同名选项
        const listId = document.body.querySelector('[data-test="preset"] input')!.getAttribute('aria-controls')!
        ;([...document.getElementById(listId)!.querySelectorAll('.el-select-dropdown__item')]
          .find((x) => x.textContent?.trim() === '最近 1 小时') as HTMLElement).click()
        await flushPromises()
        expect(document.body.querySelector('[data-test="preset"]')?.textContent).toContain('最近 1 小时')
        button('查询').click()
        await flushPromises()
        expect(query().from).toBe('2026-12-08T23:00:00.000Z')
        expect(query().to).toBeUndefined()
        // 之后每次查询按当前时间滑动
        vi.setSystemTime(new Date('2026-12-09T03:00:00Z'))
        button('查询').click()
        await flushPromises()
        expect(query().from).toBe('2026-12-09T02:00:00.000Z')
        expect(query().to).toBeUndefined()
      })
    })

    it('does not let the end date go before the start date', async () => {
      const wrapper = await mountList()
      const [start, end] = wrapper.findAllComponents(ElDatePicker)
      start.vm.$emit('update:modelValue', new Date(2026, 11, 5, 15, 0))
      await flushPromises()
      const disabled = end.props('disabledDate') as (d: Date) => boolean
      expect(disabled(new Date(2026, 11, 4))).toBe(true)
      expect(disabled(new Date(2026, 11, 5))).toBe(false)
      expect(disabled(new Date(2026, 11, 6))).toBe(false)
    })

    it('does not let the start date go after the end date', async () => {
      const wrapper = await mountList()
      const [start, end] = wrapper.findAllComponents(ElDatePicker)
      end.vm.$emit('update:modelValue', new Date(2026, 11, 5, 9, 0))
      await flushPromises()
      const disabled = start.props('disabledDate') as (d: Date) => boolean
      expect(disabled(new Date(2026, 11, 4))).toBe(false)
      expect(disabled(new Date(2026, 11, 5))).toBe(false)
      expect(disabled(new Date(2026, 11, 6))).toBe(true)
    })

    describe('keeps start before end', () => {
      afterEach(() => vi.useRealTimers())

      it('moves the end along when the start is set after it', async () => {
        vi.useFakeTimers({ toFake: ['Date'] })
        vi.setSystemTime(new Date('2026-12-11T00:00:00Z'))
        const wrapper = await mountList()
        const [start] = wrapper.findAllComponents(ElDatePicker)
        start.vm.$emit('update:modelValue', new Date('2026-12-13T00:00:00Z'))
        await flushPromises()
        button('查询').click()
        await flushPromises()
        expect(query()).toMatchObject({ from: '2026-12-13T00:00:00.000Z', to: '2026-12-13T00:00:00.000Z' })
      })

      it('moves the start along when the end is set before it, even within the same day', async () => {
        vi.useFakeTimers({ toFake: ['Date'] })
        vi.setSystemTime(new Date('2026-12-11T00:00:00Z'))
        const wrapper = await mountList()
        const [start, end] = wrapper.findAllComponents(ElDatePicker)
        start.vm.$emit('update:modelValue', new Date('2026-12-10T10:30:00Z'))
        await flushPromises()
        end.vm.$emit('update:modelValue', new Date('2026-12-10T09:15:00Z'))
        await flushPromises()
        button('查询').click()
        await flushPromises()
        expect(query()).toMatchObject({ from: '2026-12-10T09:15:00.000Z', to: '2026-12-10T09:15:00.000Z' })
      })
    })

    it('opens the drawer at full width', async () => {
      const wrapper = await mountList()
      await wrapper.find('.audit-card').trigger('click')
      await flushPromises()
      const drawer = document.body.querySelector('.el-drawer') as HTMLElement
      expect(drawer.style.width).toBe('100%')
    })

    it('renders a card per row instead of the table', async () => {
      api.searchAudit.mockResolvedValue(page([
        auditRow({ id: 1 }),
        auditRow({ id: 2, outcome: 'DENIED', datasourceCode: 'cfg', env: 'dev' }),
      ]))
      const wrapper = await mountList()
      expect(wrapper.find('.el-table').exists()).toBe(false)
      const cards = wrapper.findAll('.audit-card')
      expect(cards).toHaveLength(2)
      expect(cards[0].find('.stmt-cell').text()).toBe('select 1')
      expect(cards[0].find('.call-meta').text()).toContain('张三 · sql_query')
      expect(cards[0].find('.ds-code.is-prod').text()).toBe('order-db')
      expect(cards[0].text()).toContain('12 ms')
      expect(cards[0].find('.hub-outcome-tag.is-ok').exists()).toBe(true)
      expect(cards[1].find('.hub-outcome-tag.is-denied').exists()).toBe(true)
    })

    it('cards also show the account a call belongs to', async () => {
      api.searchAudit.mockResolvedValue(page([
        auditRow({ id: 1, adminId: 5, adminName: '李四' }),
        auditRow({ id: 2 }),
      ]))
      const wrapper = await mountList()
      const metas = wrapper.findAll('.audit-card .call-meta').map((m) => m.text())
      expect(metas).toEqual(['张三（账号：李四） · sql_query', '张三 · sql_query'])
    })

    it('opens the drawer when a card is clicked', async () => {
      api.searchAudit.mockResolvedValue(page([auditRow({ statement: 'select 42' })]))
      const wrapper = await mountList()
      await wrapper.find('.audit-card').trigger('click')
      await flushPromises()
      const stmt = document.body.querySelector('.el-drawer .audit-text.stmt') as HTMLElement
      expect(stmt.textContent).toBe('select 42')
    })

    it('keeps a reachable 详情 button on each card', async () => {
      api.searchAudit.mockResolvedValue(page([auditRow({ statement: 'select 43' })]))
      const wrapper = await mountList()
      const btn = wrapper.find('.audit-card').findAll('button').find((b) => b.text() === '详情')!
      expect(btn).toBeTruthy()
      await btn.trigger('click')
      await flushPromises()
      const stmt = document.body.querySelector('.el-drawer .audit-text.stmt') as HTMLElement
      expect(stmt.textContent).toBe('select 43')
    })

    it('shows the empty text when there are no rows', async () => {
      api.searchAudit.mockResolvedValue(page([]))
      const wrapper = await mountList()
      expect(wrapper.text()).toContain('暂无审计记录')
    })

    it('shows the load failure with a retry instead of the empty text', async () => {
      api.searchAudit.mockRejectedValueOnce(new Error('boom'))
      const wrapper = await mountList()
      expect(wrapper.text()).toContain('审计记录加载失败')
      expect(wrapper.text()).not.toContain('暂无审计记录')
      await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
      await flushPromises()
      expect(wrapper.findAll('.audit-card')).toHaveLength(1)
    })
  })

  it('marks write rows with a 写 tag: sql_execute or a write statement kind', async () => {
    api.searchAudit.mockResolvedValue(page([
      auditRow({ id: 1, tool: 'sql_query' }),
      auditRow({ id: 2, tool: 'sql_execute', statementKind: null, outcome: 'REJECTED' }),
      auditRow({ id: 3, tool: 'sql_query', statementKind: 'UPDATE' }),
    ]))
    const wrapper = await mountList()
    const tags = wrapper.findAll('tbody tr').map((r) => r.find('.hub-write-tag').exists())
    expect(tags).toEqual([false, true, true])
  })

  it('sends writeOnly=true only when 只看写操作 is on', async () => {
    const wrapper = await mountList()
    expect(api.searchAudit.mock.calls[0][0]).not.toHaveProperty('writeOnly')
    await wrapper.find('[data-test="write-only"]').trigger('click')
    api.searchAudit.mockClear()
    button('查询').click()
    await flushPromises()
    expect(api.searchAudit.mock.calls[0][0]).toMatchObject({ writeOnly: 'true' })
  })
})
