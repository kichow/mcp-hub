import { afterEach, describe, expect, it, vi } from 'vitest'
import { initColorScheme } from '../theme/colorScheme'

// 模拟 matchMedia：记录监听函数，便于手动切换系统深浅色
function fakeWindow(dark: boolean) {
  const listeners = new Set<(e: { matches: boolean }) => void>()
  const mql = {
    matches: dark,
    addEventListener: vi.fn((_: string, fn: (e: { matches: boolean }) => void) => listeners.add(fn)),
    removeEventListener: vi.fn((_: string, fn: (e: { matches: boolean }) => void) => listeners.delete(fn)),
  }
  const win = { document, matchMedia: vi.fn(() => mql) } as unknown as Window
  const change = (matches: boolean) => {
    mql.matches = matches
    listeners.forEach((fn) => fn({ matches }))
  }
  return { win, mql, listeners, change }
}

afterEach(() => document.documentElement.classList.remove('dark'))

describe('initColorScheme', () => {
  it('follows prefers-color-scheme and stops after dispose', () => {
    const { win, listeners, change } = fakeWindow(true)
    const dispose = initColorScheme(win)
    expect((win.matchMedia as unknown as ReturnType<typeof vi.fn>)).toHaveBeenCalledWith('(prefers-color-scheme: dark)')
    expect(document.documentElement.classList.contains('dark')).toBe(true)

    change(false)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
    change(true)
    expect(document.documentElement.classList.contains('dark')).toBe(true)

    dispose()
    expect(listeners.size).toBe(0)
    change(false)
    expect(document.documentElement.classList.contains('dark')).toBe(true)
  })

  it('starts light when the system is light', () => {
    const { win } = fakeWindow(false)
    document.documentElement.classList.add('dark')
    initColorScheme(win)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
  })

  it('does nothing when matchMedia is unavailable', () => {
    const dispose = initColorScheme({ document } as unknown as Window)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
    expect(() => dispose()).not.toThrow()
  })
})
