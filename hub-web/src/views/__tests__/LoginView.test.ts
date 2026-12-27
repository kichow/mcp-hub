import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '../../api/http'

const login = vi.hoisted(() => vi.fn())
const feishuConfig = vi.hoisted(() => vi.fn())
const feishuStart = vi.hoisted(() => vi.fn())
vi.mock('../../api/admin', () => ({ login, feishuConfig, feishuStart }))

const loadQrSdk = vi.hoisted(() => vi.fn())
const renderQr = vi.hoisted(() => vi.fn())
vi.mock('../../composables/feishuQr', () => ({ loadQrSdk, renderQr }))

import LoginView from '../LoginView.vue'
import loginSource from '../LoginView.vue?raw'

// 卡片在配置查询完成前用 v-show 隐藏，未挂到文档上时 isVisible 不可靠，直接看内联样式
function cardShown(wrapper: { find: (s: string) => { attributes: (n: string) => string | undefined } }) {
  return !(wrapper.find('.hub-login__card').attributes('style') ?? '').includes('display: none')
}

// start 接口的返回：跳转用新版地址，二维码用旧版地址，两者 state 相同
function started(state: string) {
  return {
    authorizeUrl: `https://accounts.feishu.cn/auth?state=${state}`,
    qrAuthorizeUrl: `https://passport.feishu.cn/qr?state=${state}`,
  }
}

// 模拟页面切到后台或回到前台
let pageHidden = false
Object.defineProperty(document, 'hidden', { configurable: true, get: () => pageHidden })

async function mountAt(path: string) {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: LoginView },
      { path: '/tokens', component: { render: () => null } },
      { path: '/datasources', component: { render: () => null } },
    ],
  })
  router.push(path)
  await router.isReady()
  const wrapper = mount(LoginView, { global: { plugins: [ElementPlus, router] } })
  return { wrapper, router }
}

// 每个用例结束后卸载页面，免得上一个用例留下的 visibilitychange 监听和定时器影响下一个
enableAutoUnmount(afterEach)

