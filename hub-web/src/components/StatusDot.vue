<script setup lang="ts">
// 状态：彩色圆点加文字
defineProps<{ tone: 'ok' | 'off' | 'warn' | 'danger'; label: string }>()
</script>

<template>
  <span class="hub-status-dot" :class="`is-${tone}`">
    <i class="hub-status-dot__dot" aria-hidden="true" />{{ label }}
  </span>
</template>

<style scoped>
.hub-status-dot {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  white-space: nowrap;
  color: var(--hub-ink);
}
.hub-status-dot__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--hub-dot-color);
}
.is-ok { --hub-dot-color: var(--hub-ok); }
/* 停用的文字用次要色；所在行可用 --hub-row-muted 换成更深的颜色（如生产行淡红底上） */
.is-off { --hub-dot-color: var(--hub-off); color: var(--hub-row-muted, var(--hub-muted)); }
.is-warn { --hub-dot-color: var(--hub-warn); }
.is-danger { --hub-dot-color: var(--hub-danger); }
</style>
