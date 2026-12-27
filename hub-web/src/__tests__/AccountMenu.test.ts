import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ApiError } from '../api/http'
import type { Me } from '../api/types'
import { deferred } from './deferred'

const api = vi.hoisted(() => ({
  logout: vi.fn(),
  changePassword: vi.fn(),
  feishuStart: vi.fn(),
  unbindFeishu: vi.fn(),
  me: vi.fn(),
  getMyPermissions: vi.fn(),
  getPermissions: vi.fn(),
  listDatasources: vi.fn(),
  listConnectors: vi.fn(),
}))
vi.mock('../api/admin', () => api)
const confirm = vi.hoisted(() => vi.fn())
vi.mock('element-plus', async (orig) => {
  const actual = await orig<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm } }
})

import AccountMenu from '../components/AccountMenu.vue'
import { account } from '../session'

const ME: Me = {
  id: 1,
  username: 'admin',
  displayName: 'admin',
  role: 'ADMIN',
  hasPassword: true,
  feishuBound: false,
  avatar: null,
  loginAt: '2026-12-10T01:12:00Z',
  sessionExpiresAt: '2026-12-10T13:12:00Z',
}

async function mountMenu(props: { me: Me | null; collapsed?: boolean; feishuEnabled?: boolean }) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: { render: () => null } },
      { path: '/datasources', component: { render: () => null } },
    ],
  })
  router.push('/datasources')
  await router.isReady()
  const wrapper = mount(AccountMenu, { props, global: { plugins: [ElementPlus, router] }, attachTo: document.body })
  return { wrapper, router }
}

