<script setup lang="ts">
import { onScopeDispose, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { CreatedToken, TokenRow } from '../../api/types'
import { COPY_FAIL, COPY_OK, copyText } from '../../utils/clipboard'

const props = defineProps<{ modelValue: boolean; created: CreatedToken | null; grantBlocked?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [boolean]; grant: [TokenRow] }>()

// 令牌原文和配置只放在组件内部状态，关闭即清空
const rawToken = ref('')
const configText = ref('')

watch(
  () => props.modelValue,
  (open) => {
    if (open && props.created) {
      rawToken.value = props.created.rawToken
      configText.value = JSON.stringify(props.created.clientConfig, null, 2)
    } else {
      clear()
    }
  },
  { immediate: true },
)

function clear() {
  rawToken.value = ''
  configText.value = ''
}
onScopeDispose(clear)

function close() {
  clear()
  emit('update:modelValue', false)
}

// 去授权：先关闭并清掉令牌原文，再把新令牌交给列表页打开它的授权对话框
function goGrant() {
  if (props.grantBlocked) return
  const token = props.created?.token
  close()
  if (token) emit('grant', token)
}

async function copy(text: string) {
  if (await copyText(text)) ElMessage.success(COPY_OK)
  else ElMessage.error(COPY_FAIL)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue && rawToken !== ''"
    :title="created ? `令牌已发放 · ${created.token.userName}` : '令牌已发放'"
    width="min(640px, calc(100vw - 32px))"
    destroy-on-close
    :close-on-click-modal="false"
    :close-on-press-escape="false"
    :show-close="false"
  >
    <el-alert type="warning" :closable="false" show-icon title="令牌只显示这一次，关闭后无法再查看" />
    <p class="label">令牌</p>
    <div class="row">
      <el-input :model-value="rawToken" readonly class="hub-mono token-input" aria-label="令牌" />
      <el-button type="primary" plain @click="copy(rawToken)">复制</el-button>
    </div>
    <p class="label">客户端配置</p>
    <pre class="hub-mono config">{{ configText }}</pre>
    <el-button @click="copy(configText)">复制配置</el-button>
    <p v-if="grantBlocked && created?.token.adminId == null" class="label">请先完成当前编辑，稍后从令牌列表授权。</p>
    <template #footer>
      <el-button @click="close">我已保存，关闭</el-button>
      <!-- 关联了账号的令牌按账号的权限执行，没有可配置的 -->
      <el-button v-if="created?.token.adminId == null" type="primary" :disabled="grantBlocked" @click="goGrant">去授权数据源</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.row {
  display: flex;
  gap: 8px;
}
.token-input {
  flex: 1;
  min-width: 0;
}
/* 输入框内部也用等宽字体，Element Plus 的 input 不继承外层字体 */
.token-input :deep(.el-input__inner) {
  font-family: var(--hub-font-mono);
}
.label {
  margin: 16px 0 8px;
  font-size: 13px;
  font-weight: 500;
  color: var(--hub-ink);
}
.config {
  margin: 0 0 12px;
  padding: 12px;
  overflow: auto;
  max-height: 260px;
  font-size: 12.5px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--hub-line);
  border-radius: 6px;
}
</style>
