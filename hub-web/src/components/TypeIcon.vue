<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ toolGroup: string }>()

// 按连接器的工具组选图标；没列出的工具组（以后新增的连接器）一律用通用图标，不必改这里
const kind = computed(() => {
  switch (props.toolGroup) {
    case 'sql':
      return 'database'
    case 'redis':
      return 'kv'
    case 'nacos':
      return 'config'
    case 'loki':
      return 'logs'
    case 'kafka':
    case 'rocketmq':
      return 'stream'
    case 'prometheus':
      return 'metrics'
    case 'trace':
      return 'trace'
    case 'xxljob':
      return 'schedule'
    default:
      return 'generic'
  }
})
</script>

<template>
  <svg class="hub-type-icon" :data-icon="kind" width="1em" height="1em" viewBox="0 0 24 24" fill="none"
    stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"
    focusable="false">
    <!-- 数据库：圆柱 -->
    <template v-if="kind === 'database'">
      <ellipse cx="12" cy="6" rx="7" ry="3" />
      <path d="M5 6v12c0 1.66 3.13 3 7 3s7-1.34 7-3V6" />
      <path d="M5 12c0 1.66 3.13 3 7 3s7-1.34 7-3" />
    </template>
    <!-- 键值：上下两格，左侧是键、右侧是值 -->
    <template v-else-if="kind === 'kv'">
      <rect x="3" y="4" width="18" height="6.5" rx="1.5" />
      <rect x="3" y="13.5" width="18" height="6.5" rx="1.5" />
      <path d="M9 4v6.5M9 13.5V20" />
    </template>
    <!-- 配置：三条滑杆 -->
    <template v-else-if="kind === 'config'">
      <path d="M4 6h9M17 6h3M4 12h3M11 12h9M4 18h11M19 18h1" />
      <circle cx="15" cy="6" r="2" />
      <circle cx="9" cy="12" r="2" />
      <circle cx="17" cy="18" r="2" />
    </template>
    <!-- 日志：按行排列的时间点和消息 -->
    <template v-else-if="kind === 'logs'">
      <rect x="3" y="3" width="18" height="18" rx="3" />
      <path d="M7 8h.1M7 12h.1M7 16h.1M11 8h6M11 12h6M11 16h4" />
    </template>
    <template v-else-if="kind === 'stream'">
      <circle cx="5" cy="12" r="2.5" />
      <circle cx="19" cy="6" r="2.5" />
      <circle cx="19" cy="18" r="2.5" />
      <path d="M7.5 12h2c4 0 3-6 7-6M9.5 12c4 0 3 6 7 6" />
    </template>
    <template v-else-if="kind === 'metrics'">
      <path d="M3 3v17h18M6 13h3l3-8 3 11 3-7h3" />
    </template>
    <template v-else-if="kind === 'trace'">
      <rect x="3" y="3" width="18" height="4" rx="1.5" />
      <rect x="8" y="10" width="10" height="4" rx="1.5" />
      <rect x="12" y="17" width="9" height="4" rx="1.5" />
      <path d="M4 10v2h1M8 17v2h1" />
    </template>
    <template v-else-if="kind === 'schedule'">
      <circle cx="12" cy="13.5" r="8.5" />
      <path d="M9.5 2h5M12 2v3M18 7.5l2-2M12 9v5l3 1.5" />
    </template>
    <!-- 通用：立方体 -->
    <template v-else>
      <path d="M12 3 20 7.5v9L12 21l-8-4.5v-9z" />
      <path d="M12 12 20 7.5M12 12v9M12 12 4 7.5" />
    </template>
  </svg>
</template>

<style scoped>
.hub-type-icon {
  flex-shrink: 0;
  color: var(--hub-muted);
  vertical-align: -0.125em;
}
</style>
