import { describe, expect, it } from 'vitest'
// 以文本方式读标签样式和主题令牌（Vite 的 ?raw），按 WCAG 公式算对比度
import sfc from '../OutcomeTag.vue?raw'
import css from '../../../styles/theme.css?raw'

const TONES = { ok: '--hub-ok', warn: '--hub-warn', denied: '--hub-denied', danger: '--hub-env-prod' } as const

// 取某个块（浅色 html:root 或深色 html:root.dark）里的十六进制令牌；同一选择器的块可能不止一个，逐个找，后面的覆盖前面的
function tokens(selector: RegExp): Record<string, string> {
  const out: Record<string, string> = {}
  for (const m of css.matchAll(new RegExp(selector.source + String.raw`\s*\{([^}]*)\}`, 'g'))) {
    for (const d of m[1].matchAll(/(--hub-[\w-]+):\s*(#[0-9A-Fa-f]{6})\s*;/g)) out[d[1]] = d[2]
  }
  return out
}

const rgb = (hex: string) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16))
const lin = (c: number) => (c / 255 <= 0.03928 ? c / 255 / 12.92 : ((c / 255 + 0.055) / 1.055) ** 2.4)
const lum = ([r, g, b]: number[]) => 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
const ratio = (a: number[], b: number[]) => {
  const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p)
  return (x + 0.05) / (y + 0.05)
}

describe('OutcomeTag contrast', () => {
  const m = /color-mix\(in srgb, var\(--hub-outcome-color\) (\d+)%, var\(--hub-surface\)\)/.exec(sfc)

  it('mixes the background from the tone and the surface at 8%', () => {
    expect(m).not.toBeNull()
    expect(Number(m![1])).toBe(8)
  })

  for (const [scheme, selector] of [['light', /html:root/], ['dark', /html:root\.dark/]] as const) {
    it(`keeps every tag at AA (>= 4.5) in ${scheme}`, () => {
      const t = tokens(selector)
      const p = Number(m![1]) / 100
      const surface = rgb(t['--hub-surface'])
      for (const [tone, name] of Object.entries(TONES)) {
        const fg = rgb(t[name])
        const bg = fg.map((v, i) => Math.round(v * p + surface[i] * (1 - p)))
        expect(ratio(fg, bg), `${scheme} ${tone}`).toBeGreaterThanOrEqual(4.5)
      }
    })
  }
})
