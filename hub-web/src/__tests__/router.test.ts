import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory } from 'vue-router'
import { flushPromises, mount } from '@vue/test-utils'
import { setUnauthorizedHandler } from '../api/http'

function unauthorized() {
  return new Response(JSON.stringify({ error: 'UNAUTHORIZED', message: '未登录' }), {
    status: 401,
    headers: { 'Content-Type': 'application/json' },
  })
}

function okMe() {
  return new Response(JSON.stringify({ id: 1, username: 'admin' }), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  })
}

beforeEach(() => vi.resetModules())
afterEach(() => {
  vi.unstubAllGlobals()
  setUnauthorizedHandler(() => {})
})

function serverError() {
  return new Response(JSON.stringify({ error: 'INTERNAL', message: '平台库连接失败' }), {
    status: 500,
    headers: { 'Content-Type': 'application/json' },
  })
}

// 挂载整个应用（App + 路由），返回包装器和路由
async function mountApp() {
  const { default: ElementPlus } = await import('element-plus')
  const { createAppRouter } = await import('../router')
  const { default: App } = await import('../App.vue')
  const router = createAppRouter(createMemoryHistory())
  const wrapper = mount(App, { global: { plugins: [router, ElementPlus] }, attachTo: document.body })
  return { wrapper, router }
}

function buttonText(wrapper: { findAll: (s: string) => { text: () => string }[] }) {
  return wrapper.findAll('button').map((b) => b.text())
}

describe('D1: first entry when /me fails with a non-401 error', () => {
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('shows the error with a retry button instead of a blank page, and retry continues', async () => {
    const fetchMock = vi.fn(async (_url: string) => serverError())
    vi.stubGlobal('fetch', fetchMock)
    const { wrapper, router } = await mountApp()
    await router.push('/tokens').catch(() => {})
    await flushPromises()
    expect(wrapper.text()).toContain('平台库连接失败')
    expect(buttonText(wrapper)).toContain('重试')

    fetchMock.mockImplementation(async (url: string) => (url.endsWith('/me') ? okMe() : new Response('[]', { status: 200 })))
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/tokens'))
    expect(wrapper.text()).not.toContain('平台库连接失败')
    wrapper.unmount()
    // 首个用例要动态加载整个应用，冷启动或机器负载高时会超过默认的 5 秒，超时放宽到 15 秒
  }, 15_000)

  it('H3: the error page goes away once a later navigation succeeds', async () => {
    const fetchMock = vi.fn(async (_url: string) => serverError())
    vi.stubGlobal('fetch', fetchMock)
    const { wrapper, router } = await mountApp()
    await router.push('/tokens').catch(() => {})
    await flushPromises()
    expect(wrapper.text()).toContain('平台库连接失败')
    fetchMock.mockImplementation(async (url: string) => (url.endsWith('/me') ? okMe() : new Response('[]', { status: 200 })))
    await router.push('/audit').catch(() => {})
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/audit')
    expect(wrapper.text()).not.toContain('平台库连接失败')
    expect(wrapper.text()).toContain('审计')
    wrapper.unmount()
  })

  it('shows a Chinese message when the network fails', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('Failed to fetch') }))
    const { wrapper, router } = await mountApp()
    await router.push('/audit').catch(() => {})
    await flushPromises()
    expect(wrapper.text()).toContain('请求失败，请检查网络后重试')
    expect(wrapper.text()).not.toContain('Failed to fetch')
    wrapper.unmount()
  })

  it('shows a loading hint while the session is being checked', async () => {
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(() => {})))
    const { wrapper, router } = await mountApp()
    router.push('/tokens').catch(() => {})
    await flushPromises()
    expect(wrapper.text()).toContain('正在加载')
    wrapper.unmount()
  })

  it('router.onError catches a page that fails to load and offers a reload', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => okMe()))
    const { wrapper, router } = await mountApp()
    router.addRoute({ path: '/broken', component: () => Promise.reject(new TypeError('Failed to fetch dynamically imported module')) })
    await router.push('/broken').catch(() => {})
    await flushPromises()
    expect(wrapper.text()).toContain('页面加载失败')
    expect(buttonText(wrapper)).toContain('刷新页面')
    wrapper.unmount()
  })
})

