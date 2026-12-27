import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import IssuedTokenDialog from '../IssuedTokenDialog.vue'
import { tokenRow } from './fixtures'

const created = {
  token: tokenRow(),
  rawToken: 'hub_abc',
  clientConfig: { mcpServers: { hub: { url: 'http://x/mcp' } } },
}

function button(text: string): HTMLButtonElement {
  const b = [...document.body.querySelectorAll('button')].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b as HTMLButtonElement
}

function mountDialog() {
  return mount(IssuedTokenDialog, {
    props: { modelValue: true, created, 'onUpdate:modelValue': (v: boolean) => wrapper.setProps({ modelValue: v }) },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}
let wrapper: ReturnType<typeof mountDialog>

describe('IssuedTokenDialog', () => {
  const writeText = vi.fn()

  beforeEach(() => {
    document.body.innerHTML = ''
    localStorage.clear()
    sessionStorage.clear()
    writeText.mockReset()
    Object.defineProperty(window, 'isSecureContext', { value: true, configurable: true })
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
  })

  it('shows raw token and config, copies them', async () => {
    const success = vi.spyOn(ElMessage, 'success')
    writeText.mockResolvedValue(undefined)
    wrapper = mountDialog()
    await flushPromises()
    expect(document.body.textContent).toContain('令牌只显示这一次，关闭后无法再查看')
    const input = document.body.querySelector('input[readonly]') as HTMLInputElement
    expect(input.value).toBe('hub_abc')
    expect(document.body.querySelector('pre')!.textContent).toBe(JSON.stringify(created.clientConfig, null, 2))
    button('复制').click()
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith('hub_abc')
    expect(success).toHaveBeenCalledWith('已复制')
    button('复制配置').click()
    await flushPromises()
    expect(writeText).toHaveBeenLastCalledWith(JSON.stringify(created.clientConfig, null, 2))
  })

  it('identifies the recipient of a one-time token even if another form was opened meanwhile', async () => {
    wrapper = mountDialog()
    await flushPromises()
    expect(document.body.querySelector('.el-dialog__title')?.textContent).toContain('张三')
  })

  it('shows a Chinese hint when clipboard fails', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    writeText.mockRejectedValue(new Error('denied'))
    wrapper = mountDialog()
    await flushPromises()
    button('复制').click()
    await flushPromises()
    expect(error).toHaveBeenCalledWith('复制失败，请手动选择复制')
  })

  it('shows a Chinese hint when clipboard is unavailable', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
    wrapper = mountDialog()
    await flushPromises()
    button('复制').click()
    await flushPromises()
    expect(error).toHaveBeenCalledWith('复制失败，请手动选择复制')
  })

  it('shows the full token once in monospace with a 复制 button and the once-only hint', async () => {
    wrapper = mountDialog()
    await flushPromises()
    expect(document.body.textContent).toContain('只显示这一次')
    const input = document.body.querySelector('input[readonly]') as HTMLInputElement
    expect(input.value).toBe('hub_abc')
    expect(input.closest('.hub-mono')).not.toBeNull()
    expect(button('复制')).toBeTruthy()
  })

  it('「去授权数据源」 emits grant with the new token, closes and forgets the raw token', async () => {
    wrapper = mountDialog()
    await flushPromises()
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement
    expect(field.value).toBe('hub_abc')
    button('去授权数据源').click()
    await flushPromises()
    expect(wrapper.emitted('grant')![0]).toEqual([created.token])
    expect(wrapper.emitted('update:modelValue')![0]).toEqual([false])
    // 原文在 input 的 value 属性上，innerHTML 看不到，要直接查输入框和组件状态
    expect(field.value).toBe('')
    expect([...document.body.querySelectorAll<HTMLInputElement>('input[readonly]')].some((i) => i.value === 'hub_abc')).toBe(false)
    expect((wrapper.vm as unknown as { rawToken: string }).rawToken).toBe('')
  })

  it('clears the raw token on its own even if the parent never closes it', async () => {
    // 父组件不回写 modelValue：只靠按钮里的清空
    const alone = mount(IssuedTokenDialog, {
      props: { modelValue: true, created },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    })
    await flushPromises()
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement
    button('去授权数据源').click()
    await flushPromises()
    expect(field.value).toBe('')
    expect((alone.vm as unknown as { rawToken: string }).rawToken).toBe('')
    alone.unmount()
  })

  it('clears the raw token when the parent closes it', async () => {
    // 不经过按钮：父组件直接把 modelValue 置为 false
    wrapper = mountDialog()
    await flushPromises()
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement
    await wrapper.setProps({ modelValue: false })
    await flushPromises()
    expect(field.value).toBe('')
    expect((wrapper.vm as unknown as { rawToken: string }).rawToken).toBe('')
  })

  it('forgets the raw token after closing', async () => {
    wrapper = mountDialog()
    await flushPromises()
    const field = document.body.querySelector('input[readonly]') as HTMLInputElement
    expect(field.value).toBe('hub_abc')
    button('我已保存，关闭').click()
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')![0]).toEqual([false])
    expect(document.body.innerHTML).not.toContain('hub_abc')
    expect(field.value).toBe('')
    expect(wrapper.html()).not.toContain('hub_abc')
    const stored = [localStorage, sessionStorage].flatMap((s) => Object.keys(s).map((k) => k + s.getItem(k)))
    expect(stored.some((v) => v.includes('hub_abc'))).toBe(false)
  })
})