describe('LoginView', () => {
  beforeEach(() => {
    login.mockReset()
    feishuConfig.mockReset().mockResolvedValue({ enabled: false })
    feishuStart.mockReset().mockResolvedValue(started('s1'))
    loadQrSdk.mockReset().mockResolvedValue(undefined)
    renderQr.mockReset().mockReturnValue(() => {})
  })

  it('submits credentials and navigates to redirect', async () => {
    login.mockResolvedValue(undefined)
    const { wrapper, router } = await mountAt('/login?redirect=/tokens')
    await wrapper.find('input[type="text"]').setValue('admin')
    await wrapper.find('input[type="password"]').setValue('secret')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(login).toHaveBeenCalledWith('admin', 'secret')
    expect(router.currentRoute.value.path).toBe('/tokens')
  })

  it('shows server message on failed login', async () => {
    login.mockImplementationOnce(async () => {
      throw new ApiError(401, 'UNAUTHORIZED', '用户名或密码错误')
    })
    const { wrapper, router } = await mountAt('/login')
    await wrapper.find('input[type="text"]').setValue('admin')
    await wrapper.find('input[type="password"]').setValue('bad')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('用户名或密码错误')
    expect((wrapper.find('input[type="password"]').element as HTMLInputElement).value).toBe('')
    expect((wrapper.find('input[type="text"]').element as HTMLInputElement).value).toBe('admin')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('shows a Chinese message on network errors', async () => {
    login.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const { wrapper } = await mountAt('/login')
    await wrapper.find('input[type="text"]').setValue('admin')
    await wrapper.find('input[type="password"]').setValue('x')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('请求失败，请检查网络后重试')
    expect(wrapper.text()).not.toContain('Failed to fetch')
  })

  it('shows the brand, the title and the forgot-password hint', async () => {
    const { wrapper } = await mountAt('/login')
    expect(wrapper.find('.hub-login__brand').text()).toContain('MCP Hub')
    expect(wrapper.find('.hub-login__brand svg').exists()).toBe(true)
    expect(wrapper.find('.hub-login__title').text()).toBe('MCP Hub · 管理后台')
    expect(wrapper.text()).toContain('MCP HUB · ADMIN CONSOLE')
    expect(wrapper.text()).toContain('忘记密码请联系平台管理员重置')
  })

  it('页面源码里没有别家的名称', () => {
    // 别家名称的中文和英文写法都用转义或拼接表示，免得本测试文件自己被 grep 命中
    for (const word of ['\u4e01\u4e01', '\u9489\u9489', 'DING'.repeat(2)]) {
      expect(loginSource.toUpperCase()).not.toContain(word)
    }
  })

  async function failWith(err: unknown) {
    login.mockRejectedValueOnce(err)
    const { wrapper } = await mountAt('/login')
    await wrapper.find('input[type="text"]').setValue('admin')
    await wrapper.find('input[type="password"]').setValue('bad')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    return wrapper
  }

  it('401 with remainingAttempts shows how many tries are left', async () => {
    const wrapper = await failWith(
      new ApiError(401, 'UNAUTHORIZED', '用户名或密码错误', { error: 'UNAUTHORIZED', remainingAttempts: 3 }),
    )
    expect(wrapper.text()).toContain('用户名或密码错误，还可尝试 3 次')
  })

  it('401 with no attempts left says the next try is locked', async () => {
    const wrapper = await failWith(
      new ApiError(401, 'UNAUTHORIZED', '用户名或密码错误', { remainingAttempts: 0 }),
    )
    expect(wrapper.text()).toContain('用户名或密码错误，已达到尝试上限，请稍后再试')
  })

  it('429 TOO_MANY_ATTEMPTS shows the lock time in minutes (rounded up)', async () => {
    const wrapper = await failWith(
      new ApiError(429, 'TOO_MANY_ATTEMPTS', '登录失败次数过多', { error: 'TOO_MANY_ATTEMPTS', retryAfterSeconds: 841 }),
    )
    expect(wrapper.text()).toContain('登录失败次数过多，请 15 分钟后再试')
  })

  it('429 with less than a minute left still says 1 minute', async () => {
    const wrapper = await failWith(
      new ApiError(429, 'TOO_MANY_ATTEMPTS', '登录失败次数过多', { retryAfterSeconds: 5 }),
    )
    expect(wrapper.text()).toContain('登录失败次数过多，请 1 分钟后再试')
  })

  it('LOGIN_BUSY shows the server message as is', async () => {
    const wrapper = await failWith(new ApiError(429, 'LOGIN_BUSY', '登录请求过多，请稍后再试', { error: 'LOGIN_BUSY' }))
    expect(wrapper.text()).toContain('登录请求过多，请稍后再试')
    expect(wrapper.text()).not.toContain('分钟后再试')
  })

  describe('飞书扫码', () => {
    afterEach(() => vi.useRealTimers())

    it('未配置飞书时只有账号密码表单，没有二维码栏和 ⓘ 提示', async () => {
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      expect(cardShown(wrapper)).toBe(true)
      expect(wrapper.find('form').exists()).toBe(true)
      expect(wrapper.find('.hub-login__qr').exists()).toBe(false)
      expect(wrapper.find('.hub-login__tip').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('扫码登录')
      expect(wrapper.text()).not.toContain('应急使用')
      expect(wrapper.find('.hub-login__panel').classes()).not.toContain('is-split')
      expect(feishuStart).not.toHaveBeenCalled()
    })

    it('已配置飞书时二维码栏和账号密码表单同时显示，没有切换入口', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      expect(cardShown(wrapper)).toBe(true)
      expect(wrapper.find('.hub-login__qr').text()).toContain('扫码登录')
      expect(wrapper.find('.hub-login__qr').text()).toContain('打开飞书扫一扫登录')
      expect(wrapper.find('#hub-feishu-qr').exists()).toBe(true)
      expect(wrapper.find('.hub-login__form form').exists()).toBe(true)
      expect(wrapper.find('.hub-login__panel').classes()).toContain('is-split')
      expect(wrapper.find('.hub-login__tip').text()).toContain('账号密码登录仅供初始管理员应急使用')
      // 二维码用旧版地址
      expect(renderQr).toHaveBeenCalledWith('hub-feishu-qr', 'https://passport.feishu.cn/qr?state=s1')
      expect(wrapper.text()).not.toContain('改用账号密码登录')
      expect(wrapper.text()).not.toContain('改用飞书扫码登录')
    })

    it('两栏同时显示时仍可用账号密码登录', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      login.mockResolvedValue(undefined)
      const { wrapper, router } = await mountAt('/login?redirect=/tokens')
      await flushPromises()
      await wrapper.find('input[type="text"]').setValue('admin')
      await wrapper.find('input[type="password"]').setValue('secret')
      await wrapper.find('form').trigger('submit')
      await flushPromises()
      expect(login).toHaveBeenCalledWith('admin', 'secret')
      expect(router.currentRoute.value.path).toBe('/tokens')
    })

    it('「下载飞书 App」新窗口打开飞书下载页', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      const link = wrapper.findAll('a').find((a) => a.text() === '下载飞书 App')
      expect(link).toBeTruthy()
      expect(link!.attributes('href')).toBe('https://www.feishu.cn/download')
      expect(link!.attributes('target')).toBe('_blank')
      expect(link!.attributes('rel')).toContain('noopener')
    })

    it('SDK 加载失败时左栏显示「二维码加载失败」和「在飞书页面登录」，右栏表单仍在，点击整页跳转', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      loadQrSdk.mockRejectedValue(new Error('timeout'))
      const originalLocation = window.location
      Object.defineProperty(window, 'location', { configurable: true, value: { href: 'http://localhost/admin/' } })
      try {
        const { wrapper } = await mountAt('/login')
        await flushPromises()
        expect(renderQr).not.toHaveBeenCalled()
        const qr = wrapper.find('.hub-login__qr')
        expect(qr.text()).toContain('二维码加载失败')
        expect(qr.find('#hub-feishu-qr').exists()).toBe(false)
        expect(wrapper.find('.hub-login__form form').exists()).toBe(true)
        const btn = qr.findAll('button').find((b) => b.text().includes('在飞书页面登录'))
        expect(btn).toBeTruthy()
        await btn!.trigger('click')
        await flushPromises()
        expect(window.location.href).toBe('https://accounts.feishu.cn/auth?state=s1')
      } finally {
        Object.defineProperty(window, 'location', { configurable: true, value: originalLocation })
      }
    })

    it('start 接口失败同样在左栏显示加载失败，右栏表单仍在', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      feishuStart.mockRejectedValueOnce(new ApiError(500, 'INTERNAL', '服务异常'))
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      const qr = wrapper.find('.hub-login__qr')
      expect(qr.text()).toContain('二维码加载失败')
      expect(qr.text()).toContain('在飞书页面登录')
      expect(wrapper.find('.hub-login__form form').exists()).toBe(true)
    })

    // 二维码的过期按真实时间判断，Date 也要一起模拟
    const fakeClock = () => vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })

    it('页面在前台时满 5 分钟自动换新二维码，不显示遮罩', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(1)

      feishuStart.mockResolvedValueOnce(started('s2'))
      vi.advanceTimersByTime(5 * 60 * 1000 + 10 * 1000)
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(2)
      expect(renderQr).toHaveBeenLastCalledWith('hub-feishu-qr', 'https://passport.feishu.cn/qr?state=s2')
      expect(wrapper.find('.hub-login__qr-expired').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('二维码已过期，点击刷新')
    })

    it('页面在后台时不刷新，超过 5 分钟后回到前台立即换新码', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      pageHidden = true
      try {
        vi.advanceTimersByTime(6 * 60 * 1000)
        await flushPromises()
        expect(feishuStart).toHaveBeenCalledTimes(1)

        feishuStart.mockResolvedValueOnce(started('s2'))
        pageHidden = false
        document.dispatchEvent(new Event('visibilitychange'))
        await flushPromises()
        expect(feishuStart).toHaveBeenCalledTimes(2)
        expect(renderQr).toHaveBeenLastCalledWith('hub-feishu-qr', 'https://passport.feishu.cn/qr?state=s2')
        expect(wrapper.find('.hub-login__qr-expired').exists()).toBe(false)
      } finally {
        pageHidden = false
      }
    })

    it('回到前台时还没满 5 分钟不刷新', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      await mountAt('/login')
      await flushPromises()
      vi.advanceTimersByTime(2 * 60 * 1000)
      document.dispatchEvent(new Event('visibilitychange'))
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(1)
    })

    it('自动刷新失败时显示「二维码已过期，点击刷新」，点击后重试', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()

      feishuStart.mockRejectedValueOnce(new TypeError('Failed to fetch'))
      vi.advanceTimersByTime(5 * 60 * 1000 + 10 * 1000)
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(2)
      expect(wrapper.text()).toContain('二维码已过期，点击刷新')
      expect(wrapper.find('.hub-login__qr-failed').exists()).toBe(false)
      // 遮罩出现后不再自动重试，等用户点击
      vi.advanceTimersByTime(60 * 1000)
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(2)

      feishuStart.mockResolvedValueOnce(started('s3'))
      await wrapper.find('.hub-login__qr-expired').trigger('click')
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(3)
      expect(renderQr).toHaveBeenLastCalledWith('hub-feishu-qr', 'https://passport.feishu.cn/qr?state=s3')
      expect(wrapper.text()).not.toContain('二维码已过期，点击刷新')
    })

    it('卸载后移除 visibilitychange 监听，也不再自动刷新', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      const remove = vi.spyOn(document, 'removeEventListener')
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      wrapper.unmount()
      expect(remove).toHaveBeenCalledWith('visibilitychange', expect.any(Function))
      vi.advanceTimersByTime(10 * 60 * 1000)
      document.dispatchEvent(new Event('visibilitychange'))
      await flushPromises()
      expect(feishuStart).toHaveBeenCalledTimes(1)
      remove.mockRestore()
    })

    it('「在飞书页面登录」每次都重新取授权地址，不用缓存的旧地址', async () => {
      fakeClock()
      feishuConfig.mockResolvedValue({ enabled: true })
      const originalLocation = window.location
      Object.defineProperty(window, 'location', { configurable: true, value: { href: 'http://localhost/admin/' } })
      try {
        const { wrapper } = await mountAt('/login')
        await flushPromises()
        // 二维码成功显示过；之后自动刷新失败，再手动刷新也失败，左栏变成加载失败
        feishuStart.mockRejectedValueOnce(new TypeError('Failed to fetch'))
        vi.advanceTimersByTime(5 * 60 * 1000 + 10 * 1000)
        await flushPromises()
        feishuStart.mockRejectedValueOnce(new TypeError('Failed to fetch'))
        await wrapper.find('.hub-login__qr-expired').trigger('click')
        await flushPromises()
        expect(wrapper.find('.hub-login__qr').text()).toContain('二维码加载失败')
        expect(feishuStart).toHaveBeenCalledTimes(3)

        feishuStart.mockResolvedValueOnce(started('s4'))
        const btn = wrapper.find('.hub-login__qr').findAll('button').find((b) => b.text().includes('在飞书页面登录'))
        await btn!.trigger('click')
        await flushPromises()
        expect(feishuStart).toHaveBeenCalledTimes(4)
        expect(feishuStart).toHaveBeenLastCalledWith('login')
        // 跳转用新版地址
        expect(window.location.href).toBe('https://accounts.feishu.cn/auth?state=s4')
      } finally {
        Object.defineProperty(window, 'location', { configurable: true, value: originalLocation })
      }
    })

    it('跳转失败的提示显示在左栏，右栏密码表单不受影响', async () => {
      feishuConfig.mockResolvedValue({ enabled: true })
      feishuStart.mockRejectedValueOnce(new ApiError(500, 'INTERNAL', '服务异常'))
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      feishuStart.mockRejectedValueOnce(new ApiError(503, 'UNAVAILABLE', '飞书暂不可用'))
      const btn = wrapper.find('.hub-login__qr').findAll('button').find((b) => b.text().includes('在飞书页面登录'))
      await btn!.trigger('click')
      await flushPromises()
      expect(wrapper.find('.hub-login__qr').text()).toContain('飞书暂不可用')
      expect(wrapper.find('.hub-login__form').text()).not.toContain('飞书暂不可用')
      expect(wrapper.find('.hub-login__form .el-alert').exists()).toBe(false)
    })

    it('页面卸载时调用 renderQr 返回的清理函数', async () => {
      const stop = vi.fn()
      renderQr.mockReturnValue(stop)
      feishuConfig.mockResolvedValue({ enabled: true })
      const { wrapper } = await mountAt('/login')
      await flushPromises()
      wrapper.unmount()
      expect(stop).toHaveBeenCalled()
    })

    it('?feishu=applied 显示提示并清掉地址参数', async () => {
      const { wrapper, router } = await mountAt('/login?feishu=applied&redirect=/tokens')
      await flushPromises()
      const alert = wrapper.find('.el-alert')
      expect(alert.text()).toContain('已提交申请，等待管理员审批')
      expect(alert.classes()).toContain('el-alert--info')
      expect(router.currentRoute.value.query).toEqual({ redirect: '/tokens' })
    })

    it('?feishu=rejected 用错误样式', async () => {
      const { wrapper } = await mountAt('/login?feishu=rejected')
      await flushPromises()
      const alert = wrapper.find('.el-alert')
      expect(alert.text()).toContain('申请未通过，请联系管理员')
      expect(alert.classes()).toContain('el-alert--error')
    })

    it('?feishu_error=no_permission 显示错误并清掉地址参数', async () => {
      const { wrapper, router } = await mountAt('/login?feishu_error=no_permission')
      await flushPromises()
      const alert = wrapper.find('.el-alert')
      expect(alert.text()).toContain('你不在这个飞书应用的可用范围内，请联系管理员')
      expect(alert.classes()).toContain('el-alert--error')
      expect(router.currentRoute.value.query).toEqual({})
    })
  })
})
