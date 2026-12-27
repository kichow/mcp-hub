import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from '../../../api/http'
import type { AdminAccount } from '../../../api/types'
import { account } from '../../../session'
import { deferred } from '../../../__tests__/deferred'

const api = vi.hoisted(() => ({
  listAdmins: vi.fn(),
  approveAdmin: vi.fn(),
  rejectAdmin: vi.fn(),
  setAdminEnabled: vi.fn(),
  setAdminRole: vi.fn(),
  listDatasources: vi.fn(),
  listConnectors: vi.fn(),
  getPermissions: vi.fn(),
  putPermissions: vi.fn(),
  getDatasourceSchemas: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

import AdminListView from '../AdminListView.vue'

function row(over: Partial<AdminAccount> = {}): AdminAccount {
  return {
    id: 1, displayName: 'admin', feishuId: null, role: 'ADMIN', status: 'ACTIVE', hasPassword: true, feishuBound: false,
    avatar: null, appliedAt: null, ...over,
  }
}

function setWidth(width: number) {
  Object.defineProperty(window, 'innerWidth', { configurable: true, value: width })
  window.dispatchEvent(new Event('resize'))
}

// 记下挂载过的组件，每个用例结束后卸载，免得旧组件在宽度变化时重新渲染出多余的菜单
const mounted: Array<{ unmount: () => void }> = []
async function mountList() {
  const wrapper = mount(AdminListView, { global: { plugins: [ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await flushPromises()
  return wrapper
}

// 全部菜单项：菜单内容挂在 body 下，按行的顺序排列；第一行是当前账号自己，只有「数据权限」
function allMenuItems(): HTMLElement[] {
  return [...document.body.querySelectorAll<HTMLElement>('.el-dropdown-menu__item')]
}
// 其他账号行的菜单项（不含自己那一行的「数据权限」）
const menuItems = () => allMenuItems().slice(1)
const menuTexts = () => menuItems().map((i) => i.textContent!.trim())

describe('AdminListView', () => {
  let error: ReturnType<typeof vi.spyOn>
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    setWidth(1280)
    account.me = { id: 1, username: 'admin', displayName: 'admin', role: 'ADMIN', hasPassword: true, feishuBound: false, avatar: null, loginAt: null, sessionExpiresAt: null } as never
    api.listDatasources.mockResolvedValue([])
    api.listConnectors.mockResolvedValue([])
    api.getPermissions.mockResolvedValue({ version: 1, items: [] })
    error = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    api.listAdmins.mockResolvedValue([
      row({ id: 1, displayName: 'admin', feishuBound: true }),
      row({ id: 2, displayName: '张三', role: 'MEMBER', hasPassword: false, feishuBound: true, avatar: 'https://x/a.png' }),
      row({ id: 3, displayName: '李四', role: 'MEMBER', status: 'DISABLED', hasPassword: false, feishuBound: true }),
      row({ id: 4, displayName: '赵六', role: 'MEMBER', status: 'REJECTED', hasPassword: false, feishuBound: true }),
      row({ id: 5, displayName: '王五', role: 'MEMBER', status: 'PENDING', hasPassword: false, feishuBound: true, appliedAt: '2026-12-10T06:02:00Z' }),
    ])
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    error.mockRestore()
    setWidth(1024)
    document.body.innerHTML = ''
    vi.restoreAllMocks()
  })

  it('header shows the total and pending count', async () => {
    const wrapper = await mountList()
    expect(wrapper.find('.hub-page-header__title').text()).toBe('管理员')
    expect(wrapper.find('.hub-page-header__summary').text()).toBe('共 5 个，1 个待审批')
  })

  it('a pending row has 通过 and 拒绝; approving reloads the list', async () => {
    api.approveAdmin.mockResolvedValue(undefined)
    const wrapper = await mountList()
    const pending = wrapper.findAll('.admin-pending__row')
    expect(pending).toHaveLength(1)
    expect(pending[0].text()).toContain('王五')
    expect(pending[0].text()).toContain('飞书')
    expect(pending[0].text()).toContain('2026-12-10')
    expect(pending[0].findAll('button.row-btn').map((b) => b.text())).toEqual(['通过', '拒绝'])
    await pending[0].findAll('button').find((b) => b.text() === '通过')!.trigger('click')
    await flushPromises()
    expect(api.approveAdmin).toHaveBeenCalledWith(5)
    expect(api.listAdmins).toHaveBeenCalledTimes(2)
  })

  it('preserves the latest pending count when an earlier action reloads more slowly', async () => {
    const w = await mountList()
    const old = deferred<AdminAccount[]>()
    api.listAdmins.mockReturnValueOnce(old.promise).mockResolvedValueOnce([row()])
    await w.findAll('tbody tr')[3].get('button').trigger('click')
    await flushPromises()
    await w.get('.admin-pending__row button').trigger('click')
    await flushPromises()
    expect(api.listAdmins).toHaveBeenCalledTimes(3)
    expect(account.pending).toBe(0)
    old.resolve([row(), row({ id: 5, status: 'PENDING' })])
    await flushPromises()
    expect(account.pending).toBe(0)
    expect(w.find('.admin-pending__row').exists()).toBe(false)
  })

  it('rejecting calls rejectAdmin', async () => {
    api.rejectAdmin.mockResolvedValue(undefined)
    const wrapper = await mountList()
    await wrapper.find('.admin-pending__row').findAll('button').find((b) => b.text() === '拒绝')!.trigger('click')
    await flushPromises()
    expect(api.rejectAdmin).toHaveBeenCalledWith(5)
  })

  it('a rejected row only has 通过', async () => {
    const wrapper = await mountList()
    const rejected = wrapper.findAll('tbody tr')[3]
    expect(rejected.text()).toContain('赵六')
    expect(rejected.text()).toContain('已拒绝')
    expect(rejected.findAll('button').map((b) => b.text())).toEqual(['通过'])
  })

  it('my own row shows （你） and a ··· menu that only has 数据权限', async () => {
    const wrapper = await mountList()
    const mine = wrapper.findAll('tbody tr')[0]
    expect(mine.text()).toContain('（你）')
    expect(mine.findAll('.row-btn')).toHaveLength(1)
    expect(mine.find('button[aria-label="更多操作"]').exists()).toBe(true)
    expect(wrapper.findAll('tbody tr')[1].find('button[aria-label="更多操作"]').exists()).toBe(true)
  })

  it('shows sign-in methods, role and status; ··· menu items follow the status', async () => {
    const wrapper = await mountList()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].text()).toContain('密码 + 飞书')
    expect(rows[0].text()).toContain('管理员')
    expect(rows[1].text()).toContain('飞书')
    expect(rows[1].text()).toContain('成员')
    expect(rows[1].find('.hub-status-dot').text()).toBe('已启用')
    expect(rows[2].find('.hub-status-dot').text()).toBe('已停用')
    expect(menuTexts()).toEqual(['设为管理员', '数据权限', '停用', '启用'])
    expect(menuItems().map((i) => i.classList.contains('hub-menu-danger'))).toEqual([false, false, true, false])
  })

  it('数据权限 in the ··· menu opens the permission drawer for that account', async () => {
    const wrapper = await mountList()
    // 第 2 行（张三，已启用）的「数据权限」
    menuItems()[1].click()
    await flushPromises()
    const drawer = wrapper.findComponent({ name: 'PermissionDrawer' })
    expect(drawer.props('modelValue')).toBe(true)
    expect(drawer.props('subjectType')).toBe('ADMIN')
    expect(drawer.props('subjectId')).toBe(2)
    expect(drawer.props('title')).toBe('数据权限 - 张三')
    // 生产库二次确认里要写明给谁开权限
    expect(drawer.props('subjectName')).toBe('张三')
    expect(api.getPermissions).toHaveBeenCalledWith('ADMIN', 2)
  })

  it('your own row has a ··· menu with only 数据权限, which opens your own drawer', async () => {
    const wrapper = await mountList()
    const own = wrapper.findAll('tbody tr')[0]
    await own.find('button[aria-label="更多操作"]').trigger('click')
    await flushPromises()
    expect(allMenuItems()[0].textContent!.trim()).toBe('数据权限')
    expect(allMenuItems()[0].closest('.el-dropdown-menu')!.querySelectorAll('.el-dropdown-menu__item')).toHaveLength(1)
    allMenuItems()[0].click()
    await flushPromises()
    const drawer = wrapper.findComponent({ name: 'PermissionDrawer' })
    expect(drawer.props('subjectType')).toBe('ADMIN')
    expect(drawer.props('subjectId')).toBe(1)
    expect(api.getPermissions).toHaveBeenCalledWith('ADMIN', 1)
  })

  it('your own card has the same ··· menu', async () => {
    setWidth(600)
    const wrapper = await mountList()
    const own = wrapper.findAll('.admin-card')[0]
    await own.find('button[aria-label="更多操作"]').trigger('click')
    await flushPromises()
    expect(allMenuItems()[0].textContent!.trim()).toBe('数据权限')
    allMenuItems()[0].click()
    await flushPromises()
    const drawer = wrapper.findComponent({ name: 'PermissionDrawer' })
    expect(drawer.props('subjectType')).toBe('ADMIN')
    expect(drawer.props('subjectId')).toBe(1)
  })

  it('停用 asks for confirmation; cancelling does not call the API', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    await mountList()
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalled()
    expect(api.setAdminEnabled).not.toHaveBeenCalled()
  })

  it('does not apply a confirmation after leaving the administrator page', async () => {
    const approval = deferred<'confirm'>()
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValueOnce(approval.promise as never)
    await mountList()
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledOnce()
    mounted.pop()!.unmount()
    approval.resolve('confirm')
    await flushPromises()
    expect(api.setAdminEnabled).not.toHaveBeenCalled()
  })

  it('停用 after confirming; 启用 needs no confirmation', async () => {
    api.setAdminEnabled.mockResolvedValue(undefined)
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    await mountList()
    menuItems()[3].click()
    await flushPromises()
    expect(api.setAdminEnabled).toHaveBeenCalledWith(3, true)
    expect(confirm).not.toHaveBeenCalled()
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalled()
    expect(api.setAdminEnabled).toHaveBeenCalledWith(2, false)
  })

  it('设为成员 asks for confirmation; 设为管理员 does not', async () => {
    api.setAdminRole.mockResolvedValue(undefined)
    api.listAdmins.mockResolvedValue([
      row({ id: 1 }),
      row({ id: 2, displayName: '张三', role: 'MEMBER' }),
      row({ id: 6, displayName: '孙七', role: 'ADMIN' }),
    ])
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
    await mountList()
    expect(menuTexts()).toEqual(['设为管理员', '数据权限', '停用', '设为成员', '数据权限', '停用'])
    menuItems()[3].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalled()
    expect(api.setAdminRole).not.toHaveBeenCalled()
    confirm.mockResolvedValue('confirm' as never)
    menuItems()[3].click()
    await flushPromises()
    expect(api.setAdminRole).toHaveBeenCalledWith(6, 'MEMBER')
    confirm.mockClear()
    menuItems()[0].click()
    await flushPromises()
    expect(confirm).not.toHaveBeenCalled()
    expect(api.setAdminRole).toHaveBeenCalledWith(2, 'ADMIN')
  })

  it('a 409 shows the server message as it is and reloads', async () => {
    api.approveAdmin.mockRejectedValue(new ApiError(409, 'CONFLICT', '账号状态已变化，请刷新后重试'))
    const wrapper = await mountList()
    await wrapper.find('.admin-pending__row').findAll('button').find((b) => b.text() === '通过')!.trigger('click')
    await flushPromises()
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ message: '账号状态已变化，请刷新后重试' }))
    expect(api.listAdmins).toHaveBeenCalledTimes(2)
  })

  it('a failed load says so and can be retried', async () => {
    api.listAdmins.mockRejectedValueOnce(new Error('boom'))
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('加载失败')
    expect(wrapper.text()).not.toContain('暂无')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(4)
    expect(wrapper.text()).not.toContain('加载失败')
  })

  it('avatars carry no-referrer and fall back to the first character on error', async () => {
    const wrapper = await mountList()
    const img = wrapper.findAll('tbody tr')[1].find('img')
    expect(img.attributes('src')).toBe('https://x/a.png')
    expect(img.attributes('referrerpolicy')).toBe('no-referrer')
    await img.trigger('error')
    expect(wrapper.findAll('tbody tr')[1].find('img').exists()).toBe(false)
    expect(wrapper.findAll('tbody tr')[1].find('.admin-avatar').text()).toBe('张')
    // 没有头像地址时直接显示首字
    expect(wrapper.findAll('tbody tr')[0].find('.admin-avatar').text()).toBe('A')
  })

  it('compact (600 px): row cards with the same actions', async () => {
    setWidth(600)
    const wrapper = await mountList()
    expect(wrapper.find('.el-table').exists()).toBe(false)
    const cards = wrapper.findAll('.admin-card')
    expect(cards).toHaveLength(4)
    expect(cards[0].text()).toContain('（你）')
    expect(cards[1].find('button.row-btn.is-more').exists()).toBe(true)
    expect(cards[3].findAll('button').map((b) => b.text())).toEqual(['通过'])
  })

  it('shows the short Feishu ID next to the name on pending and normal rows', async () => {
    api.listAdmins.mockResolvedValue([
      row({ id: 1, displayName: 'admin' }),
      row({ id: 2, displayName: '张三', role: 'MEMBER', hasPassword: false, feishuBound: true, feishuId: 'a1b2c3d4' }),
      row({ id: 5, displayName: '王五', role: 'MEMBER', status: 'PENDING', hasPassword: false, feishuBound: true, feishuId: '9f8e7d6c', appliedAt: '2026-12-10T06:02:00Z' }),
    ])
    const wrapper = await mountList()
    expect(wrapper.find('.admin-pending__row .admin-feishu-id').text()).toBe('飞书 ID …9f8e7d6c')
    const rows = wrapper.findAll('tbody tr')
    expect(rows[1].find('.admin-feishu-id').text()).toBe('飞书 ID …a1b2c3d4')
    // 没绑飞书的账号不显示
    expect(rows[0].find('.admin-feishu-id').exists()).toBe(false)
  })

  it('compact cards also show the short Feishu ID', async () => {
    setWidth(600)
    api.listAdmins.mockResolvedValue([
      row({ id: 1 }),
      row({ id: 2, displayName: '张三', role: 'MEMBER', feishuBound: true, feishuId: 'a1b2c3d4' }),
    ])
    const wrapper = await mountList()
    expect(wrapper.findAll('.admin-card')[1].find('.admin-feishu-id').text()).toBe('飞书 ID …a1b2c3d4')
  })

  it('double-clicking 通过 sends only one request and locks the row while it runs', async () => {
    let finish!: () => void
    api.approveAdmin.mockImplementation(() => new Promise<void>((r) => { finish = r }))
    const wrapper = await mountList()
    const buttons = () => wrapper.find('.admin-pending__row').findAll('button.row-btn')
    await buttons()[0].trigger('click')
    await buttons()[0].trigger('click')
    // 拒绝也被禁用
    await buttons()[1].trigger('click')
    expect(api.approveAdmin).toHaveBeenCalledTimes(1)
    expect(api.rejectAdmin).not.toHaveBeenCalled()
    expect(buttons().map((b) => b.attributes('disabled'))).toEqual(['', ''])
    finish()
    await flushPromises()
    expect(buttons().map((b) => b.attributes('disabled'))).toEqual([undefined, undefined])
  })

  it('while a row action runs its ··· menu items are disabled', async () => {
    let finish!: () => void
    api.setAdminEnabled.mockImplementation(() => new Promise<void>((r) => { finish = r }))
    await mountList()
    // 第 3 行（李四，已停用）的「启用」
    menuItems()[3].click()
    await flushPromises()
    expect(api.setAdminEnabled).toHaveBeenCalledTimes(1)
    expect(menuItems()[3].classList.contains('is-disabled')).toBe(true)
    menuItems()[3].click()
    await flushPromises()
    expect(api.setAdminEnabled).toHaveBeenCalledTimes(1)
    // 其他行不受影响
    expect(menuItems()[0].classList.contains('is-disabled')).toBe(false)
    finish()
    await flushPromises()
    expect(menuItems()[3].classList.contains('is-disabled')).toBe(false)
  })

  it('while the 停用 confirmation is open the row is locked, so a second click opens no second dialog', async () => {
    let answer!: (ok: boolean) => void
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockImplementation(
      (() => new Promise((resolve, reject) => { answer = (ok) => (ok ? resolve('confirm') : reject('cancel')) })) as never,
    )
    await mountList()
    // 第 2 行（张三，已启用）的「停用」
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(menuItems()[2].classList.contains('is-disabled')).toBe(true)
    menuItems()[2].click()
    menuItems()[0].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledTimes(1)
    // 取消后解除，可以再次操作
    answer(false)
    await flushPromises()
    expect(menuItems()[2].classList.contains('is-disabled')).toBe(false)
    expect(api.setAdminEnabled).not.toHaveBeenCalled()
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledTimes(2)
    api.setAdminEnabled.mockResolvedValue(undefined)
    answer(true)
    await flushPromises()
    expect(api.setAdminEnabled).toHaveBeenCalledWith(2, false)
    expect(menuItems()[2].classList.contains('is-disabled')).toBe(false)
  })

  it('while the 设为成员 confirmation is open the row is locked as well', async () => {
    api.listAdmins.mockResolvedValue([row({ id: 1 }), row({ id: 6, displayName: '孙七', role: 'ADMIN' })])
    let answer!: (ok: boolean) => void
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockImplementation(
      (() => new Promise((resolve, reject) => { answer = (ok) => (ok ? resolve('confirm') : reject('cancel')) })) as never,
    )
    await mountList()
    expect(menuTexts()).toEqual(['设为成员', '数据权限', '停用'])
    menuItems()[0].click()
    await flushPromises()
    menuItems()[0].click()
    menuItems()[2].click()
    await flushPromises()
    expect(confirm).toHaveBeenCalledTimes(1)
    answer(false)
    await flushPromises()
    expect(api.setAdminRole).not.toHaveBeenCalled()
    expect(menuItems()[0].classList.contains('is-disabled')).toBe(false)
  })

  it('an empty list says 暂无账号 without a retry', async () => {
    api.listAdmins.mockResolvedValue([])
    const wrapper = await mountList()
    expect(wrapper.text()).toContain('暂无')
    expect(wrapper.findAll('button').some((b) => b.text() === '重试')).toBe(false)
  })
})
