import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { account } from '../../../session'
import { deferred } from '../../../__tests__/deferred'
import { ApiError } from '../../../api/http'
import { tokenRow } from './fixtures'

const api = vi.hoisted(() => ({
  createToken: vi.fn(),
  updateToken: vi.fn(),
  listAdmins: vi.fn(),
  setTokenAdmin: vi.fn(),
}))
vi.mock('../../../api/admin', () => api)

import TokenDialog from '../TokenDialog.vue'
import TokenLinkDialog from '../TokenLinkDialog.vue'

async function mountDialog(token = null as ReturnType<typeof tokenRow> | null) {
  const wrapper = mount(TokenDialog, {
    props: { modelValue: true, token },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

function button(text: string): HTMLButtonElement {
  const b = [...document.body.querySelectorAll('button')].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b as HTMLButtonElement
}

describe('TokenDialog 关联账号', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    account.me = { id: 1, username: 'admin', displayName: 'admin', role: 'ADMIN' } as never
    api.listAdmins.mockResolvedValue([
      { id: 5, displayName: '张三', status: 'ACTIVE' },
      { id: 6, displayName: '李四', status: 'DISABLED' },
      { id: 7, displayName: '王五', status: 'PENDING' },
    ])
    api.createToken.mockResolvedValue({ token: tokenRow(), rawToken: 'x', clientConfig: {} })
  })

  it('admin sees the account dropdown with ACTIVE accounts only', async () => {
    const wrapper = await mountDialog()
    expect(document.body.textContent).toContain('关联账号')
    const options = wrapper.findComponent({ name: 'ElSelect' }).findAllComponents({ name: 'ElOption' })
    expect(options.map((o) => o.props('label'))).toEqual(['张三'])
  })

  it('the chosen account is sent as adminId', async () => {
    const wrapper = await mountDialog()
    const input = document.body.querySelector('input[placeholder="使用者姓名"]') as HTMLInputElement
    input.value = '丁'
    input.dispatchEvent(new Event('input'))
    wrapper.findComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 5)
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.createToken).toHaveBeenCalledWith({ userName: '丁', expiresAt: null, remark: null, adminId: 5 })
  })

  it('without a choice no adminId is sent (standalone token)', async () => {
    await mountDialog()
    const input = document.body.querySelector('input[placeholder="使用者姓名"]') as HTMLInputElement
    input.value = '丁'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.createToken.mock.calls[0][0]).not.toHaveProperty('adminId')
  })

  it('a member sees no dropdown and the accounts are never requested', async () => {
    account.me = { id: 5, username: 'zs', displayName: '张三', role: 'MEMBER' } as never
    await mountDialog()
    expect(document.body.textContent).not.toContain('关联账号')
    expect(api.listAdmins).not.toHaveBeenCalled()
  })

  it('editing a token has no dropdown either: the link is changed from the list menu', async () => {
    await mountDialog(tokenRow({ id: 3 }))
    expect(document.body.textContent).not.toContain('关联账号')
  })

  it('submits the revision the edit started with and preserves the draft until refresh', async () => {
    const w = await mountDialog(tokenRow({ id: 7, revision: 'old' }))
    const input = w.get<HTMLInputElement>('input[placeholder="使用者姓名"]')
    await input.setValue('草稿')
    await w.setProps({ token: tokenRow({ id: 7, revision: 'new', userName: '他人修改' }) })
    api.updateToken.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '令牌已被他人修改，请刷新后重试'))
    button('确定').click()
    await flushPromises()
    expect(api.updateToken).toHaveBeenCalledWith(7, { userName: '草稿', expiresAt: null, remark: null, revision: 'old' })
    expect(input.element.value).toBe('草稿')
    expect(document.body.textContent).toContain('令牌已被他人修改')
    expect(w.emitted('update:modelValue')).toBeUndefined()
    expect(w.emitted('saved')).toBeUndefined()
    button('刷新').click()
    await flushPromises()
    expect(w.emitted('refresh')).toHaveLength(1)
    expect(w.emitted('update:modelValue')).toEqual([[false]])

    await w.setProps({ modelValue: false })
    await w.setProps({ modelValue: true, token: null })
    await flushPromises()
    expect(document.body.textContent).not.toContain('令牌已被他人修改')
    await w.get('input[placeholder="使用者姓名"]').setValue('新发令牌')
    button('确定').click()
    await flushPromises()
    expect(api.createToken.mock.calls[0][0]).not.toHaveProperty('revision')
    w.unmount()
  })

  it('keeps the opened revision and selection on a link conflict until explicit refresh', async () => {
    const w = mount(TokenLinkDialog, {
      props: { modelValue: true, token: tokenRow({ id: 7, revision: 'old' }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    })
    await flushPromises()
    const select = w.findComponent({ name: 'ElSelect' })
    select.vm.$emit('update:modelValue', 5)
    await w.setProps({ token: tokenRow({ id: 7, revision: 'new', adminId: 6 }) })
    api.setTokenAdmin.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '令牌已被他人修改，请刷新后重试'))
    button('确定').click()
    await flushPromises()
    expect(api.setTokenAdmin).toHaveBeenCalledWith(7, 5, 'old')
    expect(select.props('modelValue')).toBe(5)
    expect(document.body.textContent).toContain('令牌已被他人修改')
    expect(w.emitted('update:modelValue')).toBeUndefined()
    expect(w.emitted('saved')).toBeUndefined()
    button('刷新').click()
    await flushPromises()
    expect(w.emitted('refresh')).toHaveLength(1)
    expect(w.emitted('update:modelValue')).toEqual([[false]])
    w.unmount()
  })

  it('submits a single issuance even when the button is clicked twice before validation completes', async () => {
    const w = await mountDialog()
    await w.get('input[placeholder="使用者姓名"]').setValue('丁')
    button('确定').click()
    button('确定').click()
    await flushPromises()
    expect(api.createToken).toHaveBeenCalledTimes(1)
    expect(w.emitted('issued')).toHaveLength(1)
  })

  it('delivers a pending issuance once without closing a reopened draft or issuing twice', async () => {
    const created = { token: tokenRow(), rawToken: 'synthetic-token', clientConfig: {} }
    const old = deferred<typeof created>()
    api.createToken.mockReturnValueOnce(old.promise)
    const w = await mountDialog()
    await w.get('input[placeholder="使用者姓名"]').setValue('甲')
    button('确定').click()
    await flushPromises()
    expect(api.createToken).toHaveBeenCalledTimes(1)
    await w.setProps({ modelValue: false })
    await w.setProps({ modelValue: true })
    await flushPromises()
    const next = w.get<HTMLInputElement>('input[placeholder="使用者姓名"]')
    await next.setValue('乙')
    expect(button('确定').disabled).toBe(true)
    old.resolve(created)
    await flushPromises()
    expect(w.emitted('issued')).toEqual([[created]])
    expect(w.emitted('update:modelValue')).toBeUndefined()
    expect(next.element.value).toBe('乙')
    expect(button('确定').disabled).toBe(false)
  })

  it('ignores an older account list even when reopening another new-token form', async () => {
    const old = deferred<unknown[]>()
    api.listAdmins.mockReturnValueOnce(old.promise)
    const w = await mountDialog()
    await w.setProps({ modelValue: false })
    await w.setProps({ modelValue: true })
    await flushPromises()
    old.resolve([])
    await flushPromises()
    const options = w.findComponent({ name: 'ElSelect' }).findAllComponents({ name: 'ElOption' })
    expect(options.map((o) => o.props('label'))).toEqual(['张三'])
  })

  it('does not submit a new target with a previous validation result', async () => {
    const w = await mountDialog(tokenRow({ id: 1 }))
    button('确定').click()
    await w.setProps({ token: tokenRow({ id: 2, userName: '第二人' }) })
    await flushPromises()
    expect(api.updateToken).not.toHaveBeenCalled()
    expect(w.get<HTMLInputElement>('input[placeholder="使用者姓名"]').element.value).toBe('第二人')
  })

  it.each([true, false])('isolates an earlier token edit from a reopened edit (success=%s)', async (success) => {
    const old = deferred()
    api.updateToken.mockReturnValueOnce(old.promise)
    const w = await mountDialog(tokenRow({ id: 1 }))
    button('确定').click()
    await flushPromises()
    expect(api.updateToken).toHaveBeenCalledTimes(1)
    await w.setProps({ modelValue: false })
    await w.setProps({ modelValue: true, token: tokenRow({ id: 2 }) })
    await flushPromises()
    const input = w.get<HTMLInputElement>('input[placeholder="使用者姓名"]')
    await input.setValue('新草稿')
    if (success) old.resolve()
    else old.reject(new ApiError(409, 'CONFLICT', '上一个令牌已失效'))
    await flushPromises()
    expect(input.element.value).toBe('新草稿')
    expect(document.body.textContent).not.toContain('上一个令牌已失效')
    expect(w.emitted('update:modelValue')).toBeUndefined()
    if (success) expect(w.emitted('saved')).toHaveLength(1)
  })

  it.each([true, false])('isolates an earlier link request from a new token (success=%s)', async (success) => {
    const old = deferred()
    api.setTokenAdmin.mockReturnValueOnce(old.promise)
    const w = mount(TokenLinkDialog, {
      props: { modelValue: true, token: tokenRow({ id: 1 }) },
      global: { plugins: [ElementPlus] }, attachTo: document.body,
    })
    await flushPromises()
    w.findComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 5)
    await flushPromises()
    button('确定').click()
    await flushPromises()
    expect(api.setTokenAdmin).toHaveBeenCalledWith(1, 5)
    await w.setProps({ modelValue: false })
    await w.setProps({ modelValue: true, token: tokenRow({ id: 2 }) })
    await flushPromises()
    if (success) old.resolve()
    else old.reject(new ApiError(409, 'CONFLICT', '上一个关联失败'))
    await flushPromises()
    expect(document.body.textContent).not.toContain('上一个关联失败')
    expect(w.emitted('update:modelValue')).toBeUndefined()
    if (success) expect(w.emitted('saved')).toHaveLength(1)
  })
})
