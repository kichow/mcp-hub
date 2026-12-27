<script setup lang="ts">
import { useRouter } from 'vue-router'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { boot } from './session'

const router = useRouter()

// 重试：确认登录失败时重新进入原地址；页面资源加载失败时刷新整页
function retry() {
  if (boot.reload) {
    window.location.reload()
    return
  }
  const path = boot.retryPath || '/'
  boot.error = ''
  router.replace(path).catch(() => {})
}
</script>

<template>
  <!-- 组件按需引入后不再全局安装 Element Plus，中文语言包经 config-provider 提供 -->
  <el-config-provider :locale="zhCn">
    <div v-if="boot.error" class="boot">
      <el-result icon="error" title="页面加载失败" :sub-title="boot.error">
        <template #extra>
          <el-button type="primary" @click="retry">{{ boot.reload ? '刷新页面' : '重试' }}</el-button>
        </template>
      </el-result>
    </div>
    <template v-else>
      <div v-if="boot.checking" class="boot">正在加载…</div>
      <router-view />
    </template>
  </el-config-provider>
</template>

<style scoped>
.boot {
  padding-top: 15vh;
  text-align: center;
  color: var(--el-text-color-secondary);
}
</style>
