import { describe, expect, it } from 'vitest'
// 提示条（el-alert 浅色效果）的全局样式：四种类型共用一套写法，正文用 ink，深浅色下对比度都达到 AA
import datasourceDialog from '../views/datasource/DatasourceDialog.vue?raw'
import { color, mix, ratio, themeText } from './contrast'

// 选择器列表里有一项与给定文字完全一致的全部规则，声明体拼在一起返回；没有时返回 null
function rule(selector: string): string | null {
  const bodies = [...themeText.matchAll(/([^{}]+)\{([^}]*)\}/g)]
    .filter((m) => m[1].split(',').some((s) => s.trim() === selector))
    .map((m) => m[2])
  return bodies.length ? bodies.join('\n') : null
}

// 每种提示条的主色令牌
const TYPES = { success: '--hub-ok', warning: '--hub-warn', error: '--hub-danger', info: '--hub-muted' } as const

describe('alert banners share one global style', () => {
  it('maps each alert type to its status token', () => {
    for (const [type, token] of Object.entries(TYPES)) {
      expect(rule(`html .el-alert--${type}.is-light`), type).toMatch(new RegExp(`--banner-color:\\s*var\\(${token}\\)`))
    }
  })

  it('draws the banner from the type color and keeps the text in ink', () => {
    const body = rule('html .el-alert.is-light')
    expect(body).not.toBeNull()
    expect(body!).toMatch(/border-left:\s*3px solid var\(--banner-color\)/)
    expect(body!).toMatch(/background:\s*color-mix\(in srgb, var\(--banner-color\) 10%, var\(--hub-surface\)\)/)
    expect(body!).toMatch(/color:\s*var\(--hub-ink\)/)
    expect(rule('html .el-alert.is-light .el-alert__title')).toMatch(/color:\s*var\(--hub-ink\)/)
    expect(rule('html .el-alert.is-light .el-alert__description')).toMatch(/color:\s*var\(--hub-ink\)/)
  })

  for (const scheme of ['light', 'dark'] as const) {
    it(`keeps banner text at AA (>= 4.5) in ${scheme}`, () => {
      const ink = color('--hub-ink', scheme)
      const surface = color('--hub-surface', scheme)
      for (const [type, token] of Object.entries(TYPES)) {
        const bg = mix(color(token, scheme), surface, 0.1)
        expect(ratio(ink, bg), `${scheme} ${type}`).toBeGreaterThanOrEqual(4.5)
      }
    })
  }

  it('the datasource dialog keeps only its layout and no longer defines banner colors', () => {
    expect(datasourceDialog).not.toMatch(/--banner-color/)
  })
})
