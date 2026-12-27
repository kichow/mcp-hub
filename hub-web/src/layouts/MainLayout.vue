<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useRoute, useRouter } from 'vue-router'
import { feishuConfig, listAdmins } from '../api/admin'
import AccountMenu from '../components/AccountMenu.vue'
import IconAudit from '../components/icons/IconAudit.vue'
import IconBrand from '../components/icons/IconBrand.vue'
import IconDatasource from '../components/icons/IconDatasource.vue'
import IconPeople from '../components/icons/IconPeople.vue'
import IconToken from '../components/icons/IconToken.vue'
import { useViewport } from '../composables/useViewport'
import { account } from '../session'
import { feishuErrorText, feishuResultText } from '../utils/feishuMessages'

// 宽度 < 960 时侧栏收成图标栏
const { narrow } = useViewport()

const NAV = [
  { path: '/datasources', label: '数据源', icon: IconDatasource },
  { path: '/tokens', label: '令牌', icon: IconToken },
  { path: '/audit', label: '审计', icon: IconAudit },
  { path: '/admins', label: '管理员', icon: IconPeople, adminOnly: true },
]

const isAdmin = computed(() => account.me?.role === 'ADMIN')
// 成员看不到管理员页的入口
const navItems = computed(() => NAV.filter((i) => !i.adminOnly || isAdmin.value))

// 待审批数量：只在进入页面和路由切换时刷新，不轮询；请求失败时保留旧值，不打扰当前页面
const route = useRoute()
const router = useRouter()

// 飞书是否已配置：布局挂载时取一次，失败按未配置处理
const feishuEnabled = ref(false)
onMounted(async () => {
  try {
    feishuEnabled.value = (await feishuConfig()).enabled
  } catch {
    feishuEnabled.value = false
  }
})

