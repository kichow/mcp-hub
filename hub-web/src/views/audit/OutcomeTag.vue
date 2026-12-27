<script setup lang="ts">
// 审计结果标签：文字和淡底都取结果色，列表、行卡片、详情抽屉共用
import type { AuditOutcome } from '../../api/types'
import { OUTCOME_LABELS, OUTCOME_TONES } from './query'

defineProps<{ outcome: AuditOutcome }>()
</script>

<template>
  <span class="hub-outcome-tag" :class="`is-${OUTCOME_TONES[outcome]}`">{{ OUTCOME_LABELS[outcome] ?? outcome }}</span>
</template>

<style scoped>
.hub-outcome-tag {
  display: inline-block;
  flex-shrink: 0;
  padding: 0 8px;
  border-radius: 4px;
  font-size: 12px;
  line-height: 22px;
  font-weight: 500;
  white-space: nowrap;
  color: var(--hub-outcome-color);
  /* 淡底按 8% 与 surface 混色：浅色下四种标签对比度都 ≥ 4.5；不透明，行悬停底色不影响对比度 */
  background: color-mix(in srgb, var(--hub-outcome-color) 8%, var(--hub-surface));
}
/* 成功绿、护栏拒绝琥珀、无权限紫、出错红 */
.hub-outcome-tag.is-ok {
  --hub-outcome-color: var(--hub-ok);
}
.hub-outcome-tag.is-warn {
  --hub-outcome-color: var(--hub-warn);
}
.hub-outcome-tag.is-denied {
  --hub-outcome-color: var(--hub-denied);
}
.hub-outcome-tag.is-danger {
  --hub-outcome-color: var(--hub-danger);
}
</style>
