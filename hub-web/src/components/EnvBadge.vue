<script setup lang="ts">
// 环境标签：淡底取环境色，文字用对比度达标的环境文字色，生产加粗
import type { EnvCode } from '../api/types'
import { envColorVar, envLabel, envTextVar } from '../utils/env'

defineProps<{ env: EnvCode }>()
</script>

<template>
  <span class="hub-env-badge" :class="{ 'is-prod': env === 'prod' }" :style="{ '--hub-env-color': envColorVar(env), '--hub-env-text': envTextVar(env) }">
    {{ envLabel(env) }}
  </span>
</template>

<style scoped>
.hub-env-badge {
  display: inline-block;
  padding: 0 6px;
  border-radius: 4px;
  font-size: 12px;
  line-height: 20px;
  font-weight: 400;
  white-space: nowrap;
  color: var(--hub-env-text);
  background: color-mix(in srgb, var(--hub-env-color) 12%, transparent);
}
.hub-env-badge.is-prod {
  font-weight: 500;
  background: color-mix(in srgb, var(--hub-env-color) 16%, transparent);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--hub-env-color) 40%, transparent);
}
</style>