describe('the account from /me', () => {
  afterEach(() => {
    document.body.innerHTML = ''
  })

  const meCalls = (fetchMock: { mock: { calls: unknown[][] } }) =>
    fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/me')).length

  // 像浏览器打开 #/tokens 一样：挂载时的首次导航直接进目标页，没有另一次导航与它并发
  async function openAt(path: string) {
    const { default: ElementPlus } = await import('element-plus')
    const { createAppRouter } = await import('../router')
    const { default: App } = await import('../App.vue')
    const history = createMemoryHistory()
    history.replace(path)
    const router = createAppRouter(history)
    const wrapper = mount(App, { global: { plugins: [router, ElementPlus] }, attachTo: document.body })
    await router.isReady()
    await flushPromises()
    return { wrapper, router }
  }

  it('entering the admin requests /me once; the layout reuses what the route guard got', async () => {
    const fetchMock = vi.fn(async (url: string) => (url.endsWith('/me') ? okMe() : new Response('[]', { status: 200 })))
    vi.stubGlobal('fetch', fetchMock)
    const { wrapper, router } = await openAt('/tokens')
    expect(router.currentRoute.value.path).toBe('/tokens')
    expect(meCalls(fetchMock)).toBe(1)
    expect(wrapper.find('.hub-account__name').text()).toBe('admin')
    wrapper.unmount()
  })

  it('logging in again fetches the account afresh', async () => {
    let name = 'admin'
    const fetchMock = vi.fn(async (url: string) => (url.endsWith('/me')
      ? new Response(JSON.stringify({ id: 1, username: name }), { status: 200, headers: { 'Content-Type': 'application/json' } })
      : new Response('[]', { status: 200 })))
    vi.stubGlobal('fetch', fetchMock)
    const { wrapper, router } = await openAt('/tokens')
    // 改密码、退出或会话过期都会回到登录页，之后用另一个账号登录
    await router.push('/login')
    await flushPromises()
    name = 'ops'
    await router.push('/audit')
    await flushPromises()
    expect(meCalls(fetchMock)).toBe(2)
    expect(wrapper.find('.hub-account__name').text()).toBe('ops')
    wrapper.unmount()
  })
})

describe('router', () => {
  function meOf(role: string) {
    return new Response(JSON.stringify({ id: 1, username: 'u', displayName: 'u', role }), {
      status: 200, headers: { 'Content-Type': 'application/json' },
    })
  }

  it('a member opening #/admins is replaced to the datasource page', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) => (url.endsWith('/me') ? meOf('MEMBER') : new Response('[]', { status: 200 }))))
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    const replace = vi.spyOn(router.options.history, 'replace')
    await router.push('/admins')
    expect(router.currentRoute.value.path).toBe('/datasources')
    // 回退不会再回到 /admins
    expect(replace).toHaveBeenCalled()
  })

  it('a member already signed in is also kept out of #/admins', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) => (url.endsWith('/me') ? meOf('MEMBER') : new Response('[]', { status: 200 }))))
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/audit')
    await router.push('/admins')
    expect(router.currentRoute.value.path).toBe('/datasources')
  })

  it('an admin can open #/admins', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) => (url.endsWith('/me') ? meOf('ADMIN') : new Response('[]', { status: 200 }))))
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/admins')
    expect(router.currentRoute.value.path).toBe('/admins')
  })

  it('redirects to login with original path when me() returns 401', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => unauthorized()))
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/tokens')
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/tokens')
  })

  it('a first visit without a session goes to login without an expiry message', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => unauthorized()))
    const { ElMessage } = await import('element-plus')
    const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => ({ close() {} })) as never)
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/tokens')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/tokens')
    expect(error).not.toHaveBeenCalled()
    error.mockRestore()
  })

  it('a 401 during use sends the user to login once', async () => {
    const fetchMock = vi.fn(async (url: string) => (url.endsWith('/me') ? okMe() : unauthorized()))
    vi.stubGlobal('fetch', fetchMock)
    const { createAppRouter } = await import('../router')
    const { api } = await import('../api/http')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/audit')
    expect(router.currentRoute.value.path).toBe('/audit')

    const replace = vi.spyOn(router, 'replace')
    await Promise.allSettled([api('GET', '/tokens'), api('GET', '/datasources')])
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/login'))
    expect(router.currentRoute.value.query.redirect).toBe('/audit')
    expect(replace).toHaveBeenCalledTimes(1)
  })

  it('session expiry on the audit page shows one message and redirects once', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: string) => (url.endsWith('/me') ? okMe() : unauthorized())))
    const { default: ElementPlus, ElMessage } = await import('element-plus')
    const error = vi.spyOn(ElMessage, 'error').mockImplementation((() => ({ close() {} })) as never)
    const { createAppRouter } = await import('../router')
    const router = createAppRouter(createMemoryHistory())
    await router.push('/audit')
    const replace = vi.spyOn(router, 'replace')
    const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [router, ElementPlus] } })
    await flushPromises()
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/login'))
    await flushPromises()
    expect(replace).toHaveBeenCalledTimes(1)
    expect(error).toHaveBeenCalledTimes(1)
    expect(error).toHaveBeenCalledWith('登录已过期，请重新登录')
    wrapper.unmount()
    error.mockRestore()
  })
})