describe('AccountMenu', () => {
  beforeEach(() => {
    api.logout.mockReset()
    api.changePassword.mockReset()
    api.feishuStart.mockReset()
    api.unbindFeishu.mockReset()
    api.me.mockReset()
    confirm.mockReset()
    vi.useFakeTimers({ toFake: ['Date'] })
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('shows the initial avatar, username and role', async () => {
    const { wrapper } = await mountMenu({ me: ME })
    expect(wrapper.find('.hub-account__avatar').text()).toBe('A')
    expect(wrapper.find('.hub-account__name').text()).toBe('admin')
    expect(wrapper.text()).toContain('管理员')
    expect(wrapper.find('.hub-account__menu').exists()).toBe(false)
  })

  it('first menu row shows login time and remaining session (today)', async () => {
    vi.setSystemTime(new Date('2026-12-10T01:12:00Z'))
    const { wrapper } = await mountMenu({ me: ME })
    await wrapper.find('.hub-account__trigger').trigger('click')
    const menu = wrapper.find('.hub-account__menu')
    expect(menu.exists()).toBe(true)
    expect(menu.element.firstElementChild!.textContent!.trim()).toBe('登录于 今天 09:12，12 小时后需重新登录')
    expect(menu.text()).toContain('修改密码')
    expect(menu.text()).toContain('退出登录')
  })

  it('says 昨天 when the session started the previous day', async () => {
    vi.setSystemTime(new Date('2026-12-10T00:30:00Z'))
    const me = { ...ME, loginAt: '2026-12-09T13:00:00Z', sessionExpiresAt: '2026-12-10T01:00:00Z' }
    const { wrapper } = await mountMenu({ me })
    await wrapper.find('.hub-account__trigger').trigger('click')
    expect(wrapper.find('.hub-account__session').text()).toBe('登录于 昨天 21:00，30 分钟后需重新登录')
  })

  it('logout calls the api and goes to the login page', async () => {
    api.logout.mockResolvedValue(undefined)
    const { wrapper, router } = await mountMenu({ me: ME })
    await wrapper.find('.hub-account__trigger').trigger('click')
    const item = wrapper.findAll('.hub-account__item').find((b) => b.text() === '退出登录')!
    expect(item.classes()).toContain('is-danger')
    await item.trigger('click')
    await flushPromises()
    expect(api.logout).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('still goes to login when logout fails', async () => {
    api.logout.mockRejectedValue(new TypeError('Failed to fetch'))
    const { wrapper, router } = await mountMenu({ me: ME })
    await wrapper.find('.hub-account__trigger').trigger('click')
    await wrapper.findAll('.hub-account__item').find((b) => b.text() === '退出登录')!.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('opens the change-password dialog', async () => {
    const { wrapper } = await mountMenu({ me: ME })
    await wrapper.find('.hub-account__trigger').trigger('click')
    await wrapper.findAll('.hub-account__item').find((b) => b.text() === '修改密码')!.trigger('click')
    await flushPromises()
    expect(document.body.textContent).toContain('确认新密码')
    expect(wrapper.find('.hub-account__menu').exists()).toBe(false)
  })

  it('closes on Escape and on an outside click', async () => {
    const { wrapper } = await mountMenu({ me: ME })
    await wrapper.find('.hub-account__trigger').trigger('click')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(wrapper.find('.hub-account__menu').exists()).toBe(false)

    await wrapper.find('.hub-account__trigger').trigger('click')
    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await flushPromises()
    expect(wrapper.find('.hub-account__menu').exists()).toBe(false)
  })

  it('collapsed: only the avatar, username moves into the menu', async () => {
    const { wrapper } = await mountMenu({ me: ME, collapsed: true })
    expect(wrapper.find('.hub-account__avatar').exists()).toBe(true)
    expect(wrapper.find('.hub-account__name').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('管理员')
    await wrapper.find('.hub-account__trigger').trigger('click')
    expect(wrapper.find('.hub-account__menu').text()).toContain('admin')
  })

  it('hides the session row when /me has no login time', async () => {
    const { wrapper } = await mountMenu({ me: { id: 1, username: 'admin' } as Me })
    await wrapper.find('.hub-account__trigger').trigger('click')
    expect(wrapper.find('.hub-account__session').exists()).toBe(false)
  })

  describe('keyboard and focus', () => {
    const trigger = (w: ReturnType<typeof mount>) => w.find('.hub-account__trigger').element as HTMLButtonElement
    const items = () => [...document.querySelectorAll<HTMLButtonElement>('.hub-account__item')]
    const key = (el: Element, k: string) => el.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }))

    it('opening moves focus to the first item; the trigger comes before the items in tab order', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).focus()
      trigger(wrapper).click()
      await flushPromises()
      expect(document.activeElement).toBe(items()[0])
      expect(items().map((b) => b.textContent!.trim())).toEqual(['修改密码', '我的数据权限', '退出登录'])
      expect(trigger(wrapper).compareDocumentPosition(items()[0]) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    })

    it('arrow keys, Home and End move between items and wrap', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      const all = items()
      const first = all[0]
      const last = all[all.length - 1]
      key(first, 'ArrowDown')
      expect(document.activeElement).toBe(all[1])
      last.focus()
      key(last, 'ArrowDown')
      expect(document.activeElement).toBe(first)
      key(first, 'ArrowUp')
      expect(document.activeElement).toBe(last)
      key(last, 'Home')
      expect(document.activeElement).toBe(first)
      key(first, 'End')
      expect(document.activeElement).toBe(last)
    })

    it('with focus on the menu container, ArrowUp goes to the last item and ArrowDown to the first', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      const menu = document.querySelector<HTMLElement>('.hub-account__menu')!
      const all = items()
      const first = all[0]
      const last = all[all.length - 1]
      menu.focus()
      key(menu, 'ArrowUp')
      expect(document.activeElement).toBe(last)
      menu.focus()
      key(menu, 'ArrowDown')
      expect(document.activeElement).toBe(first)
    })

    it('aria-controls is set only while the menu is open', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      expect(trigger(wrapper).hasAttribute('aria-controls')).toBe(false)
      trigger(wrapper).click()
      await flushPromises()
      const id = trigger(wrapper).getAttribute('aria-controls')
      expect(id).toBeTruthy()
      expect(document.getElementById(id!)?.getAttribute('role')).toBe('menu')
      key(items()[0], 'Escape')
      await flushPromises()
      expect(trigger(wrapper).hasAttribute('aria-controls')).toBe(false)
    })

    it('the menu is described by the login info line', async () => {
      vi.setSystemTime(new Date('2026-12-10T03:00:00Z'))
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      const menu = document.querySelector<HTMLElement>('.hub-account__menu')!
      const describedBy = menu.getAttribute('aria-describedby')
      expect(describedBy).toBeTruthy()
      const line = document.getElementById(describedBy!)
      expect(line?.classList.contains('hub-account__session')).toBe(true)
    })

    it('no aria-describedby when there is no login info line', async () => {
      const { wrapper } = await mountMenu({ me: { id: 1, username: 'admin' } as Me })
      trigger(wrapper).click()
      await flushPromises()
      expect(document.querySelector('.hub-account__menu')!.hasAttribute('aria-describedby')).toBe(false)
    })

    it('closes when focus leaves the menu and the trigger', async () => {
      const outside = document.createElement('button')
      document.body.appendChild(outside)
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      items()[1].focus()
      expect(wrapper.find('.hub-account__menu').exists()).toBe(true)
      outside.focus()
      await flushPromises()
      expect(wrapper.find('.hub-account__menu').exists()).toBe(false)
    })

    it('Esc closes even when something below stops the event, and focus returns to the trigger', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      // 模拟 el-select 之类的组件在冒泡阶段吞掉 Esc
      items()[0].addEventListener('keydown', (e) => e.stopPropagation())
      key(items()[0], 'Escape')
      await flushPromises()
      expect(wrapper.find('.hub-account__menu').exists()).toBe(false)
      expect(document.activeElement).toBe(trigger(wrapper))
    })

    it('focus returns to the trigger after the password dialog closes', async () => {
      const { wrapper } = await mountMenu({ me: ME })
      trigger(wrapper).click()
      await flushPromises()
      items()[0].click()
      await flushPromises()
      const cancel = [...document.querySelectorAll('button')].find((b) => b.textContent?.trim() === '取消')!
      cancel.click()
      await flushPromises()
      await new Promise((r) => setTimeout(r, 400))
      await flushPromises()
      expect(document.activeElement).toBe(trigger(wrapper))
    })
  })
  describe('role and feishu', () => {
    const labels = (w: { findAll: (s: string) => { text: () => string }[] }) => w.findAll('.hub-account__item').map((b) => b.text())
    const open = (w: { find: (s: string) => { trigger: (e: string) => Promise<void> } }) => w.find('.hub-account__trigger').trigger('click')

    it('显示显示名、成员角色，有头像时显示头像图片', async () => {
      const me = { ...ME, displayName: '张三', role: 'MEMBER' as const, avatar: 'https://x/a.png' }
      const { wrapper } = await mountMenu({ me })
      expect(wrapper.find('.hub-account__name').text()).toBe('张三')
      expect(wrapper.find('.hub-account__role').text()).toBe('成员')
      expect(wrapper.find('img').attributes('src')).toBe('https://x/a.png')
      expect(wrapper.find('img').attributes('referrerpolicy')).toBe('no-referrer')
    })

    it('角色文字只在 ADMIN 时是管理员，没有账号信息时为空', async () => {
      const admin = await mountMenu({ me: ME })
      expect(admin.wrapper.find('.hub-account__role').text()).toBe('管理员')
      const member = await mountMenu({ me: { ...ME, role: 'MEMBER' } })
      expect(member.wrapper.find('.hub-account__role').text()).toBe('成员')
      const none = await mountMenu({ me: null })
      expect(none.wrapper.find('.hub-account__role').text()).toBe('')
      // 未知角色不当成管理员
      const odd = await mountMenu({ me: { ...ME, role: 'GUEST' as never } })
      expect(odd.wrapper.find('.hub-account__role').text()).not.toBe('管理员')
    })

    it('收起时菜单里的用户行在角色为空时不显示多余的分隔点', async () => {
      const admin = await mountMenu({ me: ME, collapsed: true })
      await open(admin.wrapper)
      expect(admin.wrapper.find('.hub-account__user').text()).toBe('admin · 管理员')
      const odd = await mountMenu({ me: { ...ME, role: 'GUEST' as never }, collapsed: true })
      await open(odd.wrapper)
      expect(odd.wrapper.find('.hub-account__user').text()).toBe('admin')
    })

    it('没有头像时显示显示名的首字', async () => {
      const { wrapper } = await mountMenu({ me: { ...ME, displayName: '张三' } })
      expect(wrapper.find('.hub-account__avatar').text()).toBe('张')
    })

    it('没有密码的账号看不到修改密码和绑定、解绑飞书', async () => {
      const { wrapper } = await mountMenu({ me: { ...ME, hasPassword: false }, feishuEnabled: true })
      await open(wrapper)
      expect(labels(wrapper)).toEqual(['我的数据权限', '退出登录'])
      const bound = await mountMenu({ me: { ...ME, hasPassword: false, feishuBound: true }, feishuEnabled: true })
      await open(bound.wrapper)
      expect(labels(bound.wrapper)).toEqual(['我的数据权限', '退出登录'])
    })

    it('飞书未配置时不显示绑定和解绑', async () => {
      const { wrapper } = await mountMenu({ me: ME, feishuEnabled: false })
      await open(wrapper)
      expect(labels(wrapper)).toEqual(['修改密码', '我的数据权限', '退出登录'])
      const bound = await mountMenu({ me: { ...ME, feishuBound: true }, feishuEnabled: false })
      await open(bound.wrapper)
      expect(labels(bound.wrapper)).toEqual(['修改密码', '我的数据权限', '退出登录'])
    })

    it('未绑定时点绑定飞书，整页跳到返回的授权地址', async () => {
      api.feishuStart.mockResolvedValue({ authorizeUrl: 'https://accounts.feishu.cn/auth?state=s1' })
      const original = window.location
      Object.defineProperty(window, 'location', { configurable: true, value: { href: 'http://localhost/admin/' } })
      try {
        const { wrapper } = await mountMenu({ me: ME, feishuEnabled: true })
        await open(wrapper)
        expect(labels(wrapper)).toEqual(['修改密码', '绑定飞书', '我的数据权限', '退出登录'])
        await wrapper.findAll('.hub-account__item')[1].trigger('click')
        await flushPromises()
        expect(api.feishuStart).toHaveBeenCalledWith('bind')
        expect(window.location.href).toBe('https://accounts.feishu.cn/auth?state=s1')
      } finally {
        Object.defineProperty(window, 'location', { configurable: true, value: original })
      }
    })

    it('已绑定时二次确认后解绑，重新取 /me，菜单变回绑定飞书且不跳转', async () => {
      confirm.mockResolvedValue('confirm')
      api.unbindFeishu.mockResolvedValue(undefined)
      api.me.mockResolvedValue({ ...ME, feishuBound: false })
      account.me = { ...ME, feishuBound: true }
      const original = window.location
      Object.defineProperty(window, 'location', { configurable: true, value: { href: 'http://localhost/admin/' } })
      try {
        const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/', component: { render: () => null } }] })
        await router.push('/')
        const wrapper = mount({ components: { AccountMenu }, setup: () => ({ account }), template: '<AccountMenu :me="account.me" feishu-enabled />' }, { global: { plugins: [ElementPlus, router] }, attachTo: document.body })
        await open(wrapper)
        expect(labels(wrapper)).toEqual(['修改密码', '解绑飞书', '我的数据权限', '退出登录'])
        await wrapper.findAll('.hub-account__item')[1].trigger('click')
        await flushPromises()
        expect(confirm).toHaveBeenCalledTimes(1)
        expect(api.unbindFeishu).toHaveBeenCalledTimes(1)
        expect(api.me).toHaveBeenCalledTimes(1)
        expect(window.location.href).toBe('http://localhost/admin/')
        await open(wrapper)
        expect(labels(wrapper)).toEqual(['修改密码', '绑定飞书', '我的数据权限', '退出登录'])
      } finally {
        Object.defineProperty(window, 'location', { configurable: true, value: original })
      }
    })

    it('绑定接口返回业务错误时显示服务端消息', async () => {
      const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => ({ close() {} })) as never)
      api.feishuStart.mockRejectedValue(new ApiError(409, 'CONFLICT', '该账号已绑定飞书'))
      const { wrapper } = await mountMenu({ me: ME, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      await flushPromises()
      expect(error).toHaveBeenCalledWith(expect.objectContaining({ message: '该账号已绑定飞书' }))
      error.mockRestore()
    })

    it('绑定遇到网络错误时显示中文兜底，不出现英文', async () => {
      const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => ({ close() {} })) as never)
      api.feishuStart.mockRejectedValue(new TypeError('Failed to fetch'))
      const { wrapper } = await mountMenu({ me: ME, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      await flushPromises()
      expect(error).toHaveBeenCalledTimes(1)
      const arg = error.mock.calls[0][0] as { message: string }
      expect(arg.message).toBe('请求失败，请检查网络后重试')
      expect(arg.message).not.toContain('Failed to fetch')
      error.mockRestore()
    })

    it('解绑成功但刷新 /me 失败时仍提示已解绑，不提示解绑失败', async () => {
      const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => ({ close() {} })) as never)
      const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => ({ close() {} })) as never)
      confirm.mockResolvedValue('confirm')
      api.unbindFeishu.mockResolvedValue(undefined)
      api.me.mockRejectedValue(new TypeError('Failed to fetch'))
      const { wrapper } = await mountMenu({ me: { ...ME, feishuBound: true }, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      await flushPromises()
      expect(success).toHaveBeenCalledWith('已解绑飞书')
      const texts = error.mock.calls.map((c) => JSON.stringify(c[0]))
      expect(texts.join()).not.toContain('解绑失败')
      success.mockRestore()
      error.mockRestore()
    })

    it('取消确认时不解绑', async () => {
      confirm.mockRejectedValue('cancel')
      const { wrapper } = await mountMenu({ me: { ...ME, feishuBound: true }, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      await flushPromises()
      expect(api.unbindFeishu).not.toHaveBeenCalled()
    })

    it.each(['unmount', 'switch'])('ignores unbind confirmation for a previous account (%s)', async (change) => {
      const approval = deferred<'confirm'>()
      confirm.mockReturnValueOnce(approval.promise)
      const me = { ...ME, feishuBound: true }
      const { wrapper } = await mountMenu({ me, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      expect(confirm).toHaveBeenCalledTimes(1)
      if (change === 'unmount') wrapper.unmount()
      else await wrapper.setProps({ me: { ...me, id: 2 } })
      approval.resolve('confirm')
      await flushPromises()
      expect(api.unbindFeishu).not.toHaveBeenCalled()
    })

    it('does not replace a new login with an old account refresh after unbinding', async () => {
      const old = deferred<Me>()
      confirm.mockResolvedValue('confirm')
      api.me.mockReturnValueOnce(old.promise)
      const { wrapper } = await mountMenu({ me: { ...ME, feishuBound: true }, feishuEnabled: true })
      await open(wrapper)
      await wrapper.findAll('.hub-account__item')[1].trigger('click')
      await flushPromises()
      expect(api.me).toHaveBeenCalledOnce()
      const next = { ...ME, id: 2, displayName: '新账号' }
      account.me = next
      await wrapper.setProps({ me: next })
      old.resolve(ME)
      await flushPromises()
      expect(account.me?.id).toBe(2)
    })

    it('discards a bind redirect after the originating account menu is gone', async () => {
      const old = deferred<{ authorizeUrl: string }>()
      api.feishuStart.mockReturnValueOnce(old.promise)
      const original = window.location
      Object.defineProperty(window, 'location', { configurable: true, value: { href: '/admin/' } })
      try {
        const { wrapper } = await mountMenu({ me: ME, feishuEnabled: true })
        await open(wrapper)
        await wrapper.findAll('.hub-account__item')[1].trigger('click')
        expect(api.feishuStart).toHaveBeenCalledWith('bind')
        wrapper.unmount()
        old.resolve({ authorizeUrl: 'https://accounts.feishu.cn/auth?state=old' })
        await flushPromises()
        expect(window.location.href).toBe('/admin/')
      } finally {
        Object.defineProperty(window, 'location', { configurable: true, value: original })
      }
    })
  })

  it('every role has 我的数据权限, which opens a readonly drawer loaded from getMyPermissions', async () => {
    for (const role of ['ADMIN', 'MEMBER'] as const) {
      document.body.innerHTML = ''
      api.getMyPermissions.mockReset()
      api.getPermissions.mockReset()
      api.getMyPermissions.mockResolvedValue({ version: 1, items: [] })
      api.listDatasources.mockResolvedValue([])
      api.listConnectors.mockResolvedValue([])
      const { wrapper } = await mountMenu({ me: { ...ME, role } })
      await wrapper.find('.hub-account__trigger').trigger('click')
      const item = wrapper.findAll('[role="menuitem"]').find((b) => b.text() === '我的数据权限')!
      expect(item).toBeTruthy()
      await item.trigger('click')
      await flushPromises()
      expect(api.getMyPermissions).toHaveBeenCalledTimes(1)
      expect(api.getPermissions).not.toHaveBeenCalled()
      expect(document.body.textContent).toContain('我的数据权限')
      // 只读：没有保存按钮
      expect([...document.body.querySelectorAll('button')].some((b) => b.textContent?.trim() === '保存')).toBe(false)
    }
  })
})
