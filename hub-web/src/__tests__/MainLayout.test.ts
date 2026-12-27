import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter } from 'vue-router'
import { deferred } from './deferred'

const api = vi.hoisted(() => ({ logout: vi.fn(), changePassword: vi.fn(), listAdmins: vi.fn(), approveAdmin: vi.fn(), feishuConfig: vi.fn() }))
const message = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
vi.mock('element-plus', async (orig) => {
  const actual = await orig<typeof import('element-plus')>()
  return { ...actual, ElMessage: Object.assign(vi.fn(), actual.ElMessage, message) }
})
vi.mock('../api/admin', () => api)

import MainLayout from '../layouts/MainLayout.vue'
import AdminListView from '../views/admin/AdminListView.vue'
import { account } from '../session'

function setWidth(width: number) {
  Object.defineProperty(window, 'innerWidth', { configurable: true, value: width })
  window.dispatchEvent(new Event('resize'))
}

async function mountAt(path: string, adminsPage: object = { render: () => null }) {
  const page = { render: () => null }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: page },
      {
        path: '/',
        component: MainLayout,
        children: [
          { path: 'datasources', component: page },
          { path: 'tokens', component: page },
          { path: 'audit', component: page },
          { path: 'admins', component: adminsPage },
        ],
      },
    ],
  })
  router.push(path)
  await router.isReady()
  const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [ElementPlus, router] }, attachTo: document.body })
  await flushPromises()
  return { wrapper, router }
}

