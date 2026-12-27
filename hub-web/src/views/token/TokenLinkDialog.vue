<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { listAdmins, setTokenAdmin } from '../../api/admin'
import type { AdminAccount, TokenRow } from '../../api/types'
import { errorMessage } from '../../utils/errors'
import { useTokenDialogSession } from './useTokenDialogSession'

const props = defineProps<{ modelValue: boolean; token: TokenRow | null }>()
const emit = defineEmits<{
  'update:modelValue': [boolean]
  saving: [id: number, active: boolean]
  saved: []
  refresh: []
}>()

const accounts = ref<AdminAccount[]>([])
// 0 表示不关联（独立令牌），el-select 的选项值不能用 null
const NONE = 0
const choice = ref<number>(NONE)
const busy = ref(false)
const { session, invalidate, revision, conflict, errorText, saveFailed, refresh } = useTokenDialogSession(props, emit)

// 只有启用中的账号才能被关联
const options = computed(() => [
  { id: NONE, label: '不关联（独立令牌）' },
  ...accounts.value.filter((a) => a.status === 'ACTIVE').map((a) => ({ id: a.id, label: a.displayName })),
])

watch(
  session,
  async (mine) => {
    busy.value = false
    accounts.value = []
    choice.value = props.token?.adminId ?? NONE
    if (!mine || !props.token) return
    try {
      const list = await listAdmins()
      if (mine === session.value) accounts.value = list
    } catch (e) {
      if (mine === session.value && !errorText.value) errorText.value = errorMessage(e)
    }
  },
  { immediate: true },
)

async function submit() {
  const mine = session.value
  if (!mine || !props.token || busy.value || conflict.value) return
  const id = props.token.id
  busy.value = true
  errorText.value = ''
  emit('saving', id, true)
  try {
    const adminId = choice.value === NONE ? null : choice.value
    if (revision.value == null) await setTokenAdmin(id, adminId)
    else await setTokenAdmin(id, adminId, revision.value)
    emit('saved')
    if (mine === session.value) emit('update:modelValue', false)
  } catch (e) {
    saveFailed(mine, e)
  } finally {
    emit('saving', id, false)
    if (mine === session.value) busy.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="`关联账号 - ${token?.userName ?? ''}`"
    width="min(480px, calc(100vw - 32px))"
    destroy-on-close
    :close-on-click-modal="false"
    @close="invalidate"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert v-if="errorText" type="error" :closable="false" show-icon :title="errorText" class="err">
      <template v-if="conflict">刷新将关闭窗口并丢弃当前选择。<el-button size="small" @click="refresh">刷新</el-button></template>
    </el-alert>
    <el-select v-model="choice" :disabled="busy" filterable class="full" aria-label="关联账号">
      <el-option v-for="o in options" :key="o.id" :label="o.label" :value="o.id" />
    </el-select>
    <p class="hint">关联后令牌按该账号的数据权限执行，令牌自己配置的权限不再生效；账号停用后名下令牌立即不可用。</p>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="busy" :aria-busy="busy" :disabled="conflict" @click="submit">确定</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.err {
  margin-bottom: 12px;
}
.full {
  width: 100%;
}
.hint {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--hub-muted);
}
</style>
