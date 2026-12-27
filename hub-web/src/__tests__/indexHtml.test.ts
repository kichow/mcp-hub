import { afterEach, describe, expect, it } from 'vitest'
import { DARK_QUERY } from '../theme/colorScheme'
// 以文本方式读入口页面（Vite 的 ?raw），不依赖 Node 类型
import html from '../../index.html?raw'

// 首屏深色要在任何样式和入口模块之前生效
const head = html.slice(html.indexOf('<head>'), html.indexOf('</head>'))
const inline = /<script>([\s\S]*?)<\/script>/.exec(head)

function runWith(dark: boolean | 'none') {
  const win = {
    document,
    matchMedia: dark === 'none' ? undefined : (q: string) => ({ matches: q === DARK_QUERY && dark }),
  }
  new Function('window', 'document', inline![1])(win, document)
}

afterEach(() => document.documentElement.classList.remove('dark'))

describe('index.html first paint', () => {
  it('declares color-scheme before anything else is loaded', () => {
    expect(head).toContain('<meta name="color-scheme" content="light dark" />')
  })

  it('has a synchronous inline script in head, before the entry module', () => {
    expect(inline).not.toBeNull()
    const entry = html.indexOf('<script type="module"')
    expect(html.indexOf(inline![0])).toBeLessThan(entry === -1 ? Infinity : entry)
  })

  it('uses the same media query as initColorScheme', () => {
    expect(inline![1]).toContain(DARK_QUERY)
  })

  it('adds html.dark when the system is dark, leaves it off when light or unsupported', () => {
    runWith(true)
    expect(document.documentElement.classList.contains('dark')).toBe(true)
    document.documentElement.classList.remove('dark')
    runWith(false)
    expect(document.documentElement.classList.contains('dark')).toBe(false)
    expect(() => runWith('none')).not.toThrow()
    expect(document.documentElement.classList.contains('dark')).toBe(false)
  })
})
