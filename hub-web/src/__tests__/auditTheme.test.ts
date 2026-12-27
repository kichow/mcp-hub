import { describe, expect, it } from 'vitest'
// 以文本方式读主题样式（Vite 的 ?raw），检查审计页用到的「无权限」令牌和深色日期选择器修正
import css from '../styles/theme.css?raw'

// 去掉注释，避免注释里的文字干扰匹配
const text = css.replace(/\/\*[\s\S]*?\*\//g, '')

describe('theme.css additions for the audit page', () => {
  it('defines --hub-denied for light and dark', () => {
    expect(text).toMatch(/html:root\s*\{[^}]*--hub-denied:\s*#[0-9A-Fa-f]{6}\s*;/)
    expect(text).toMatch(/html:root\.dark\s*\{[^}]*--hub-denied:\s*#[0-9A-Fa-f]{6}\s*;/)
  })

  it('gives selected dates in the dark date picker a dark text color', () => {
    const rule = /html\.dark[^{]*\.el-date-table[^{]*td\.current[^{]*\{([^}]*)\}/.exec(text)
    expect(rule).not.toBeNull()
    expect(rule![1]).toMatch(/color:\s*var\(--hub-canvas\)/)
    // 范围选择的起止日期同样处理
    expect(text).toMatch(/html\.dark[^{]*td\.start-date[^{]*\{[^}]*color:\s*var\(--hub-canvas\)/)
    expect(text).toMatch(/html\.dark[^{]*td\.end-date[^{]*\{[^}]*color:\s*var\(--hub-canvas\)/)
  })
})
