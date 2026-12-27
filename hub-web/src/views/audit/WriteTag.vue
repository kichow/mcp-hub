<script setup lang="ts">
// 审计里写操作的标记，列表、行卡片、详情抽屉共用
</script>

<template>
  <span class="hub-write-tag">写</span>
</template>

<style scoped>
.hub-write-tag {
  display: inline-block;
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: 4px;
  font-size: 12px;
  line-height: 22px;
  font-weight: 500;
  white-space: nowrap;
  color: var(--hub-env-prod);
  background: color-mix(in srgb, var(--hub-env-prod) 8%, var(--hub-surface));
}
</style>
