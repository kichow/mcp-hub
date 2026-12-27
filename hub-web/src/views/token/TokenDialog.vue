<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { FormInstance, FormRules } from 'element-plus'
import { createToken, listAdmins, updateToken } from '../../api/admin'
import type { AdminAccount, CreatedToken, TokenRow } from '../../api/types'
import { account } from '../../session'
import { toIsoUtc } from '../../utils/time'
import { useViewport } from '../../composables/useViewport'
import { useTokenDialogSession } from './useTokenDialogSession'

const props = defineProps<{ modelValue: boolean; token: TokenRow | null }>()
const emit = defineEmits<{
  'update:modelValue': [boolean]
  saving: [id: number | null, active: boolean]
  saved: []
  refresh: []
  issued: [CreatedToken]
}>()

const formRef = ref<FormInstance>()
const form = ref<{ userName: string; expiresAt: Date | null; remark: string; adminId: number | null }>({
  userName: '', expiresAt: null, remark: '', adminId: null,
})
// 管理员发令牌时可以选关联账号；成员发的令牌服务端一律关联到本人。编辑时不在这里改，走列表里的「关联账号」
const accounts = ref<AdminAccount[]>([])
const canLink = computed(() => account.me?.role === 'ADMIN' && !props.token)
const activeAccounts = computed(() => accounts.value.filter((a) => a.status === 'ACTIVE'))
// 窄屏时标签放到输入框上方，输入框占满宽度
const { compact } = useViewport()
const { session, invalidate, revision, conflict, errorText, saveFailed, refresh } = useTokenDialogSession(props, emit)
const busy = ref(false)
// 发放成功后原文只能展示一次。关窗后仍交给列表展示，返回前不重复发放。
const issuing = ref(false)
const pending = computed(() => busy.value || (issuing.value && !props.token))

const rules: FormRules = {
  userName: [
    { required: true, message: '请填写使用者', trigger: 'blur' },
    { max: 64, message: '使用者最长 64 个字', trigger: 'blur' },
  ],
}

// 每次打开时重置表单
watch(
  session,
  async (mine) => {
    busy.value = false
    accounts.value = []
    if (!mine) return
    const t = props.token
    form.value = {
      userName: t?.userName ?? '',
      expiresAt: t?.expiresAt ? new Date(t.expiresAt) : null,
      remark: t?.remark ?? '',
      adminId: null,
    }
    if (canLink.value) {
      // 账号列表只用于候选，加载失败时不关联也能发令牌
      const list = await listAdmins().catch(() => [])
      if (mine === session.value) accounts.value = list
    }
  },
  { immediate: true },
)

async function submit() {
  const mine = session.value
  if (!mine || pending.value || conflict.value) return
  busy.value = true
  errorText.value = ''
  try {
    if (!(await formRef.value?.validate().catch(() => false)) || mine !== session.value) return
    const req = {
      userName: form.value.userName.trim(),
      expiresAt: form.value.expiresAt ? toIsoUtc(form.value.expiresAt) : null,
      remark: form.value.remark.trim() || null,
      ...(canLink.value && form.value.adminId != null ? { adminId: form.value.adminId } : {}),
    }
    const id = props.token?.id ?? null
    emit('saving', id, true)
    try {
      if (id === null) {
        issuing.value = true
        emit('issued', await createToken(req))
      } else {
        await updateToken(id, revision.value == null ? req : { ...req, revision: revision.value })
        emit('saved')
      }
    } finally {
      if (id === null) issuing.value = false
      emit('saving', id, false)
    }
    if (mine === session.value) emit('update:modelValue', false)
  } catch (e) {
    saveFailed(mine, e)
  } finally {
    if (mine === session.value) busy.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="token ? '编辑令牌' : '发放令牌'"
    width="min(520px, calc(100vw - 32px))"
    destroy-on-close
    :close-on-click-modal="false"
    @close="invalidate"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert v-if="errorText" type="error" :closable="false" show-icon :title="errorText" class="err">
      <template v-if="conflict">刷新将关闭窗口并丢弃当前草稿。<el-button size="small" @click="refresh">刷新</el-button></template>
    </el-alert>
    <el-form ref="formRef" :model="form" :rules="rules" :disabled="busy" :label-position="compact ? 'top' : 'right'" label-width="90px" @submit.prevent>
      <el-form-item label="使用者" prop="userName">
        <el-input v-model="form.userName" placeholder="使用者姓名" maxlength="64" />
      </el-form-item>
      <el-form-item label="过期时间" prop="expiresAt">
        <el-date-picker v-model="form.expiresAt" type="datetime" placeholder="不选则永不过期" clearable class="full" />
      </el-form-item>
      <el-form-item v-if="canLink" label="关联账号" prop="adminId">
        <el-select v-model="form.adminId" placeholder="不选则为独立令牌，单独配置权限" clearable filterable class="full" aria-label="关联账号">
          <el-option v-for="a in activeAccounts" :key="a.id" :label="a.displayName" :value="a.id" />
        </el-select>
        <div class="hint">关联后令牌按该账号的数据权限执行</div>
      </el-form-item>
      <el-form-item label="备注" prop="remark">
        <el-input v-model="form.remark" type="textarea" :rows="2" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="pending" :aria-busy="pending" :disabled="conflict" @click="submit">确定</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.err {
  margin-bottom: 16px;
}
/* 日期选择框与其他输入框同宽 */
.hint {
  width: 100%;
  font-size: 12px;
  line-height: 18px;
  color: var(--hub-muted);
}
.full,
.full :deep(.el-input__wrapper) {
  width: 100%;
}
:deep(.el-date-editor.full) {
  width: 100%;
}
</style>
