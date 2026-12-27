import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import EnvBadge from '../components/EnvBadge.vue'
import StatusDot from '../components/StatusDot.vue'
import TypeIcon from '../components/TypeIcon.vue'
import { ENV_ORDER, envColorVar, envTextVar } from '../utils/env'
import { useViewport } from '../composables/useViewport'
import { defineComponent, h } from 'vue'

describe('env helpers', () => {
  it('orders environments and maps them to theme variables', () => {
    expect(ENV_ORDER).toEqual(['dev', 'test', 'pre', 'prod'])
    expect(envColorVar('prod')).toBe('var(--hub-env-prod)')
    expect(envColorVar('dev')).toBe('var(--hub-env-dev)')
    // 标签文字另用加深过的颜色，色条和图例仍用环境色
    expect(envTextVar('pre')).toBe('var(--hub-env-pre-text)')
  })
})

describe('EnvBadge', () => {
  it('shows the label in the env colour; prod is emphasised', () => {
    const prod = mount(EnvBadge, { props: { env: 'prod' } })
    expect(prod.text()).toBe('生产')
    expect(prod.classes()).toContain('hub-env-badge')
    expect(prod.classes()).toContain('is-prod')
    expect(prod.attributes('style')).toContain('var(--hub-env-prod)')
    expect(prod.attributes('style')).toContain('--hub-env-text: var(--hub-env-prod-text)')
    const pre = mount(EnvBadge, { props: { env: 'pre' } })
    expect(pre.text()).toBe('预发')
    expect(pre.classes()).not.toContain('is-prod')
  })
})

describe('StatusDot', () => {
  it('renders a coloured dot and the label', () => {
    const w = mount(StatusDot, { props: { tone: 'warn', label: '需重填密码' } })
    expect(w.classes()).toContain('hub-status-dot')
    expect(w.classes()).toContain('is-warn')
    expect(w.find('.hub-status-dot__dot').exists()).toBe(true)
    expect(w.text()).toBe('需重填密码')
  })
})

describe('TypeIcon', () => {
  it('picks the icon by tool group, unknown groups get the generic icon', () => {
    const icon = (toolGroup: string) => mount(TypeIcon, { props: { toolGroup } }).attributes('data-icon')
    expect(icon('sql')).toBe('database')
    expect(icon('redis')).toBe('kv')
    expect(icon('nacos')).toBe('config')
    expect(icon('loki')).toBe('logs')
    expect(icon('kafka')).toBe('stream')
    expect(icon('rocketmq')).toBe('stream')
    expect(icon('prometheus')).toBe('metrics')
    expect(icon('trace')).toBe('trace')
    expect(icon('xxljob')).toBe('schedule')
    expect(icon('elasticsearch')).toBe('generic')
    expect(mount(TypeIcon, { props: { toolGroup: 'sql' } }).find('svg').exists()).toBe(true)
  })
})

describe('useViewport', () => {
  afterEach(() => {
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 1024 })
    window.dispatchEvent(new Event('resize'))
  })

  it('narrow below 960, compact below 640, follows resize', async () => {
    let vp!: ReturnType<typeof useViewport>
    const w = mount(defineComponent({ setup() { vp = useViewport(); return () => h('div') } }))
    const set = (w: number) => {
      Object.defineProperty(window, 'innerWidth', { configurable: true, value: w })
      window.dispatchEvent(new Event('resize'))
    }
    set(1280)
    expect([vp.narrow.value, vp.compact.value]).toEqual([false, false])
    set(959)
    expect([vp.narrow.value, vp.compact.value]).toEqual([true, false])
    set(960)
    expect(vp.narrow.value).toBe(false)
    set(639)
    expect([vp.narrow.value, vp.compact.value]).toEqual([true, true])
    set(640)
    expect(vp.compact.value).toBe(false)
    w.unmount()
  })

  it('removes the resize listener when the last user is gone, and adds it again later', () => {
    const add = vi.spyOn(window, 'addEventListener')
    const remove = vi.spyOn(window, 'removeEventListener')
    const user = defineComponent({ setup() { useViewport(); return () => h('div') } })
    const a = mount(user)
    const b = mount(user)
    expect(add.mock.calls.filter(([t]) => t === 'resize')).toHaveLength(1)
    a.unmount()
    expect(remove.mock.calls.filter(([t]) => t === 'resize')).toHaveLength(0)
    b.unmount()
    expect(remove.mock.calls.filter(([t]) => t === 'resize')).toHaveLength(1)
    const c = mount(user)
    expect(add.mock.calls.filter(([t]) => t === 'resize')).toHaveLength(2)
    c.unmount()
    add.mockRestore()
    remove.mockRestore()
  })
})
