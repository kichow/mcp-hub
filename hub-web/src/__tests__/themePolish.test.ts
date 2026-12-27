import { describe, expect, it } from 'vitest'
// 以文本方式读主题样式和列表页源码，检查输入控件字体、深色模式下浅色主色上的文字色、行操作与表头的公共样式
import css from '../styles/theme.css?raw'
import datasourceList from '../views/datasource/DatasourceListView.vue?raw'
import tokenList from '../views/token/TokenListView.vue?raw'

const text = css.replace(/\/\*[\s\S]*?\*\//g, '')

// 取出某个块里声明的十六进制颜色
function token(block: RegExp, name: string): string {
  const body = block.exec(text)![1]
  return new RegExp(`--${name}:\\s*(#[0-9A-Fa-f]{6})`).exec(body)![1]
}

// WCAG 2 相对亮度与对比度
function luminance(hex: string): number {
  const [r, g, b] = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
    .map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}
function contrast(a: string, b: string): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (hi + 0.05) / (lo + 0.05)
}

// 找到选择器里同时含有给定片段的规则，返回声明体
function ruleBody(...parts: string[]): string | null {
  for (const m of text.matchAll(/([^{}]+)\{([^}]*)\}/g)) {
    const sel = m[1]
    if (parts.every((p) => sel.includes(p))) return m[2]
  }
  return null
}

describe('form controls use the theme font', () => {
  it('native inputs, textareas, selects and buttons inherit the font instead of the UA default', () => {
    const body = ruleBody('input', 'textarea', 'select', 'button')
    expect(body).not.toBeNull()
    expect(body!).toMatch(/font-family:\s*inherit/)
  })
})

describe('dark mode: dark text on the light accent', () => {
  const dark = /html:root\.dark\s*\{([^}]*)\}/
  const accent = token(dark, 'hub-accent')
  const canvas = token(dark, 'hub-canvas')

  it('white on the dark accent fails AA, the dark canvas color passes', () => {
    expect(contrast('#FFFFFF', accent)).toBeLessThan(4.5)
    expect(contrast(canvas, accent)).toBeGreaterThanOrEqual(4.5)
  })

  it('el-radio-button checked text', () => {
    expect(ruleBody('html.dark', '.el-radio-button')).toMatch(/--el-radio-button-checked-text-color:\s*var\(--hub-canvas\)/)
  })

  it('el-tag dark effect text', () => {
    expect(ruleBody('html.dark', '.el-tag--dark')).toMatch(/--el-tag-text-color:\s*var\(--hub-canvas\)/)
  })

  it('el-checkbox checked icon and checkbox-button text', () => {
    const body = ruleBody('html.dark', '.el-checkbox')
    expect(body).toMatch(/--el-checkbox-checked-icon-color:\s*var\(--hub-canvas\)/)
    expect(body).toMatch(/--el-checkbox-button-checked-text-color:\s*var\(--hub-canvas\)/)
  })

  it('el-switch checked knob and inline text', () => {
    expect(ruleBody('html.dark', '.el-switch.is-checked', '.el-switch__action')).toMatch(/background-color:\s*var\(--hub-canvas\)/)
    expect(ruleBody('html.dark', '.el-switch.is-checked', '.el-switch__inner-wrapper')).toMatch(/color:\s*var\(--hub-canvas\)/)
  })

  it('el-pagination current page with background', () => {
    expect(ruleBody('html.dark', '.el-pagination.is-background', 'li.is-active')).toMatch(/color:\s*var\(--hub-canvas\)/)
  })
})

// 选择器与给定文字完全一致的规则（逗号分隔的选择器列表里有一项相同即可），返回声明体
function exactRule(selector: string): string | null {
  for (const m of text.matchAll(/([^{}]+)\{([^}]*)\}/g)) {
    if (m[1].split(',').some((s) => s.trim() === selector)) return m[2]
  }
  return null
}

describe('row actions share one set of styles', () => {
  it('theme.css defines the row action container with the two row colors', () => {
    const body = exactRule('.row-actions')
    expect(body).not.toBeNull()
    expect(body!).toMatch(/--row-accent:\s*var\(--hub-accent\)/)
    expect(body!).toMatch(/--row-muted:\s*var\(--hub-muted\)/)
  })

  it('row buttons are 13 px, use the row accent and show a 2 px outline on keyboard focus', () => {
    const body = exactRule('.row-btn')
    expect(body).not.toBeNull()
    expect(body!).toMatch(/font-size:\s*13px/)
    expect(body!).toMatch(/color:\s*var\(--row-accent\)/)
    expect(exactRule('.row-btn:focus-visible')).toMatch(/outline:\s*2px solid var\(--hub-accent\)/)
    expect(exactRule('.row-btn.is-more')).toMatch(/color:\s*var\(--row-muted\)/)
  })

  it('the danger item in the ··· menu has one shared class', () => {
    expect(exactRule('.el-dropdown-menu__item.hub-menu-danger')).toMatch(/color:\s*var\(--hub-danger\)/)
  })

  it('the list pages no longer carry their own copies', () => {
    for (const [name, src] of [['datasource', datasourceList], ['token', tokenList]]) {
      // 页面里只允许针对自身的覆盖（如生产行换色），不能再有以 .row-btn / .row-actions 开头的基础规则
      expect(src, name).not.toMatch(/^\.row-btn[^{]*\{/m)
      expect(src, name).not.toMatch(/^\.row-actions\s*\{/m)
      // 危险项样式也在 theme.css，页面不再需要非 scoped 的样式块
      expect(src, name).not.toMatch(/<style>/)
    }
  })
})

describe('table headers', () => {
  it('every table header uses weight 500, set once in theme.css', () => {
    expect(exactRule('html .el-table thead th')).toMatch(/font-weight:\s*500/)
    expect(datasourceList).not.toMatch(/thead th/)
  })
})
