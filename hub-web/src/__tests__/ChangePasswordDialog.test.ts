import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '../api/http'
import { deferred } from './deferred'

const api = vi.hoisted(() => ({ changePassword: vi.fn() }))
vi.mock('../api/admin', () => api)

import ChangePasswordDialog from '../components/ChangePasswordDialog.vue'

async function mountDialog() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: { render: () => null } },
      { path: '/tokens', component: { render: () => null } },
    ],
  })
  router.push('/tokens')
  await router.isReady()
  const wrapper = mount(ChangePasswordDialog, {
    props: { modelValue: true },
    global: { plugins: [ElementPlus, router] },
    attachTo: document.body,
  })
  await flushPromises()
  return { wrapper, router }
}

function inputs(): HTMLInputElement[] {
  return [...document.body.querySelectorAll<HTMLInputElement>('.hub-password-dialog input[type="password"]')]
}

async function fill(current: string, next: string, confirm: string) {
  const [a, b, c] = inputs()
  for (const [el, v] of [[a, current], [b, next], [c, confirm]] as const) {
    el.value = v
    el.dispatchEvent(new Event('input'))
  }
  await flushPromises()
}

async function submit() {
  const btn = [...document.body.querySelectorAll('button')].find((b) => b.textContent?.trim() === '确认修改')!
  btn.click()
  await flushPromises()
  // 表单项的错误提示有 100 ms 防抖
  await new Promise((r) => setTimeout(r, 150))
}

const text = () => document.body.textContent ?? ''