describe('MainLayout', () => {
  beforeEach(() => {
    // 账号信息由路由守卫写入共享状态，布局只读不请求
    account.me = { id: 1, username: 'admin', displayName: 'admin', role: 'ADMIN', hasPassword: true, feishuBound: false, avatar: null, loginAt: '2026-12-10T01:12:00Z', sessionExpiresAt: '2026-12-10T13:12:00Z' }
    account.pending = 0
    api.listAdmins.mockReset()
    api.listAdmins.mockResolvedValue([])
    api.feishuConfig.mockReset()
    api.feishuConfig.mockResolvedValue({ enabled: true })
    message.success.mockReset()
    message.error.mockReset()
    setWidth(1280)
  })
  afterEach(() => {
    setWidth(1024)
    document.body.innerHTML = ''
  })

  it('wide: brand, four nav items for an admin with icons, the current one selected, full account block', async () => {
    const { wrapper } = await mountAt('/tokens')
    const aside = wrapper.find('.hub-aside')
    expect(aside.classes()).not.toContain('is-collapsed')
    expect(wrapper.find('.hub-brand').text()).toContain('MCP Hub')

    const items = wrapper.findAll('.hub-nav__item')
    expect(items.map((i) => i.text())).toEqual(['数据源', '令牌', '审计', '管理员'])
    items.forEach((i) => expect(i.find('svg').exists()).toBe(true))
    expect(items[1].classes()).toContain('is-active')
    expect(items[0].classes()).not.toContain('is-active')
    expect(items[2].classes()).not.toContain('is-active')

    expect(wrapper.find('.hub-account__name').text()).toBe('admin')
    expect(wrapper.find('.hub-account__avatar').text()).toBe('A')
  })

  it('narrow (<960): sidebar collapses and the account block shows only the avatar', async () => {
    setWidth(900)
    const { wrapper } = await mountAt('/datasources')
    expect(wrapper.find('.hub-aside').classes()).toContain('is-collapsed')
    expect(wrapper.find('.hub-account__avatar').exists()).toBe(true)
    expect(wrapper.find('.hub-account__name').exists()).toBe(false)
    const items = wrapper.findAll('.hub-nav__item')
    expect(items).toHaveLength(4)
    expect(items[0].attributes('aria-label')).toBe('数据源')
    expect(items[0].find('svg').exists()).toBe(true)
    expect(items[0].classes()).toContain('is-active')
  })

  it('collapses and expands when the window is resized', async () => {
    const { wrapper } = await mountAt('/audit')
    expect(wrapper.find('.hub-aside').classes()).not.toContain('is-collapsed')
    setWidth(600)
    await flushPromises()
    expect(wrapper.find('.hub-aside').classes()).toContain('is-collapsed')
    setWidth(1280)
    await flushPromises()
    expect(wrapper.find('.hub-aside').classes()).not.toContain('is-collapsed')
  })

  it('renders the page inside the main area', async () => {
    const { wrapper } = await mountAt('/audit')
    expect(wrapper.find('main.hub-main').exists()).toBe(true)
  })

  describe('the 管理员 nav item', () => {
    const pending = (id: number) => ({ id, displayName: `p${id}`, role: 'MEMBER', status: 'PENDING', hasPassword: false, feishuBound: true, avatar: null, appliedAt: null })

    it('is hidden from members and they do not request the account list', async () => {
      account.me = { ...account.me!, role: 'MEMBER' }
      const { wrapper } = await mountAt('/datasources')
      expect(wrapper.findAll('.hub-nav__item').map((i) => i.text())).toEqual(['数据源', '令牌', '审计'])
      expect(api.listAdmins).not.toHaveBeenCalled()
    })

    it('is shown to admins after 审计, with the pending count as a badge', async () => {
      api.listAdmins.mockResolvedValue([pending(1), pending(2), { ...pending(3), status: 'ACTIVE' }])
      const { wrapper } = await mountAt('/datasources')
      const items = wrapper.findAll('.hub-nav__item')
      expect(items.map((i) => i.text())).toEqual(['数据源', '令牌', '审计', '管理员2'])
      expect(items[3].find('svg').exists()).toBe(true)
      expect(items[3].find('.hub-nav__badge').text()).toBe('2')
    })

    it('shows no badge when nothing is pending', async () => {
      const { wrapper } = await mountAt('/datasources')
      expect(wrapper.findAll('.hub-nav__item')).toHaveLength(4)
      expect(wrapper.find('.hub-nav__badge').exists()).toBe(false)
    })

    it('refreshes the badge on route changes and does not poll', async () => {
      vi.useFakeTimers()
      try {
        api.listAdmins.mockResolvedValue([pending(1)])
        const { wrapper, router } = await mountAt('/datasources')
        expect(wrapper.find('.hub-nav__badge').text()).toBe('1')
        expect(api.listAdmins).toHaveBeenCalledTimes(1)
        await vi.advanceTimersByTimeAsync(10 * 60 * 1000)
        expect(api.listAdmins).toHaveBeenCalledTimes(1)
        api.listAdmins.mockResolvedValue([pending(1), pending(2), pending(3)])
        await router.push('/audit')
        await flushPromises()
        expect(api.listAdmins).toHaveBeenCalledTimes(2)
        expect(wrapper.find('.hub-nav__badge').text()).toBe('3')
      } finally {
        vi.useRealTimers()
      }
    })

    it('approving on the 管理员 page updates the badge at once', async () => {
      const active = { ...pending(9), status: 'ACTIVE' }
      api.listAdmins.mockResolvedValueOnce([pending(1), pending(2), active])
      api.listAdmins.mockResolvedValue([pending(2), { ...pending(1), status: 'ACTIVE' }, active])
      api.approveAdmin.mockResolvedValue(undefined)
      const { wrapper } = await mountAt('/admins', AdminListView)
      expect(api.listAdmins).toHaveBeenCalledOnce()
      expect(wrapper.find('.hub-nav__badge').text()).toBe('2')
      await wrapper.find('.admin-pending__row button.row-btn').trigger('click')
      await flushPromises()
      expect(api.approveAdmin).toHaveBeenCalledWith(1)
      expect(wrapper.find('.hub-nav__badge').text()).toBe('1')
    })

    it('ignores a slow badge request from the preceding route after an approval', async () => {
      const old = deferred<ReturnType<typeof pending>[]>()
      api.listAdmins.mockReturnValueOnce(old.promise).mockResolvedValue([pending(9)])
      const { wrapper, router } = await mountAt('/tokens', AdminListView)
      await router.push('/admins')
      await flushPromises()
      expect(wrapper.get('.hub-nav__badge').text()).toBe('1')
      api.listAdmins.mockResolvedValue([{ ...pending(9), status: 'ACTIVE' }])
      await wrapper.get('.admin-pending__row button').trigger('click')
      await flushPromises()
      expect(wrapper.find('.hub-nav__badge').exists()).toBe(false)
      old.resolve([pending(9)])
      await flushPromises()
      expect(wrapper.get('.hub-page-header__summary').text()).toContain('0 个待审批')
      expect(wrapper.find('.hub-nav__badge').exists()).toBe(false)
      wrapper.unmount()
    })

    it('a failed refresh keeps the layout working', async () => {
      api.listAdmins.mockRejectedValue(new Error('boom'))
      const { wrapper } = await mountAt('/datasources')
      expect(wrapper.findAll('.hub-nav__item')).toHaveLength(4)
      expect(wrapper.find('.hub-nav__badge').exists()).toBe(false)
    })
  })
  describe('飞书绑定结果提示', () => {
    it('?feishu=bound 弹出成功提示并清掉参数', async () => {
      const { router } = await mountAt('/datasources?feishu=bound')
      expect(message.success).toHaveBeenCalledWith('已绑定飞书，下次可以扫码登录')
      expect(router.currentRoute.value.query).toEqual({})
    })

    it('?feishu_error=bind_conflict 弹出对应错误文案，只清掉飞书参数', async () => {
      const { router } = await mountAt('/datasources?feishu_error=bind_conflict&keep=1')
      expect(message.error).toHaveBeenCalledWith('这个飞书账号已绑定其他账号或已提交申请')
      expect(router.currentRoute.value.query).toEqual({ keep: '1' })
    })

    it('不认识的编码不弹提示，参数照样清掉', async () => {
      const { router } = await mountAt('/datasources?feishu_error=whatever')
      expect(message.error).not.toHaveBeenCalled()
      expect(router.currentRoute.value.query).toEqual({})
    })

    it('飞书配置接口失败时按未配置处理，不影响布局', async () => {
      api.feishuConfig.mockRejectedValue(new Error('x'))
      const { wrapper } = await mountAt('/datasources')
      await wrapper.find('.hub-account__trigger').trigger('click')
      expect(wrapper.text()).not.toContain('绑定飞书')
    })

    it('飞书已配置时账号菜单显示绑定飞书', async () => {
      const { wrapper } = await mountAt('/datasources')
      await wrapper.find('.hub-account__trigger').trigger('click')
      expect(wrapper.text()).toContain('绑定飞书')
    })
  })
})
