import { describe, expect, it } from 'vitest'
// 环境标签的文字色：浅色下用环境色与 ink 混深，深色下够用就直接用环境色；四种标签深浅色下都达到 AA。
// 环境色本身（行左侧色条、图例、对话框里的环境选项）不变
import sfc from '../components/EnvBadge.vue?raw'
import { color, mix, ratio, tokens, type Rgb } from './contrast'

const ENVS = ['dev', 'test', 'pre', 'prod'] as const

// 标签淡底：环境色按百分比叠在下面的底色上（color-mix 与 transparent 混合即带透明度）
function alpha(selector: string): number {
  const body = new RegExp(selector.replace(/\./g, '\\.') + String.raw`\s*\{([^}]*)\}`).exec(sfc)![1]
  return Number(/background:\s*color-mix\(in srgb, var\(--hub-env-color\) (\d+)%, transparent\)/.exec(body)![1]) / 100
}

describe('EnvBadge text contrast', () => {
  it('the badge text uses its own variable, the tint still comes from the env color', () => {
    expect(sfc).toMatch(/color:\s*var\(--hub-env-text\)/)
    expect(alpha('.hub-env-badge')).toBe(0.12)
    expect(alpha('.hub-env-badge.is-prod')).toBe(0.16)
  })

  it('keeps the env colors themselves unchanged', () => {
    const light = tokens('light')
    expect([light['--hub-env-dev'], light['--hub-env-test'], light['--hub-env-pre'], light['--hub-env-prod']])
      .toEqual(['#0E7C66', '#2F6FE4', '#B7791F', '#C2352B'])
  })

  it('in dark mode dev, test and pre keep the env color as text', () => {
    for (const env of ['dev', 'test', 'pre']) {
      expect(color(`--hub-env-${env}-text`, 'dark'), env).toEqual(color(`--hub-env-${env}`, 'dark'))
    }
  })

  for (const scheme of ['light', 'dark'] as const) {
    it(`every badge reaches AA (>= 4.5) in ${scheme} on every background it sits on`, () => {
      const surface = color('--hub-surface', scheme)
      const prodRow = color('--hub-prod-row', scheme)
      // 普通行：表格白底、悬停底色；生产行：淡红底和它的悬停底色，审计抽屉里是 surface
      const backdrops: Record<string, Rgb> = { surface, hover: color('--hub-hover', scheme) }
      const prodBackdrops: Record<string, Rgb> = {
        surface, prodRow, prodHover: mix(color('--hub-env-prod', scheme), prodRow, 0.08),
      }
      for (const env of ENVS) {
        const tint = color(`--hub-env-${env}`, scheme)
        const fg = color(`--hub-env-${env}-text`, scheme)
        const a = env === 'prod' ? alpha('.hub-env-badge.is-prod') : alpha('.hub-env-badge')
        for (const [name, back] of Object.entries(env === 'prod' ? prodBackdrops : backdrops)) {
          expect(ratio(fg, mix(tint, back, a)), `${scheme} ${env} on ${name}`).toBeGreaterThanOrEqual(4.5)
        }
      }
    })
  }
})