describe('ChangePasswordDialog', () => {
  beforeEach(() => { api.changePassword.mockReset() })
  afterEach(() => {
    document.body.innerHTML = ''
    vi.restoreAllMocks()
  })

  it('has the three password fields', async () => {
    await mountDialog()
    expect(inputs()).toHaveLength(3)
    expect(text()).toContain('当前密码')
    expect(text()).toContain('新密码')
    expect(text()).toContain('确认新密码')
  })

  it('clears all entered credentials as soon as the dialog closes', async () => {
    const { wrapper } = await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-123')
    await wrapper.setProps({ modelValue: false })
    await flushPromises()
    expect(inputs().every((el) => el.value === '')).toBe(true)
  })

  it('does not clear a new draft when a previous change fails', async () => {
    const old = deferred()
    api.changePassword.mockReturnValueOnce(old.promise)
    const { wrapper } = await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-123')
    await submit()
    expect(api.changePassword).toHaveBeenCalledTimes(1)
    await wrapper.setProps({ modelValue: false })
    await wrapper.setProps({ modelValue: true })
    await flushPromises()
    await fill('next-current-password', 'next-new-password', 'next-new-password')
    old.reject(new ApiError(400, 'BAD_PASSWORD', '旧密码失败'))
    await flushPromises()
    expect(inputs()[0].value).toBe('next-current-password')
    expect(text()).not.toContain('旧密码失败')
  })

  it('prevents duplicate changes during validation and abandons validation when closed', async () => {
    const { wrapper } = await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-123')
    const send = () => document.body.querySelector('.hub-password-dialog form')!.dispatchEvent(new Event('submit'))
    send()
    await wrapper.setProps({ modelValue: false })
    await flushPromises()
    expect(api.changePassword).not.toHaveBeenCalled()
    await wrapper.setProps({ modelValue: true })
    await flushPromises()
    await fill('old-password-2', 'new-password-123', 'new-password-123')
    api.changePassword.mockRejectedValue(new ApiError(400, 'WEAK_PASSWORD', '新密码不合规'))
    send()
    send()
    await flushPromises()
    expect(api.changePassword).toHaveBeenCalledTimes(1)
    expect(api.changePassword).toHaveBeenCalledWith('old-password-2', 'new-password-123')
  })

  it('does not submit when the confirmation differs', async () => {
    await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-124')
    await submit()
    expect(api.changePassword).not.toHaveBeenCalled()
    expect(text()).toContain('两次输入的新密码不一致')
  })

  it('requires at least 12 characters', async () => {
    await mountDialog()
    await fill('old-password-1', 'short-pass', 'short-pass')
    await submit()
    expect(api.changePassword).not.toHaveBeenCalled()
    expect(text()).toContain('新密码至少 12 位')
  })

  it('rejects more than 72 bytes', async () => {
    await mountDialog()
    const long = '密'.repeat(25)
    await fill('old-password-1', long, long)
    await submit()
    expect(api.changePassword).not.toHaveBeenCalled()
    expect(text()).toContain('不超过 72 字节')
  })

  it('on success tells the user and goes to the login page', async () => {
    api.changePassword.mockResolvedValue(undefined)
    const success = vi.spyOn(ElMessage, 'success').mockImplementation((() => ({ close() {} })) as never)
    const { router } = await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-123')
    await submit()
    expect(api.changePassword).toHaveBeenCalledWith('old-password-1', 'new-password-123')
    expect(success).toHaveBeenCalledWith('密码已修改，请重新登录')
    expect(router.currentRoute.value.path).toBe('/login')
  })

  it('shows remaining attempts on BAD_PASSWORD and keeps the dialog open', async () => {
    api.changePassword.mockRejectedValueOnce(
      new ApiError(400, 'BAD_PASSWORD', '当前密码不正确', { error: 'BAD_PASSWORD', remainingAttempts: 3 }),
    )
    const { router } = await mountDialog()
    await fill('wrong-password', 'new-password-123', 'new-password-123')
    await submit()
    expect(text()).toContain('当前密码不正确，还可尝试 3 次')
    expect(router.currentRoute.value.path).toBe('/tokens')
    expect(inputs()[0].value).toBe('')
  })

  it('shows the server message for SAME_PASSWORD', async () => {
    api.changePassword.mockRejectedValueOnce(new ApiError(400, 'SAME_PASSWORD', '新密码不能与当前密码相同'))
    await mountDialog()
    await fill('old-password-1', 'old-password-1', 'old-password-1')
    await submit()
    expect(text()).toContain('新密码不能与当前密码相同')
  })

  it('shows the server message for WEAK_PASSWORD', async () => {
    api.changePassword.mockRejectedValueOnce(
      new ApiError(400, 'WEAK_PASSWORD', '新密码至少 12 位，且不超过 72 字节', { error: 'WEAK_PASSWORD' }),
    )
    await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-123')
    await submit()
    expect(text()).toContain('新密码至少 12 位，且不超过 72 字节')
  })

  it('counts length in code points like the server (emoji count once)', async () => {
    await mountDialog()
    // 6 个表情是 12 个 UTF-16 单元，但只有 6 个字符
    const emoji = '😀'.repeat(6)
    await fill('old-password-1', emoji, emoji)
    await submit()
    expect(api.changePassword).not.toHaveBeenCalled()
    expect(text()).toContain('新密码至少 12 位')
  })

  it('re-checks the confirmation when the new password changes', async () => {
    await mountDialog()
    await fill('old-password-1', 'new-password-123', 'new-password-124')
    await submit()
    expect(text()).toContain('两次输入的新密码不一致')
    const b = inputs()[1]
    b.value = 'new-password-124'
    b.dispatchEvent(new Event('input'))
    await flushPromises()
    await new Promise((r) => setTimeout(r, 150))
    expect(text()).not.toContain('两次输入的新密码不一致')
  })

  it('shows the lock time on TOO_MANY_ATTEMPTS', async () => {
    api.changePassword.mockRejectedValueOnce(
      new ApiError(429, 'TOO_MANY_ATTEMPTS', '尝试次数过多', { retryAfterSeconds: 600 }),
    )
    await mountDialog()
    await fill('wrong-password', 'new-password-123', 'new-password-123')
    await submit()
    expect(text()).toContain('尝试次数过多，请 10 分钟后再试')
  })
})