// 飞书绑定回跳带 ?feishu=bound 或 ?feishu_error=<编码>：显示结果后只清掉这两个参数
watch(
  () => [route.query.feishu, route.query.feishu_error],
  async ([result, error]) => {
    if (result === undefined && error === undefined) return
    const resultText = typeof result === 'string' ? feishuResultText(result) : null
    const errorText = typeof error === 'string' ? feishuErrorText(error) : null
    if (resultText) ElMessage.success(resultText)
    if (errorText) ElMessage.error(errorText)
    const { feishu: _f, feishu_error: _e, ...rest } = route.query
    await router.replace({ path: route.path, query: rest, hash: route.hash })
  },
  { immediate: true },
)
watch(
  [() => route.path, isAdmin, () => account.me?.id],
  async ([, admin], _, onCleanup) => {
    if (!admin) {
      account.pending = 0
      return
    }
    // 管理员页直接用当前列表更新角标，避免重复加载。切页或退出后丢弃旧响应。
    if (route.matched.at(-1)?.path === '/admins') return
    let current = true
    onCleanup(() => { current = false })
    try {
      const list = await listAdmins()
      if (current) account.pending = list.filter((a) => a.status === 'PENDING').length
    } catch {
      // 角标只是提示，失败不处理
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="hub-layout">
    <aside class="hub-aside" :class="{ 'is-collapsed': narrow }">
      <div class="hub-brand" :title="narrow ? 'MCP Hub' : undefined">
        <IconBrand class="hub-brand__mark" />
        <span v-if="!narrow">MCP Hub</span>
      </div>
      <nav class="hub-nav" aria-label="主导航">
        <router-link
          v-for="item in navItems"
          :key="item.path"
          :to="item.path"
          class="hub-nav__item"
          active-class="is-active"
          :aria-label="narrow ? item.label : undefined"
          :title="narrow ? item.label : undefined"
        >
          <component :is="item.icon" class="hub-nav__icon" />
          <span v-if="!narrow">{{ item.label }}</span>
          <span
            v-if="item.adminOnly && account.pending > 0"
            class="hub-nav__badge"
            :aria-label="`${account.pending} 个待审批`"
          >{{ account.pending }}</span>
        </router-link>
      </nav>
      <!-- 账号信息用路由守卫确认登录时拿到的 /me，不再另外请求 -->
      <AccountMenu :me="account.me" :collapsed="narrow" :feishu-enabled="feishuEnabled" />
    </aside>
    <main class="hub-main"><router-view /></main>
  </div>
</template>

<style scoped>
.hub-layout {
  display: flex;
  min-height: 100vh;
  background: var(--hub-canvas);
}
/* 侧栏固定在视口里，内容滚动时导航和账号块始终可见 */
.hub-aside {
  position: sticky;
  top: 0;
  z-index: 10;
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  width: var(--hub-aside-width);
  height: 100vh;
  box-sizing: border-box;
  border-right: 1px solid var(--hub-line);
  background: var(--hub-surface);
}
.hub-aside.is-collapsed {
  width: var(--hub-aside-collapsed-width);
}
.hub-brand {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 56px;
  padding: 0 16px;
  font-size: 15px;
  font-weight: 500;
  color: var(--hub-ink);
  white-space: nowrap;
}
.hub-brand__mark {
  flex-shrink: 0;
  font-size: 24px;
  color: var(--hub-accent);
}
.is-collapsed .hub-brand {
  justify-content: center;
  padding: 0;
}
.hub-nav {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  padding: 8px;
}
.hub-nav__item {
  display: flex;
  align-items: center;
  gap: 10px;
  height: 36px;
  padding: 0 10px;
  border-radius: 6px;
  color: var(--hub-muted);
  font-size: 14px;
  text-decoration: none;
  white-space: nowrap;
}
.hub-nav__item:hover {
  background: var(--hub-hover);
  color: var(--hub-ink);
}
.hub-nav__item:focus-visible {
  outline: 2px solid var(--hub-accent);
  outline-offset: -2px;
}
/* 选中项：accent-bg 底色加 accent 文字 */
.hub-nav__item.is-active {
  background: var(--hub-accent-bg);
  color: var(--hub-accent);
  font-weight: 500;
}
.hub-nav__icon {
  flex-shrink: 0;
  font-size: 18px;
}
.is-collapsed .hub-nav__item {
  justify-content: center;
  padding: 0;
}
/* 待审批数量角标：宽侧栏靠右，图标栏里贴在图标右上角 */
.hub-nav__badge {
  margin-left: auto;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  box-sizing: border-box;
  border-radius: 9px;
  background: var(--hub-accent);
  color: #fff;
  font-size: 12px;
  font-weight: 500;
  line-height: 18px;
  text-align: center;
}
.is-collapsed .hub-nav__item {
  position: relative;
}
.is-collapsed .hub-nav__badge {
  position: absolute;
  top: 2px;
  right: 4px;
  margin: 0;
}
/* min-width: 0 让表格在内容区内收缩，不把页面撑出横向滚动 */
.hub-main {
  flex: 1;
  min-width: 0;
  padding: 24px 28px;
  box-sizing: border-box;
}
@media (max-width: 959.98px) {
  .hub-main {
    padding: 20px 16px;
  }
}
@media (max-width: 639.98px) {
  .hub-main {
    padding: 16px 12px;
  }
}
</style>

<!-- 页面骨架的公共样式，供各页面直接使用（不加 scoped） -->
<style>
/* 页头：左侧标题（19 px）加一行概况，右侧放本页唯一的主按钮；放不下时按钮换到下一行 */
.hub-page-header {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px 16px;
  margin-bottom: 16px;
}
.hub-page-header__main {
  min-width: 0;
}
.hub-page-header__title {
  margin: 0;
  font-size: var(--hub-title-size);
  font-weight: 500;
  line-height: 28px;
  color: var(--hub-ink);
}
.hub-page-header__summary {
  margin: 2px 0 0;
  font-size: 12.5px;
  line-height: 18px;
  color: var(--hub-muted);
}
.hub-page-header__actions {
  display: flex;
  flex-shrink: 0;
  gap: 8px;
}
/* 筛选栏：一行放不下时换行 */
.hub-filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}
/* 搜索框等需要占满剩余宽度的项 */
.hub-filter-bar > .hub-filter-bar__grow {
  flex: 1 1 200px;
  min-width: 0;
}
/* 很窄时每项至少 140 px，自动排成多行，不出现横向滚动 */
@media (max-width: 639.98px) {
  .hub-filter-bar > * {
    flex: 1 1 140px;
    min-width: 0;
  }
}
</style>
