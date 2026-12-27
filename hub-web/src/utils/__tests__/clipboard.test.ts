import { afterEach, describe, expect, it, vi } from 'vitest'
import { copyText } from '../clipboard'

function setClipboard(value: unknown) {
  Object.defineProperty(navigator, 'clipboard', { value, configurable: true })
}
function setSecure(value: boolean) {
  Object.defineProperty(window, 'isSecureContext', { value, configurable: true })
}
function setExec(fn: unknown) {
  Object.defineProperty(document, 'execCommand', { value: fn, configurable: true, writable: true })
}

afterEach(() => {
  setSecure(true)
  setClipboard(undefined)
  Reflect.deleteProperty(document, 'execCommand')
  document.body.innerHTML = ''
})

describe('copyText', () => {
  it('uses the async clipboard API in a secure context', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    setSecure(true)
    setClipboard({ writeText })
    expect(await copyText('abc')).toBe(true)
    expect(writeText).toHaveBeenCalledWith('abc')
  })

  it('falls back to execCommand when the clipboard API is missing', async () => {
    setSecure(false)
    setClipboard(undefined)
    let seen = ''
    let inDom = false
    setExec(vi.fn(() => {
      const area = document.body.querySelector('textarea') as HTMLTextAreaElement
      seen = area.value
      inDom = area.readOnly
      return true
    }))
    expect(await copyText('secret-1')).toBe(true)
    expect(seen).toBe('secret-1')
    expect(inDom).toBe(true)
    expect(document.body.querySelector('textarea')).toBeNull()
    expect(document.body.innerHTML).not.toContain('secret-1')
  })

  it('falls back when the clipboard API rejects', async () => {
    setSecure(true)
    setClipboard({ writeText: vi.fn().mockRejectedValue(new Error('denied')) })
    const exec = vi.fn(() => true)
    setExec(exec)
    expect(await copyText('abc')).toBe(true)
    expect(exec).toHaveBeenCalledWith('copy')
  })

  it('returns false and leaves no textarea when both paths fail', async () => {
    setSecure(false)
    setExec(vi.fn(() => {
      throw new Error('nope')
    }))
    expect(await copyText('abc')).toBe(false)
    expect(document.body.querySelector('textarea')).toBeNull()
    setExec(vi.fn(() => false))
    expect(await copyText('abc')).toBe(false)
    expect(document.body.querySelector('textarea')).toBeNull()
  })
})
