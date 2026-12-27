import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DynamicField from '../DynamicField.vue'
import type { FieldSpec } from '../../../api/types'

function field(over: Partial<FieldSpec>): FieldSpec {
  return { key: 'x', label: '字段', type: 'STRING', required: false, secret: false, defaultValue: null, options: null, hint: null, endpoint: false, exposed: false, ...over }
}

function hintOf(f: FieldSpec): string {
  const wrapper = mount(DynamicField, {
    props: { field: f, required: false, secretKept: false, modelValue: '' },
    global: { plugins: [ElementPlus] },
  })
  return wrapper.find('.hint').exists() ? wrapper.find('.hint').text() : ''
}

describe('DynamicField hints', () => {
  it('does not repeat the list hint when the backend already says comma-separated', () => {
    expect(hintOf(field({ type: 'LIST', hint: '逗号分隔，留空不限制' }))).toBe('逗号分隔，留空不限制')
  })

  it('adds the list hint when the backend hint does not mention it', () => {
    expect(hintOf(field({ type: 'LIST', hint: '留空不限制' }))).toBe('多个值用英文逗号分隔；留空不限制')
    expect(hintOf(field({ type: 'LIST' }))).toBe('多个值用英文逗号分隔')
  })

  it('shows the connector hint as is, whatever the field key', () => {
    expect(hintOf(field({ key: 'username', hint: '某账号提示' }))).toBe('某账号提示')
    expect(hintOf(field({ key: 'x', hint: '某提示' }))).toBe('某提示')
  })

  it('adds no read-only text to a username field without a hint', () => {
    expect(hintOf(field({ key: 'username' }))).toBe('')
  })
})
