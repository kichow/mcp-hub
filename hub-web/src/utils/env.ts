import type { EnvCode } from '../api/types'

export const ENV_OPTIONS: { value: EnvCode; label: string }[] = [
  { value: 'dev', label: '开发' },
  { value: 'test', label: '测试' },
  { value: 'pre', label: '预发' },
  { value: 'prod', label: '生产' },
]

export function envLabel(code: string): string {
  return ENV_OPTIONS.find((o) => o.value === code)?.label ?? code
}

// 环境的固定排列顺序：筛选项、图例都按这个顺序
export const ENV_ORDER: EnvCode[] = ['dev', 'test', 'pre', 'prod']

// 环境色对应的主题变量，深浅色由 theme.css 切换
export function envColorVar(env: EnvCode): string {
  return `var(--hub-env-${env})`
}

// 环境标签文字色对应的主题变量：在环境色基础上调过对比度，只用于文字
export function envTextVar(env: EnvCode): string {
  return `var(--hub-env-${env}-text)`
}
