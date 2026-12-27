<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { changePassword } from '../api/admin'
import { ApiError } from '../api/http'
import { useDialogSession } from '../composables/useDialogSession'
import { errorMessage, remainingAttempts, retryAfterMinutes } from '../utils/errors'

const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const router = useRouter()
const { session, invalidate } = useDialogSession(() => props.modelValue)
const formRef = ref<FormInstance>()
const form = reactive({ currentPassword: '', newPassword: '', confirmPassword: '' })
const saving = ref(false)
const error = ref('')

// 与服务端同一套规则：至少 12 位，UTF-8 编码后不超过 72 字节（bcrypt 只取前 72 字节）
const MIN_LENGTH = 12
const MAX_BYTES = 72
const encoder = new TextEncoder()

const rules: FormRules = {
  currentPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    {
      trigger: 'blur',
      validator: (_rule, value: string, callback) => {
        // 按字符（码点）计长度，与服务端一致；表情等一个字符算一位
        if ([...value].length < MIN_LENGTH) callback(new Error(`新密码至少 ${MIN_LENGTH} 位`))
        else if (encoder.encode(value).length > MAX_BYTES) callback(new Error(`新密码不超过 ${MAX_BYTES} 字节（一个汉字占 3 字节）`))
        else callback()
      },
    },
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      trigger: 'blur',
      validator: (_rule, value: string, callback) => {
        if (value !== form.newPassword) callback(new Error('两次输入的新密码不一致'))
        else callback()
      },
    },
  ],
}

// 新密码改动后，已填的确认密码要重新比对，避免留着过期的「不一致」提示
watch(
  () => form.newPassword,
  () => {
    if (form.confirmPassword) formRef.value?.validateField('confirmPassword').catch(() => {})
  },
)

// 关闭即清空，避免隐藏的表单一直持有输入的密码。
watch(
  session,
  () => {
    saving.value = false
    form.currentPassword = ''
    form.newPassword = ''
    form.confirmPassword = ''
    error.value = ''
    formRef.value?.clearValidate()
  },
)

function close() {
  emit('update:modelValue', false)
}

// 把服务端错误翻译成提示：当前密码错带剩余次数，被锁定带等待分钟数，其余用服务端原话
function failureText(e: unknown): string {
  if (e instanceof ApiError && e.code === 'BAD_PASSWORD') {
    const n = remainingAttempts(e)
    if (n !== null) return n > 0 ? `当前密码不正确，还可尝试 ${n} 次` : '当前密码不正确，已达到尝试上限，请稍后再试'
  }
  const minutes = retryAfterMinutes(e)
  if (minutes !== null) return `尝试次数过多，请 ${minutes} 分钟后再试`
  return errorMessage(e)
}

async function submit() {
  const mine = session.value
  if (!mine || saving.value) return
  saving.value = true
  error.value = ''
  try {
    const valid = await formRef.value?.validate().catch(() => false)
    if (!valid || mine !== session.value) return
    await changePassword(form.currentPassword, form.newPassword)
    // 服务端已让所有会话失效并清除了 Cookie，直接回登录页
    ElMessage.success('密码已修改，请重新登录')
    if (mine === session.value) close()
    await router.replace('/login')
  } catch (e) {
    if (mine !== session.value) return
    error.value = failureText(e)
    if (e instanceof ApiError && e.code === 'BAD_PASSWORD') form.currentPassword = ''
  } finally {
    if (mine === session.value) saving.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="修改密码"
    width="min(420px, calc(100vw - 32px))"
    class="hub-password-dialog"
    append-to-body
    destroy-on-close
    :close-on-click-modal="false"
    @close="invalidate"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-form ref="formRef" :model="form" :rules="rules" :disabled="saving" label-position="top" @submit.prevent="submit">
      <el-form-item label="当前密码" prop="currentPassword">
        <el-input v-model="form.currentPassword" type="password" show-password autocomplete="current-password" />
      </el-form-item>
      <el-form-item label="新密码" prop="newPassword">
        <el-input v-model="form.newPassword" type="password" show-password autocomplete="new-password" />
      </el-form-item>
      <el-form-item label="确认新密码" prop="confirmPassword">
        <el-input v-model="form.confirmPassword" type="password" show-password autocomplete="new-password" />
      </el-form-item>
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="error" />
      <p class="note">密码至少 12 个字符、不超过 72 字节，不能全是空白，不能以 change-me 开头。修改成功后，所有已登录的会话都会失效，需要用新密码重新登录。</p>
      <!-- 让回车也能提交 -->
      <button type="submit" hidden />
    </el-form>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :loading="saving" :aria-busy="saving" @click="submit">确认修改</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.error {
  margin-bottom: 12px;
}
.note {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--hub-muted);
}
</style>
