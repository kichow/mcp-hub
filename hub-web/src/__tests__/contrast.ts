// 测试用的颜色工具：从 theme.css 文本里取令牌，按 WCAG 2 公式算对比度
import css from '../styles/theme.css?raw'

// 去掉注释，避免注释里的文字干扰匹配
export const themeText = css.replace(/\/\*[\s\S]*?\*\//g, '')

export type Rgb = number[]

// 某个块（浅色 html:root 或深色 html:root.dark）里声明的全部 --hub-* 令牌，原样保留取值文本；同名的后面覆盖前面
export function tokens(scheme: 'light' | 'dark'): Record<string, string> {
  const selector = scheme === 'light' ? String.raw`html:root\s*\{` : String.raw`html:root\.dark\s*\{`
  const out: Record<string, string> = {}
  for (const m of themeText.matchAll(new RegExp(selector + '([^}]*)\\}', 'g'))) {
    for (const d of m[1].matchAll(/(--hub-[\w-]+):\s*([^;]+);/g)) out[d[1]] = d[2].trim()
  }
  return out
}

export const rgb = (hex: string): Rgb => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16))

// 两个不透明颜色在 sRGB 里按比例混合，p 是第一个颜色的占比（与 CSS color-mix(in srgb, a p, b) 相同）
export const mix = (a: Rgb, b: Rgb, p: number): Rgb => a.map((v, i) => v * p + b[i] * (1 - p))

// 深色下的令牌没写的沿用浅色块（如 --hub-danger: var(--hub-env-prod) 只写在浅色块里）
function lookup(name: string, scheme: 'light' | 'dark'): string {
  const own = tokens(scheme)[name]
  if (own !== undefined) return own
  const fallback = tokens('light')[name]
  if (fallback === undefined) throw new Error(`theme.css 里没有 ${name}`)
  return fallback
}

// 把令牌解析成颜色：支持十六进制、var(--x) 和 color-mix(in srgb, var(--a) N%, var(--b))
export function color(name: string, scheme: 'light' | 'dark'): Rgb {
  const value = lookup(name, scheme)
  if (/^#[0-9A-Fa-f]{6}$/.test(value)) return rgb(value)
  const ref = /^var\((--[\w-]+)\)$/.exec(value)
  if (ref) return color(ref[1], scheme)
  const m = /^color-mix\(in srgb, var\((--[\w-]+)\) (\d+)%, var\((--[\w-]+)\)\)$/.exec(value)
  if (m) return mix(color(m[1], scheme), color(m[3], scheme), Number(m[2]) / 100)
  throw new Error(`无法解析 ${name}: ${value}`)
}

const lin = (c: number) => (c / 255 <= 0.03928 ? c / 255 / 12.92 : ((c / 255 + 0.055) / 1.055) ** 2.4)
const lum = ([r, g, b]: Rgb) => 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)

export function ratio(a: Rgb, b: Rgb): number {
  const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p)
  return (x + 0.05) / (y + 0.05)
}
