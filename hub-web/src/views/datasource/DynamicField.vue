<script setup lang="ts">
import { computed } from 'vue'
import type { FieldSpec } from '../../api/types'

const props = defineProps<{
  field: FieldSpec
  // 是否必填（密文字段由外部按编辑状态计算）
  required: boolean
  // 编辑时密文已设置且无需重填，用于占位提示
  secretKept: boolean
  // 编辑时改了连接地址或账号，原有密文失效需重填
  secretReset?: boolean
  canClear?: boolean
}>()
const model = defineModel<string | boolean>({ required: true })
const clearSecret = defineModel<boolean>('clearSecret', { default: false })

const placeholder = computed(() => {
  if (!props.field.secret) return ''
  if (clearSecret.value) return '测试时不使用此凭据，保存后清除'
  if (props.secretReset) return `连接信息已变更，请重新填写${props.field.label}`
  return props.secretKept ? '已设置，留空则不修改' : ''
})
const hint = computed(() => {
  const backend = props.field.hint ?? ''
  const parts: string[] = []
  // 后端提示已说明逗号分隔时不再追加
  if (props.field.type === 'LIST' && !backend.includes('逗号')) parts.push('多个值用英文逗号分隔')
  if (backend) parts.push(backend)
  return parts.join('；')
})
// 连接地址、账号这类标识（endpoint 字段）用等宽字体，密文除外
const mono = computed(() => props.field.endpoint && !props.field.secret)
</script>

<template>
  <el-form-item :label="field.label" :required="required">
    <el-switch v-if="field.type === 'BOOLEAN'" v-model="model as boolean" />
    <el-select v-else-if="field.type === 'SELECT'" v-model="model as string" style="width: 100%">
      <el-option v-for="o in field.options ?? []" :key="o" :label="o" :value="o" />
    </el-select>
    <el-input
      v-else-if="field.secret"
      v-model="model as string"
      type="password"
      show-password
      autocomplete="new-password"
      :aria-label="field.label"
      :disabled="clearSecret || undefined"
      :placeholder="placeholder"
    />
    <el-input v-else-if="field.type === 'INT'" v-model="model as string" type="number" :class="{ 'hub-mono': mono }" />
    <el-input v-else v-model="model as string" :class="{ 'hub-mono': mono }" />
    <el-checkbox v-if="canClear" v-model="clearSecret">清除已保存的{{ field.label }}</el-checkbox>
    <div v-if="hint" class="hint">{{ hint }}</div>
  </el-form-item>
</template>

<style scoped>
/* 提示写在字段下方 */
.hint {
  width: 100%;
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--hub-muted);
}
/* 输入框不继承外层字体，等宽要写到 input 上 */
.hub-mono :deep(.el-input__inner) {
  font-family: var(--hub-font-mono);
}
</style>
