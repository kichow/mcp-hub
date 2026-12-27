import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { reactive } from 'vue'
import ElementPlus from 'element-plus'
import GuardOverridesForm from '../GuardOverridesForm.vue'
import { buildRequest, emptyForm, formFromView } from '../form'
import { loki, mysql, nacos, view } from './fixtures'
import type { GuardDefaults } from '../../../api/types'

const DEFAULTS: GuardDefaults = {
  defaultRows: 200, maxRows: 1000, sqlTimeoutSeconds: 10, redisTimeoutSeconds: 5, fullScanThreshold: 100000,
  maxElements: 1000, maxValueChars: 2000, maxResultBytes: 262144, maxAffectedRows: 1000,
}

function mountForm(keys: string[], defaults: GuardDefaults | null = DEFAULTS, toolGroup = 'sql', guard = emptyForm(mysql).guard) {
  return mount(GuardOverridesForm, {
    props: { guard, keys, defaults, toolGroup },
    global: { plugins: [ElementPlus] },
  })
}

function labels(keys: string[]) {
  return mountForm(keys).findAll('.el-form-item__label').map((l) => l.text())
}

// 按标签找到卡片
function card(wrapper: ReturnType<typeof mountForm>, label: string) {
  const found = wrapper.findAll('.guard-card').find((c) => c.find('.el-form-item__label').text() === label)
  if (!found) throw new Error('找不到卡片 ' + label)
  return found
}

describe('GuardOverridesForm', () => {
  it('shows every guard item for MySQL', () => {
    expect(labels(mysql.guardOverrideKeys)).toEqual(
      ['默认返回行数', '最大返回行数', '超时（秒）', '全表扫描阈值', '最大影响行数', '执行前检查', '结果脱敏', '追加脱敏规则'])
  })

  it('shows monitoring rules without adding a switch, and flags existing disabled masking', () => {
    expect(labels(loki.guardOverrideKeys)).toEqual(['默认返回行数', '最大返回行数', '超时（秒）', '追加脱敏规则'])
    const edit = formFromView(view({ type: 'loki', guard: { defaultRows: null, maxRows: null, timeoutSeconds: null,
      precheck: null, fullScanThreshold: null, maxAffectedRows: null, masking: false,
      extraMaskRules: [{ columnPattern: '^businessRef$', strategy: 'FULL' }] } }), loki)
    const w = mountForm(loki.guardOverrideKeys, DEFAULTS, 'loki', edit.guard)
    const rules = card(w, '追加脱敏规则')
    expect(rules.find('input').element.value).toBe('^businessRef$')
    expect(rules.text()).toContain('脱敏已关闭')
  })

  it('shows only the timeout for Nacos', () => {
    expect(labels(nacos.guardOverrideKeys)).toEqual(['超时（秒）'])
  })

  it('ignores a blank draft, sends the exact regex and only removes the selected rule', async () => {
    const form = reactive(emptyForm(loki))
    const w = mountForm(loki.guardOverrideKeys, DEFAULTS, 'loki', form.guard)
    const rules = card(w, '追加脱敏规则')
    await rules.find('button').trigger('click')
    expect(buildRequest(form, loki).guard).toBeNull()
    await rules.find('input').setValue(' businessRef ')
    expect(buildRequest(form, loki).guard).toEqual({
      extraMaskRules: [{ columnPattern: ' businessRef ', strategy: 'PHONE' }],
    })
    await rules.find('.rule button').trigger('click')
    expect(buildRequest(form, loki).guard).toBeNull()
  })

  it('renders one card per declared item', () => {
    expect(mountForm(mysql.guardOverrideKeys).findAll('.guard-card')).toHaveLength(8)
    expect(mountForm(nacos.guardOverrideKeys, DEFAULTS, 'nacos').findAll('.guard-card')).toHaveLength(1)
  })

  it('shows the platform default of each empty number item, mapping the timeout by tool group', () => {
    const w = mountForm(mysql.guardOverrideKeys)
    const placeholder = (label: string) => card(w, label).find('input').attributes('placeholder')
    expect(placeholder('默认返回行数')).toBe('默认 200')
    expect(placeholder('最大返回行数')).toBe('默认 1000')
    expect(placeholder('超时（秒）')).toBe('默认 10')
    expect(placeholder('全表扫描阈值')).toBe('默认 100000')
    expect(placeholder('最大影响行数')).toBe('默认 1000')
    expect(card(mountForm(['timeoutSeconds'], DEFAULTS, 'redis'), '超时（秒）').find('input').attributes('placeholder')).toBe('默认 5')
    expect(card(mountForm(['timeoutSeconds'], DEFAULTS, 'nacos'), '超时（秒）').find('input').attributes('placeholder')).toBe('默认 5')
  })

  it('describes the defaults that the endpoint does not return', () => {
    const w = mountForm(mysql.guardOverrideKeys)
    expect(card(w, '执行前检查').text()).toContain('默认（按环境）')
    expect(card(w, '结果脱敏').text()).toContain('默认开启')
  })

  it('restores inherited settings without invalid option values and preserves explicit false', async () => {
    const warn = vi.spyOn(console, 'warn')
    const form = reactive(emptyForm(mysql))
    const w = mountForm(['precheck', 'masking'], DEFAULTS, 'sql', form.guard)
    try {
      const [precheck, masking] = w.findAllComponents({ name: 'ElSelect' })
      precheck.vm.$emit('update:modelValue', 'WARN')
      masking.vm.$emit('update:modelValue', false)
      await flushPromises()
      expect(buildRequest(form, mysql).guard).toEqual({ precheck: 'WARN', masking: false })
      for (const select of [precheck, masking]) {
        const inherited = select.findAllComponents({ name: 'ElOption' }).find((o) => String(o.props('label')).startsWith('默认'))!
        select.vm.$emit('update:modelValue', inherited.props('value'))
      }
      await flushPromises()
      expect(buildRequest(form, mysql).guard).toBeNull()
      expect(warn.mock.calls.some(([message]) => String(message).includes('type check failed for prop "value"'))).toBe(false)
    } finally {
      w.unmount()
      warn.mockRestore()
    }
  })

  it('the precheck default is reject in production and off elsewhere, as GuardPolicy resolves it', () => {
    const withEnv = (env: string) => mount(GuardOverridesForm, {
      props: { guard: emptyForm(mysql).guard, keys: mysql.guardOverrideKeys, defaults: DEFAULTS, toolGroup: 'sql', env },
      global: { plugins: [ElementPlus] },
    })
    expect(card(withEnv('prod'), '执行前检查').text()).toContain('默认 拒绝')
    for (const env of ['dev', 'test', 'pre']) expect(card(withEnv(env), '执行前检查').text()).toContain('默认 关闭')
    expect(card(withEnv(''), '执行前检查').text()).toContain('默认（按环境）')
  })

  it('edits the max affected rows override', async () => {
    const guard = emptyForm(mysql).guard
    const w = mountForm(mysql.guardOverrideKeys, DEFAULTS, 'sql', guard)
    const input = card(w, '最大影响行数').find('input')
    await input.setValue('50')
    await input.trigger('blur')
    expect(guard.maxAffectedRows).toBe(50)
  })

  it('falls back to a plain 默认 before the defaults are loaded', () => {
    const w = mountForm(mysql.guardOverrideKeys, null)
    expect(card(w, '默认返回行数').find('input').attributes('placeholder')).toBe('默认')
    expect(card(w, '超时（秒）').find('input').attributes('placeholder')).toBe('默认')
  })
})
