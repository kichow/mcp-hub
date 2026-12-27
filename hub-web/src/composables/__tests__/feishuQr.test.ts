import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FEISHU_QR_SDK, renderQr } from '../feishuQr'

function sdkScripts(): HTMLScriptElement[] {
  return [...document.querySelectorAll<HTMLScriptElement>(`script[src="${FEISHU_QR_SDK}"]`)]
}

// 模块里缓存了加载中的 Promise，每个用例都重新加载模块
async function freshLoader() {
  vi.resetModules()
  return (await import('../feishuQr')).loadQrSdk
}

describe('loadQrSdk', () => {
  afterEach(() => {
    document.head.innerHTML = ''
    vi.useRealTimers()
  })

  it('脚本 onerror 时 reject，并允许之后重试', async () => {
    const loadQrSdk = await freshLoader()
    const p = loadQrSdk()
    sdkScripts()[0].dispatchEvent(new Event('error'))
    await expect(p).rejects.toThrow()
    const retry = loadQrSdk()
    expect(sdkScripts()).toHaveLength(1)
    sdkScripts()[0].dispatchEvent(new Event('load'))
    await expect(retry).resolves.toBeUndefined()
  })

  it('同一页面只插入一次脚本', async () => {
    const loadQrSdk = await freshLoader()
    const a = loadQrSdk()
    const b = loadQrSdk()
    expect(sdkScripts()).toHaveLength(1)
    sdkScripts()[0].dispatchEvent(new Event('load'))
    await Promise.all([a, b])
    await loadQrSdk()
    expect(sdkScripts()).toHaveLength(1)
  })

  it('8 秒内没加载完则 reject', async () => {
    const loadQrSdk = await freshLoader()
    vi.useFakeTimers()
    const p = loadQrSdk()
    const assertion = expect(p).rejects.toThrow()
    await vi.advanceTimersByTimeAsync(8000)
    await assertion
  })
})

describe('renderQr', () => {
  const originalLocation = window.location
  let matchOrigin: ReturnType<typeof vi.fn>
  let matchData: ReturnType<typeof vi.fn>
  let qrLogin: ReturnType<typeof vi.fn>

  let stops: Array<() => void> = []
  const render = (id: string, goto: string) => {
    const stop = renderQr(id, goto)
    stops.push(stop)
    return stop
  }

  beforeEach(() => {
    matchOrigin = vi.fn().mockReturnValue(true)
    matchData = vi.fn().mockReturnValue(true)
    qrLogin = vi.fn().mockReturnValue({ matchOrigin, matchData })
    ;(window as unknown as { QRLogin: unknown }).QRLogin = qrLogin
    Object.defineProperty(window, 'location', { configurable: true, value: { href: 'http://localhost/admin/' } })
  })
  afterEach(() => {
    stops.forEach((s) => s())
    stops = []
    Object.defineProperty(window, 'location', { configurable: true, value: originalLocation })
    delete (window as unknown as { QRLogin?: unknown }).QRLogin
  })

  const post = (data: unknown) =>
    window.dispatchEvent(new MessageEvent('message', { data, origin: 'https://passport.feishu.cn' }))

  it('用 320×320 渲染，校验通过后带 tmp_code 整页跳转', () => {
    render('qr', 'https://accounts.feishu.cn/auth?a=1')
    expect(qrLogin).toHaveBeenCalledWith({ id: 'qr', goto: 'https://accounts.feishu.cn/auth?a=1', width: '320', height: '320' })
    post({ tmp_code: 'abc' })
    expect(matchOrigin).toHaveBeenCalledWith('https://passport.feishu.cn')
    expect(window.location.href).toBe('https://accounts.feishu.cn/auth?a=1&tmp_code=abc')
  })

  it('SDK 插入的 iframe 去掉边框', () => {
    const box = document.createElement('div')
    box.id = 'qr-frame'
    document.body.appendChild(box)
    qrLogin.mockImplementation(({ id }: { id: string }) => {
      const iframe = document.createElement('iframe')
      iframe.style.border = '1px solid red'
      document.getElementById(id)!.appendChild(iframe)
      return { matchOrigin, matchData }
    })
    try {
      render('qr-frame', 'https://x/auth?a=1')
      expect(box.querySelector('iframe')!.style.borderWidth).toMatch(/^0(px)?$/)
    } finally {
      box.remove()
    }
  })

  it('tmp_code 做 URL 编码后再拼接', () => {
    render('qr', 'https://accounts.feishu.cn/auth?a=1')
    post({ tmp_code: 'a&b=c' })
    expect(window.location.href).toBe('https://accounts.feishu.cn/auth?a=1&tmp_code=a%26b%3Dc')
  })

  it('matchOrigin 返回 false 时不跳转', () => {
    matchOrigin.mockReturnValue(false)
    render('qr', 'https://x/auth?a=1')
    post({ tmp_code: 'abc' })
    expect(window.location.href).toBe('http://localhost/admin/')
  })

  it('matchData 返回 false 时不跳转', () => {
    matchData.mockReturnValue(false)
    render('qr', 'https://x/auth?a=1')
    post({ tmp_code: 'abc' })
    expect(window.location.href).toBe('http://localhost/admin/')
  })

  it('返回的清理函数会移除监听', () => {
    const stop = render('qr', 'https://x/auth?a=1')
    stop()
    post({ tmp_code: 'abc' })
    expect(window.location.href).toBe('http://localhost/admin/')
  })
})
