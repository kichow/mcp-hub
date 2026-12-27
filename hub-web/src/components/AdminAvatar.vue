<script setup lang="ts">
import { computed, ref, watch } from 'vue'

const props = defineProps<{ name: string; src: string | null }>()

// 头像地址加载失败（过期、被拦截）后改显示首字
const broken = ref(false)
watch(() => props.src, () => (broken.value = false))

// 按字符取首字，避免把汉字或表情拆成半个
const initial = computed(() => (Array.from(props.name.trim())[0] ?? '?').toUpperCase())
</script>

<template>
  <span class="admin-avatar" aria-hidden="true">
    <!-- 飞书头像是外站地址，不带 Referer，避免被防盗链拦截也不泄露本站地址 -->
    <img v-if="src && !broken" :src="src" alt="" referrerpolicy="no-referrer" @error="broken = true" />
    <template v-else>{{ initial }}</template>
  </span>
</template>

<style scoped>
.admin-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 28px;
  height: 28px;
  overflow: hidden;
  border-radius: 50%;
  background: var(--hub-accent-bg);
  color: var(--hub-accent);
  font-size: 13px;
  font-weight: 500;
}
.admin-avatar img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
</style>
