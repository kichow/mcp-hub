import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '../../../api/http'
import { account } from '../../../session'
import { deferred } from '../../../__tests__/deferred'
import { mysql, view } from '../../datasource/__tests__/fixtures'
import { tokenRow } from './fixtures'

const api = vi.hoisted(() => ({
  listTokens: vi.fn(),
  createToken: vi.fn(),
  updateToken: vi.fn(),
  setTokenEnabled: vi.fn(),
  getPermissions: vi.fn(),
  putPermissions: vi.fn(),
  getDatasourceSchemas: vi.fn(),
  setTokenAdmin: vi.fn(),
  listAdmins: vi.fn(),
  listDatasources: vi.fn(),
  listConnectors: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

import TokenListView from '../TokenListView.vue'
import IssuedTokenDialog from '../IssuedTokenDialog.vue'

function setWidth(width: number) {
  Object.defineProperty(window, 'innerWidth', { configurable: true, value: width })
  window.dispatchEvent(new Event('resize'))
}

// transition 为 false 时用真实的过渡组件，Element Plus 弹层显示后的聚焦逻辑才会执行
async function mountList(realTransition = false) {
  const stubs: Record<string, boolean> = realTransition ? { transition: false } : {}
  const wrapper = mount(TokenListView, { global: { plugins: [ElementPlus], stubs }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

async function mountRoute() {
  const page = { render: () => null }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/tokens', component: TokenListView },
      { path: '/audit', component: page },
      { path: '/login', component: page },
    ],
  })
  await router.push('/tokens')
  const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [ElementPlus, router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router }
}

async function pendingIssue() {
  const created = { token: tokenRow({ id: 9, userName: '戊' }), rawToken: 'synthetic-token', clientConfig: {} }
  const request = deferred<typeof created>()
  api.createToken.mockReturnValueOnce(request.promise)
  button('+发放令牌').click()
  await flushPromises()
  const input = document.body.querySelector<HTMLInputElement>('input[placeholder="使用者姓名"]')!
  input.value = '戊'
  input.dispatchEvent(new Event('input'))
  await flushPromises()
  button('确定').click()
  await flushPromises()
  expect(api.createToken).toHaveBeenCalledOnce()
  button('取消').click()
  await flushPromises()
  return () => request.resolve(created)
}

// 等弹层过渡结束：jsdom 下过渡时长为 0，靠 requestAnimationFrame 收尾
async function settle() {
  await flushPromises()
  await new Promise((r) => setTimeout(r, 100))
  await flushPromises()
}

function key(el: Element, name: string) {
  el.dispatchEvent(new KeyboardEvent('keydown', { key: name, code: name, bubbles: true, cancelable: true }))
}

function button(text: string): HTMLButtonElement {
  // 关闭的授权抽屉也会渲染页脚，避免误点它的「取消」。
  const selector = text === '取消' || text === '确定' ? '.el-dialog__footer button' : 'button'
  const b = [...document.body.querySelectorAll<HTMLButtonElement>(selector)].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b
}

// 「···」菜单里的项：菜单内容挂在 body 下，按行的顺序排列
function menuItems(): HTMLElement[] {
  return [...document.body.querySelectorAll<HTMLElement>('.el-dropdown-menu__item')]
}

describe('TokenListView', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    setWidth(1280)
    account.me = { id: 1, username: 'admin', displayName: 'admin', role: 'ADMIN' } as never
    api.getPermissions.mockResolvedValue({ version: 1, items: [] })
    api.listAdmins.mockResolvedValue([])
    api.listTokens.mockResolvedValue([
      tokenRow({ id: 1, userName: '甲', remark: 'Cursor', grantCount: 3 }),
      tokenRow({ id: 2, userName: '乙', expiresAt: '2020-01-01T00:00:00Z', grantCount: 0 }),
      tokenRow({ id: 3, userName: '丙', enabled: false, grantCount: 1 }),
    ])
    api.listDatasources.mockResolvedValue([])
    api.listConnectors.mockResolvedValue([])
  })
  afterEach(() => {
    vi.restoreAllMocks()
    setWidth(1024)
    document.body.innerHTML = ''
  })

  it('page header: title, summary and the only primary button', async () => {
    const wrapper = await mountList()
    expect(wrapper.find('.hub-page-header__title').text()).toBe('令牌')
    expect(wrapper.find('.hub-page-header__summary').text()).toBe('共 3 个，1 个可用')
    expect(wrapper.find('.hub-page-header__actions').text()).toContain('+ 发放令牌')
  })

  it('user column: name plus a small line of remark and grant count', async () => {
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].find('.token-user__name').text()).toBe('甲')
    expect(rows[0].find('.token-user__meta').text()).toBe('Cursor · 已授权 3 个数据源')
    // 没有备注时只显示后半句
    expect(rows[1].find('.token-user__meta').text()).toBe('已授权 0 个数据源')
  })

  it('token prefix is monospace', async () => {
    const wrapper = await mountList()
    const prefix = wrapper.findAll('tbody tr')[0].find('.hub-mono')
    expect(prefix.text()).toBe('hub_abcd')
  })

  it('three states: 可用 ok, 已过期 warn, 已停用 off', async () => {
    const wrapper = await mountList()
    const dots = wrapper.findAll('tbody tr').map((r) => r.find('.hub-status-dot'))
    expect(dots.map((d) => d.text())).toEqual(['可用', '已过期', '已停用'])
    expect(dots[0].classes()).toContain('is-ok')
    expect(dots[1].classes()).toContain('is-warn')
    expect(dots[2].classes()).toContain('is-off')
  })

  it.each([1280, 600])('excludes unavailable accounts from the usable count at %i px', async (width) => {
    setWidth(width)
    const inactive = { adminId: 5, adminName: '甲', adminActive: false }
    api.listTokens.mockResolvedValue([
      tokenRow({ id: 1, ...inactive }),
      tokenRow({ id: 2, ...inactive, adminName: null }),
      tokenRow({ id: 3, ...inactive, enabled: false }),
      tokenRow({ id: 4, ...inactive, expiresAt: '2020-01-01T00:00:00Z' }),
      tokenRow({ id: 5, adminId: 6, adminName: '乙', adminActive: true }),
      tokenRow({ id: 6, adminId: 7, adminName: '旧版接口' }),
      tokenRow({ id: 7, adminActive: null }),
    ])
    const wrapper = await mountList()
    const dots = wrapper.findAll('.hub-status-dot')
    expect(dots.map(dot => dot.text())).toEqual([
      '账号不可用', '账号不可用', '已停用', '已过期', '可用', '可用', '可用',
    ])
    expect(dots[0].classes()).toContain('is-off')
    expect(wrapper.find('.hub-page-header__summary').text()).toBe('共 7 个，3 个可用')
  })

  it.each([1280, 600])('updates the badge and usable count when a token expires at %i px', async (width) => {
    setWidth(width)
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'] })
    const start = Date.parse('2026-12-01T00:00:00Z')
    vi.setSystemTime(start)
    api.listTokens.mockResolvedValue([
      tokenRow({ id: 1, expiresAt: new Date(start + 1000).toISOString() }),
      tokenRow({ id: 2, expiresAt: new Date(start + 3000).toISOString() }),
      tokenRow({ id: 3, enabled: false, expiresAt: new Date(start + 1000).toISOString() }),
    ])
    const w = await mountList()
    try {
      const states = () => w.findAll('.hub-status-dot').map((dot) => dot.text())
      expect(states()).toEqual(['可用', '可用', '已停用'])
      await vi.advanceTimersByTimeAsync(1000)
      expect(states()).toEqual(['已过期', '可用', '已停用'])
      expect(w.text()).toContain('共 3 个，1 个可用')
      // 模拟电脑休眠，定时器尚未获调度时先恢复标签页。
      vi.setSystemTime(start + 4000)
      document.dispatchEvent(new Event('visibilitychange'))
      await flushPromises()
      expect(states()).toEqual(['已过期', '已过期', '已停用'])
      expect(w.text()).toContain('共 3 个，0 个可用')
      expect(api.listTokens).toHaveBeenCalledOnce()
    } finally {
      w.unmount()
      vi.useRealTimers()
    }
  })

  it('a disabled token that has also expired shows 已停用', async () => {
    api.listTokens.mockResolvedValue([tokenRow({ id: 4, enabled: false, expiresAt: '2020-01-01T00:00:00Z' })])
    const wrapper = await mountList()
    expect(wrapper.find('tbody tr .hub-status-dot').text()).toBe('已停用')
  })

  it('shows never-expire and the expiry time', async () => {
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].text()).toContain('永不过期')
    expect(rows[1].text()).toContain('2020-01-01')
  })

  it('row actions expose 授权 and 编辑; 停用 / 启用 live in the ··· menu', async () => {
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    const texts = rows[0].findAll('button').map((b) => b.text())
    expect(texts).toContain('授权')
    expect(texts).toContain('编辑')
    expect(texts).not.toContain('停用')
    expect(rows[0].find('button[aria-label="更多操作"]').exists()).toBe(true)
    expect(menuItems().map((i) => i.textContent!.trim())).toEqual(['关联账号', '停用', '关联账号', '停用', '关联账号', '启用'])
  })

  it('row actions use the shared row buttons, and 停用 in the ··· menu is marked as danger', async () => {
    const wrapper = await mountList()
    const actions = wrapper.findAll('tbody tr')[0].find('.row-actions')
    expect(actions.findAll('button.row-btn').map((b) => b.text())).toEqual(['授权', '编辑', ''])
    expect(actions.find('button.row-btn.is-more').attributes('aria-label')).toBe('更多操作')
    expect(actions.find('.el-button').exists()).toBe(false)
    const items = menuItems()
    expect(items.map((i) => i.classList.contains('hub-menu-danger'))).toEqual([false, true, false, true, false, false])
  })

  it('row cards use the same row buttons', async () => {
    setWidth(600)
    const wrapper = await mountList()
    const actions = wrapper.findAll('.token-card')[0].find('.row-actions')
    expect(actions.findAll('button.row-btn').map((b) => b.text())).toEqual(['授权', '编辑', ''])
    expect(actions.find('button.row-btn.is-more').exists()).toBe(true)
  })

  it('toggles enabled state from the ··· menu; confirms before disabling', async () => {
    api.setTokenEnabled.mockResolvedValue(undefined)
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    await mountList()
    menuItems()[5].click()
    await flushPromises()
    expect(api.setTokenEnabled).toHaveBeenCalledWith(3, true)
    expect(confirm).not.toHaveBeenCalled()
    menuItems()[1].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalled()
    expect(api.setTokenEnabled).toHaveBeenCalledWith(1, false)
    confirm.mockRestore()
  })

  it('does not disable a token when confirmation outlives the page', async () => {
    const approval = deferred<'confirm'>()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValueOnce(approval.promise as never)
    try {
      const w = await mountList()
      menuItems()[1].click()
      await flushPromises()
      expect(confirm).toHaveBeenCalledOnce()
      w.unmount()
      approval.resolve('confirm')
      await flushPromises()
      expect(api.setTokenEnabled).not.toHaveBeenCalled()
    } finally {
      confirm.mockRestore()
    }
  })

  it.each([true, false])('locks one row while confirming and toggling a revision (enabled=%s)', async (enabled) => {
    const confirmation = deferred<'confirm'>()
    const change = deferred()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValue(confirmation.promise as never)
    api.listTokens.mockResolvedValue([tokenRow({ id: 7, revision: 'r1', enabled }), tokenRow({ id: 8 })])
    api.setTokenEnabled.mockReturnValue(change.promise)
    const w = await mountList()
    const menu = w.findComponent({ name: 'ElDropdown' })
    const more = () => w.findAll('tbody tr button.is-more')
    menu.vm.$emit('command', 'toggle')
    menu.vm.$emit('command', 'toggle')
    await flushPromises()
    expect(more()[0].attributes('disabled')).toBeDefined()
    expect(more()[1].attributes('disabled')).toBeUndefined()
    expect(confirm).toHaveBeenCalledTimes(enabled ? 1 : 0)
    confirmation.resolve('confirm')
    await flushPromises()
    menu.vm.$emit('command', 'toggle')
    await flushPromises()
    expect(api.setTokenEnabled.mock.calls).toEqual([[7, !enabled, 'r1']])
    change.resolve()
    await flushPromises()
    expect(more()[0].attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it.each(['row', 'account', 'session', 'cancel'])('abandons a stale disable confirmation (%s)', async (reason) => {
    const approval = deferred<'confirm'>()
    vi.spyOn(ElMessageBox, 'confirm').mockReturnValueOnce(approval.promise as never)
    api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r1' })])
    const w = await mountList()
    menuItems()[1].click()
    await flushPromises()
    if (reason === 'row') {
      api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r2', userName: '他人修改' })])
      w.findComponent({ name: 'PermissionDrawer' }).vm.$emit('saved')
      await flushPromises()
      expect(w.text()).toContain('他人修改')
    } else if (reason === 'account') {
      account.me = { ...account.me!, id: 99 }
    } else if (reason === 'session') {
      account.me!.loginAt = '2026-12-19T08:00:00Z'
    }
    if (reason === 'cancel') approval.reject('cancel')
    else approval.resolve('confirm')
    await flushPromises()
    expect(api.setTokenEnabled).not.toHaveBeenCalled()
    expect(w.get<HTMLButtonElement>('tbody tr button.is-more').element.disabled).toBe(false)
    w.unmount()
  })

  it.each([409, 500])('reloads after a failed toggle and reports the server error (HTTP %i)', async (status) => {
    const notify = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    const message = status === 409 ? '令牌已被他人修改，请刷新后重试' : '启用失败'
    api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r1', enabled: false })])
      .mockResolvedValueOnce([tokenRow({ revision: 'r2', userName: '更新后的记录' })])
    api.setTokenEnabled.mockRejectedValueOnce(new ApiError(status, status === 409 ? 'VERSION_CONFLICT' : 'ERROR', message))
    const w = await mountList()
    menuItems()[1].click()
    await flushPromises()
    expect(notify).toHaveBeenCalledWith(expect.objectContaining({ message }))
    expect(w.get('tbody tr').text()).toContain('更新后的记录')
    expect(w.get<HTMLButtonElement>('tbody tr button.is-more').element.disabled).toBe(false)
    w.unmount()
  })

  it.each(['edit', 'link'])('refreshing a conflict reloads the list without claiming success (%s)', async (operation) => {
    api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r1' })])
      .mockResolvedValueOnce([tokenRow({ revision: 'r2', userName: '更新后的记录' })])
    const submit = operation === 'link' ? api.setTokenAdmin : api.updateToken
    submit.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '令牌已被他人修改，请刷新后重试'))
    const w = await mountList()
    if (operation === 'link') menuItems()[0].click()
    else button('编辑').click()
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(document.body.textContent).toContain('令牌已被他人修改')
    expect(button('确定').disabled).toBe(true)
    expect(api.listTokens).toHaveBeenCalledOnce()
    button('刷新').click()
    await flushPromises()
    expect(api.listTokens).toHaveBeenCalledTimes(2)
    expect(w.get('tbody tr').text()).toContain('更新后的记录')
    expect(submit).toHaveBeenCalledOnce()
    w.unmount()
  })

  it.each(['edit', 'link'])('refreshes only the list when an obsolete %s conflicts after reopening', async (operation) => {
    const old = deferred()
    const submit = operation === 'link' ? api.setTokenAdmin : api.updateToken
    submit.mockReturnValueOnce(old.promise)
    api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r1' }), tokenRow({ id: 2 })])
      .mockResolvedValueOnce([tokenRow({ revision: 'r2', userName: '他人修改' }), tokenRow({ id: 2 })])
    const w = await mountList(true)
    if (operation === 'link') menuItems()[0].click()
    else button('编辑').click()
    await settle()
    button('确定').click()
    await flushPromises()
    expect(submit).toHaveBeenCalledOnce()
    button('取消').click()
    await settle()
    expect(w.findComponent({ name: operation === 'link' ? 'TokenLinkDialog' : 'TokenDialog' }).props('modelValue')).toBe(false)
    await w.findAll('tbody tr')[1].findAll('button').find((b) => b.text() === '编辑')!.trigger('click')
    await settle()
    const input = w.get<HTMLInputElement>('input[placeholder="使用者姓名"]')
    await input.setValue('第二人草稿')
    old.reject(new ApiError(409, 'VERSION_CONFLICT', '令牌已被他人修改，请刷新后重试'))
    await flushPromises()
    expect(w.get('tbody tr').text()).toContain('他人修改')
    expect(input.element.value).toBe('第二人草稿')
    expect(button('确定').disabled).toBe(false)
    expect(document.body.textContent).not.toContain('令牌已被他人修改')
    w.unmount()
  })

  it('also refreshes after dismissing a conflict without pressing the refresh button', async () => {
    api.listTokens.mockResolvedValueOnce([tokenRow({ revision: 'r1' })])
      .mockResolvedValueOnce([tokenRow({ revision: 'r2', userName: '他人修改' })])
    api.updateToken.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '令牌已被他人修改，请刷新后重试'))
    const w = await mountList()
    button('编辑').click()
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(button('确定').disabled).toBe(true)
    button('取消').click()
    await flushPromises()
    expect(w.get('tbody tr').text()).toContain('他人修改')
    w.unmount()
  })

  it('allows a member to refresh when another tab changes token ownership and the server returns 404', async () => {
    account.me = { ...account.me!, id: 5, role: 'MEMBER' }
    api.listTokens.mockResolvedValueOnce([tokenRow({ adminId: 5, revision: 'r1' })]).mockResolvedValueOnce([])
    api.updateToken.mockRejectedValueOnce(new ApiError(404, 'NOT_FOUND', '令牌不存在'))
    const w = await mountList()
    button('编辑').click()
    await flushPromises()
    await w.get('textarea').setValue('草稿')
    button('确定').click()
    await flushPromises()
    expect(document.body.textContent).toContain('令牌不存在')
    expect(w.get<HTMLTextAreaElement>('textarea').element.value).toBe('草稿')
    expect(button('确定').disabled).toBe(true)
    button('刷新').click()
    await flushPromises()
    expect(w.text()).toContain('暂无令牌')
    w.unmount()
  })

  it('··· menu works from the keyboard: Enter or ArrowDown opens it, Escape closes and focus returns', async () => {
    await mountList(true)
    for (const open of ['Enter', 'ArrowDown']) {
      const trigger = document.body.querySelectorAll<HTMLElement>('button[aria-label="更多操作"]')[0]
      trigger.focus()
      key(trigger, open)
      await settle()
      expect(trigger.getAttribute('aria-expanded')).toBe('true')
      // 打开后焦点进到第一项
      expect(document.activeElement?.textContent?.trim()).toBe('关联账号')
      key(document.activeElement!, 'Escape')
      await settle()
      expect(trigger.getAttribute('aria-expanded')).toBe('false')
      expect(document.activeElement).toBe(trigger)
    }
  })

  it('a failed load says so and can be retried, instead of looking empty', async () => {
    const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listTokens.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('令牌列表加载失败')
    expect(wrapper.text()).not.toContain('暂无令牌')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(3)
    expect(wrapper.text()).not.toContain('令牌列表加载失败')
    error.mockRestore()
  })

  it('row cards also show the load failure with a retry', async () => {
    setWidth(600)
    const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listTokens.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('令牌列表加载失败')
    expect(wrapper.text()).not.toContain('暂无令牌')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('.token-card')).toHaveLength(3)
    error.mockRestore()
  })

  it('an empty list that loaded fine still says 暂无令牌', async () => {
    api.listTokens.mockResolvedValue([])
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('暂无令牌')
    expect(wrapper.findAll('button').some((b) => b.text() === '重试')).toBe(false)
  })

  it('keeps the 操作 column fixed to the right', async () => {
    const wrapper = await mountList()
    const fixed = wrapper.findAll('th.el-table-fixed-column--right').map((h) => h.text())
    expect(fixed.some((t) => t.includes('操作'))).toBe(true)
  })

  it('reloads the list after permissions are saved so the grant count is fresh', async () => {
    api.putPermissions.mockResolvedValue(undefined)
    const wrapper = await mountList()
    await wrapper.findAll('tbody tr')[0].findAll('button').find((b) => b.text() === '授权')!.trigger('click')
    await flushPromises()
    expect(api.getPermissions).toHaveBeenCalledWith('TOKEN', 1)
    button('保存').click()
    await flushPromises()
    expect(api.listTokens).toHaveBeenCalledTimes(2)
  })

  it('keeps the latest grant count when an earlier refresh finishes last', async () => {
    const w = await mountList()
    const old = deferred<ReturnType<typeof tokenRow>[]>()
    api.listTokens.mockReturnValueOnce(old.promise).mockResolvedValueOnce([tokenRow({ grantCount: 7 })])
    w.findComponent({ name: 'TokenDialog' }).vm.$emit('saved')
    w.findComponent({ name: 'PermissionDrawer' }).vm.$emit('saved')
    await flushPromises()
    expect(w.text()).toContain('已授权 7 个数据源')
    old.resolve([tokenRow({ grantCount: 3 })])
    await flushPromises()
    expect(w.text()).toContain('已授权 7 个数据源')
  })

  it('compact (600 px): row cards, each with 授权 and 编辑 reachable', async () => {
    setWidth(600)
    const wrapper = await mountList()
    expect(wrapper.find('.el-table').exists()).toBe(false)
    const cards = wrapper.findAll('.token-card')
    expect(cards).toHaveLength(3)
    for (const card of cards) {
      const texts = card.findAll('button').map((b) => b.text())
      expect(texts).toContain('授权')
      expect(texts).toContain('编辑')
      expect(card.find('button[aria-label="更多操作"]').exists()).toBe(true)
    }
    expect(cards[0].find('.hub-mono').text()).toBe('hub_abcd')
    expect(cards[0].find('.token-user__meta').text()).toBe('Cursor · 已授权 3 个数据源')
    expect(cards[1].find('.hub-status-dot').text()).toBe('已过期')
    await cards[1].findAll('button').find((b) => b.text() === '授权')!.trigger('click')
    await flushPromises()
    expect(api.getPermissions).toHaveBeenCalledWith('TOKEN', 2)
  })

  it('issues a token and opens the one-time dialog', async () => {
    api.createToken.mockResolvedValue({
      token: tokenRow({ id: 3, userName: '丙' }),
      rawToken: 'hub_secret_raw',
      clientConfig: { mcpServers: {} },
    })
    const wrapper = await mountList()
    button('+发放令牌').click()
    await flushPromises()
    const input = document.body.querySelector('input[placeholder="使用者姓名"]') as HTMLInputElement
    input.value = '丙'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.createToken).toHaveBeenCalledWith({ userName: '丙', expiresAt: null, remark: null })
    expect(document.body.textContent).toContain('只显示这一次')
    expect((document.body.querySelector('input[readonly]') as HTMLInputElement).value).toBe('hub_secret_raw')
    expect(api.listTokens).toHaveBeenCalledTimes(2)
    button('我已保存，关闭').click()
    await flushPromises()
    // 原文在 input 的 value 属性上，innerHTML 看不到，要直接查输入框和组件状态
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement | null
    expect(field === null || field.value === '').toBe(true)
    expect((wrapper.findComponent(IssuedTokenDialog).vm as unknown as { rawToken: string }).rawToken).toBe('')
  })

  it('does not replace an unsaved grant when an earlier issuance finishes', async () => {
    api.listConnectors.mockResolvedValue([mysql])
    api.listDatasources.mockResolvedValue([view()])
    const w = await mountList(true)
    try {
      const finish = await pendingIssue()
      await settle()
      button('授权').click()
      await settle()
      const grant = () => document.body.querySelector<HTMLInputElement>('[data-ds="7"] .el-checkbox input')!
      grant().click()
      await flushPromises()
      expect(grant().checked).toBe(true)
      finish()
      await settle()
      expect(document.body.textContent).toContain('令牌已发放 · 戊')
      expect(button('去授权数据源').disabled).toBe(true)
      button('去授权数据源').click()
      button('我已保存，关闭').click()
      await settle()
      expect(document.body.textContent).toContain('数据权限 - 甲')
      expect(grant().checked).toBe(true)
      expect(api.getPermissions).toHaveBeenCalledOnce()
      expect(api.putPermissions).not.toHaveBeenCalled()
    } finally {
      w.unmount()
    }
  })

  it('warns before leaving a pending issuance or losing the one-time result', async () => {
    const { wrapper, router } = await mountRoute()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    try {
      const finish = await pendingIssue()
      const beforeUnload = () => window.dispatchEvent(new Event('beforeunload', { cancelable: true }))
      await router.push('/audit')
      expect(router.currentRoute.value.path).toBe('/tokens')
      expect(beforeUnload()).toBe(false)
      finish()
      await flushPromises()
      expect(document.body.querySelector<HTMLInputElement>('.token-input input')?.value).toBe('synthetic-token')
      await router.push('/audit')
      expect(router.currentRoute.value.path).toBe('/tokens')
      expect(confirm).toHaveBeenCalledTimes(2)
      button('我已保存，关闭').click()
      await flushPromises()
      expect(beforeUnload()).toBe(true)
      await router.push('/audit')
      expect(router.currentRoute.value.path).toBe('/audit')
      expect(confirm).toHaveBeenCalledTimes(2)
    } finally {
      wrapper.unmount()
    }
  })

  it('permits sign-out before issuance finishes and never transfers the result to a later visit', async () => {
    const { wrapper, router } = await mountRoute()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    try {
      const finish = await pendingIssue()
      await router.push('/login')
      expect(router.currentRoute.value.path).toBe('/login')
      expect(confirm).not.toHaveBeenCalled()
      account.me = { ...account.me!, id: 99 }
      await router.push('/tokens')
      finish()
      await flushPromises()
      expect(document.body.querySelector('.token-input')).toBeNull()
      expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(true)
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['/login', '/audit'])('clears the one-time result on leaving for %s, even while a refresh is pending', async (path) => {
    const { wrapper, router } = await mountRoute()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const refresh = deferred<ReturnType<typeof tokenRow>[]>()
    try {
      const finish = await pendingIssue()
      api.listTokens.mockReturnValueOnce(refresh.promise)
      finish()
      await flushPromises()
      const page = wrapper.findComponent(TokenListView).vm as unknown as { issued: unknown }
      const dialog = wrapper.findComponent(IssuedTokenDialog).vm as unknown as { rawToken: string; configText: string }
      expect(page.issued).toBeTruthy()
      expect(dialog.rawToken).toBe('synthetic-token')
      await router.push(path)
      await flushPromises()
      expect(router.currentRoute.value.path).toBe(path)
      expect(confirm).toHaveBeenCalledTimes(path === '/login' ? 0 : 1)
      expect(document.body.querySelector('.token-input')).toBeNull()
      expect(page.issued).toBeNull()
      expect(dialog.rawToken).toBe('')
      expect(dialog.configText).toBe('')
      expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(true)
    } finally {
      refresh.resolve([])
      wrapper.unmount()
    }
  })

  it.each([true, false])('clears an existing or pending result when the session changes (pending=%s)', async (pending) => {
    const w = await mountList()
    try {
      const finish = await pendingIssue()
      if (!pending) {
        finish()
        await flushPromises()
        expect(document.body.querySelector<HTMLInputElement>('.token-input input')?.value).toBe('synthetic-token')
      }
      account.me = { ...account.me!, loginAt: '2026-12-17T12:10:00Z' }
      await flushPromises()
      if (pending) finish()
      await flushPromises()
      expect(w.findComponent(IssuedTokenDialog).props('created')).toBeNull()
      expect(document.body.querySelector<HTMLInputElement>('.token-input input')?.value || '').toBe('')
    } finally {
      w.unmount()
    }
  })

  it.each([600, 1280])('cannot reopen a saving token with a stale expiry at width %i', async (width) => {
    setWidth(width)
    const saved = deferred()
    const refresh = deferred<ReturnType<typeof tokenRow>[]>()
    const expiry = '2031-06-12T00:00:00.000Z'
    api.updateToken.mockReturnValueOnce(saved.promise)
    const wrapper = await mountList(true)
    try {
      api.listTokens.mockReturnValueOnce(refresh.promise)
      const edits = () => wrapper.findAll('button').filter((b) => b.text() === '编辑')
      await edits()[0].trigger('click')
      await settle()
      wrapper.findComponent({ name: 'ElDatePicker' }).vm.$emit('update:modelValue', new Date(expiry))
      await flushPromises()
      button('确定').click()
      await flushPromises()
      expect(api.updateToken.mock.calls[0][1].expiresAt).toBe(expiry)
      button('取消').click()
      await settle()
      expect(edits()[0].element.disabled).toBe(true)
      expect(edits()[1].element.disabled).toBe(false)
      saved.resolve()
      await flushPromises()
      expect(edits()[0].element.disabled).toBe(true)
      refresh.resolve([tokenRow({ id: 1, userName: '甲', expiresAt: expiry })])
      await flushPromises()
      expect(edits()[0].element.disabled).toBe(false)
      await edits()[0].trigger('click')
      await settle()
      await wrapper.get('textarea').setValue('新备注')
      button('确定').click()
      await flushPromises()
      expect(api.updateToken).toHaveBeenLastCalledWith(1, { userName: '甲', expiresAt: expiry, remark: '新备注' })
    } finally {
      wrapper.unmount()
    }
  })

  it('keeps a pending account link locked through a failed refresh and offers a retry', async () => {
    const saved = deferred()
    api.listAdmins.mockResolvedValue([{ id: 5, displayName: '张三', status: 'ACTIVE' }])
    api.setTokenAdmin.mockReturnValueOnce(saved.promise)
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    const w = await mountList(true)
    try {
      menuItems()[0].click()
      await settle()
      w.findComponent({ name: 'TokenLinkDialog' }).findComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 5)
      await flushPromises()
      button('确定').click()
      await flushPromises()
      expect(api.setTokenAdmin).toHaveBeenCalledWith(1, 5)
      button('取消').click()
      await settle()
      expect(w.findComponent({ name: 'TokenLinkDialog' }).props('modelValue')).toBe(false)
      const more = () => w.get<HTMLButtonElement>('tbody tr button.is-more').element
      expect(more().disabled).toBe(true)
      api.listTokens.mockRejectedValueOnce(new Error('offline'))
      saved.resolve()
      await flushPromises()
      expect(more().disabled).toBe(true)
      api.listTokens.mockResolvedValue([tokenRow({ adminId: 5, adminName: '张三' })])
      button('重试').click()
      await flushPromises()
      expect(more().disabled).toBe(false)
      expect(w.get('tbody tr').text()).toContain('权限来自账号：张三')
    } finally {
      w.unmount()
    }
  })

  it('「去授权数据源」 closes the one-time dialog and opens grants for the new token', async () => {
    api.createToken.mockResolvedValue({
      token: tokenRow({ id: 9, userName: '戊' }),
      rawToken: 'hub_secret_raw',
      clientConfig: { mcpServers: {} },
    })
    const wrapper = await mountList()
    button('+发放令牌').click()
    await flushPromises()
    const input = document.body.querySelector('input[placeholder="使用者姓名"]') as HTMLInputElement
    input.value = '戊'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    button('确定').click()
    await flushPromises()
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement
    expect(field.value).toBe('hub_secret_raw')
    button('去授权数据源').click()
    await flushPromises()
    expect(field.value).toBe('')
    expect([...document.body.querySelectorAll<HTMLInputElement>('input[readonly]')].some((i) => i.value === 'hub_secret_raw')).toBe(false)
    expect((wrapper.findComponent(IssuedTokenDialog).vm as unknown as { rawToken: string }).rawToken).toBe('')
    expect(api.getPermissions).toHaveBeenCalledWith('TOKEN', 9)
    expect(document.body.textContent).toContain('数据权限 - 戊')
  })

  it('a token linked to an account shows where its permissions come from and has no 授权 button', async () => {
    api.listTokens.mockResolvedValue([
      tokenRow({ id: 1, userName: '甲', adminId: 9, adminName: '张三', remark: 'Cursor' }),
      tokenRow({ id: 2, userName: '乙' }),
    ])
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].find('.token-user__meta').text()).toBe('Cursor · 权限来自账号：张三')
    expect(rows[0].findAll('button').map((b) => b.text())).not.toContain('授权')
    expect(rows[1].findAll('button').map((b) => b.text())).toContain('授权')
  })

  it('a linked token whose account is gone still says it is linked', async () => {
    api.listTokens.mockResolvedValue([tokenRow({ id: 1, adminId: 9, adminName: null })])
    const wrapper = await mountList()
    expect(wrapper.find('tbody tr .token-user__meta').text()).toBe('权限来自账号：已删除')
  })

  it('授权 on a standalone token opens the drawer with subjectType TOKEN', async () => {
    const wrapper = await mountList()
    await wrapper.findAll('tbody tr')[0].findAll('button').find((b) => b.text() === '授权')!.trigger('click')
    await flushPromises()
    const drawer = wrapper.findComponent({ name: 'PermissionDrawer' })
    expect(drawer.props('subjectType')).toBe('TOKEN')
    expect(drawer.props('subjectId')).toBe(1)
    expect(drawer.props('title')).toBe('数据权限 - 甲')
    // 生产库二次确认里要写明给谁开权限
    expect(drawer.props('subjectName')).toBe('甲')
  })

  it('关联账号 in the ··· menu links the token; the candidates are the ACTIVE accounts', async () => {
    api.listAdmins.mockResolvedValue([
      { id: 5, displayName: '张三', status: 'ACTIVE' },
      { id: 6, displayName: '李四', status: 'DISABLED' },
    ])
    api.setTokenAdmin.mockResolvedValue(undefined)
    const wrapper = await mountList()
    menuItems()[0].click()
    await flushPromises()
    const select = wrapper.findComponent({ name: 'TokenLinkDialog' }).findComponent({ name: 'ElSelect' })
    expect(select.findAllComponents({ name: 'ElOption' }).map((o) => o.props('label'))).toEqual(['不关联（独立令牌）', '张三'])
    select.vm.$emit('update:modelValue', 5)
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.setTokenAdmin).toHaveBeenCalledWith(1, 5)
    expect(api.listTokens).toHaveBeenCalledTimes(2)
  })

  it('a member sees neither 授权 nor 关联账号', async () => {
    account.me = { id: 5, username: 'zs', displayName: '张三', role: 'MEMBER' } as never
    api.listTokens.mockResolvedValue([tokenRow({ id: 1, adminId: 5, adminName: '张三' })])
    const wrapper = await mountList()
    const texts = wrapper.findAll('tbody tr')[0].findAll('button').map((b) => b.text())
    expect(texts).toContain('编辑')
    expect(texts).not.toContain('授权')
    expect(menuItems().map((i) => i.textContent!.trim())).toEqual(['停用'])
  })

  it('requires the user name', async () => {
    await mountList()
    button('+发放令牌').click()
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.createToken).not.toHaveBeenCalled()
    // 校验提示有防抖
    await new Promise((r) => setTimeout(r, 150))
    expect(document.body.textContent).toContain('请填写使用者')
  })

  it('sends expiresAt as ISO UTC', async () => {
    api.createToken.mockResolvedValue({ token: tokenRow(), rawToken: 'x', clientConfig: {} })
    const wrapper = await mountList()
    button('+发放令牌').click()
    await flushPromises()
    const input = document.body.querySelector('input[placeholder="使用者姓名"]') as HTMLInputElement
    input.value = '丁'
    input.dispatchEvent(new Event('input'))
    wrapper.findComponent({ name: 'ElDatePicker' }).vm.$emit('update:modelValue', new Date(2030, 0, 2, 3, 4, 5))
    await flushPromises()
    button('确定').click()
    await flushPromises()
    const sent = api.createToken.mock.calls[0][0].expiresAt as string
    expect(sent.endsWith('Z')).toBe(true)
    expect(sent).toBe(new Date(2030, 0, 2, 3, 4, 5).toISOString())
  })
})
