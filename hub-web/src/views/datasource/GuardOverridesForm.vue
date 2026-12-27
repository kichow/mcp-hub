<script setup lang="ts">
import { computed } from 'vue'
import type { GuardDefaults } from '../../api/types'
import type { GuardForm } from './form'

// keys：连接器声明的生效项，只渲染这些；defaults：平台默认值，未加载或加载失败时为 null；
// toolGroup：连接器的工具组，决定超时取哪一项默认值；env：对话框里当前选中的环境，未选时为空串
const props = defineProps<{
  guard: GuardForm
  keys: string[]
  defaults?: GuardDefaults | null
  toolGroup?: string
  env?: string
}>()

const shown = (key: string) => props.keys.includes(key)

// 数字项留空时的占位：「默认 N」；默认值接口的键名与覆盖项不同，超时按工具组取 SQL 或 Redis 的那一项
type NumberKey = 'defaultRows' | 'maxRows' | 'timeoutSeconds' | 'fullScanThreshold' | 'maxAffectedRows'
function defaultText(key: NumberKey): string {
  const d = props.defaults
  if (!d) return '默认'
  const value = key === 'timeoutSeconds'
    ? (props.toolGroup === 'sql' ? d.sqlTimeoutSeconds : d.redisTimeoutSeconds)
    : d[key]
  return value === undefined || value === null ? '默认' : `默认 ${value}`
}

// 执行前检查的默认值与服务端 GuardPolicy.resolve 一致：生产拒绝，其他环境关闭；还没选环境时说明按环境定
const PRECHECK_DEFAULT = computed(() => {
  if (props.env === 'prod') return '默认 拒绝'
  return props.env ? '默认 关闭' : '默认（按环境）'
})
// 脱敏默认开启；这两项都不在默认值接口里
const MASKING_DEFAULT = '默认开启'

const STRATEGIES = [
  { value: 'PHONE', label: '手机号' },
  { value: 'ID_CARD', label: '证件号' },
  { value: 'EMAIL', label: '邮箱' },
  { value: 'FULL', label: '全部遮盖' },
] as const

function addRule() {
  props.guard.extraMaskRules.push({ columnPattern: '', strategy: 'PHONE', draft: true })
}
function removeRule(i: number) {
  props.guard.extraMaskRules.splice(i, 1)
}
</script>

<template>
  <div class="guard">
    <div v-if="shown('defaultRows')" class="guard-card">
      <el-form-item label="默认返回行数">
        <el-input-number v-model="guard.defaultRows" :min="1" :max="10000" :controls="false"
          :placeholder="defaultText('defaultRows')" />
      </el-form-item>
    </div>
    <div v-if="shown('maxRows')" class="guard-card">
      <el-form-item label="最大返回行数">
        <el-input-number v-model="guard.maxRows" :min="1" :max="10000" :controls="false"
          :placeholder="defaultText('maxRows')" />
      </el-form-item>
    </div>
    <div v-if="shown('timeoutSeconds')" class="guard-card">
      <el-form-item label="超时（秒）">
        <el-input-number v-model="guard.timeoutSeconds" :min="1" :max="300" :controls="false"
          :placeholder="defaultText('timeoutSeconds')" />
      </el-form-item>
    </div>
    <div v-if="shown('fullScanThreshold')" class="guard-card">
      <el-form-item label="全表扫描阈值">
        <el-input-number v-model="guard.fullScanThreshold" :min="0" :controls="false"
          :placeholder="defaultText('fullScanThreshold')" />
      </el-form-item>
    </div>
    <!-- 一条写语句最多影响的行数，超过时整条语句回滚 -->
    <div v-if="shown('maxAffectedRows')" class="guard-card">
      <el-form-item label="最大影响行数">
        <el-input-number v-model="guard.maxAffectedRows" :min="1" :controls="false"
          :placeholder="defaultText('maxAffectedRows')" />
      </el-form-item>
    </div>
    <div v-if="shown('precheck')" class="guard-card">
      <el-form-item label="执行前检查">
        <!-- el-option 不接受 null。界面用空串表示继承，表单仍用 null，保留显式 false。 -->
        <el-select :model-value="guard.precheck ?? ''" :placeholder="PRECHECK_DEFAULT"
          @update:model-value="guard.precheck = $event === '' ? null : $event">
          <el-option :label="PRECHECK_DEFAULT" value="" />
          <el-option label="关闭" value="OFF" />
          <el-option label="仅提示" value="WARN" />
          <el-option label="拒绝" value="REJECT" />
        </el-select>
      </el-form-item>
    </div>
    <div v-if="shown('masking')" class="guard-card">
      <el-form-item label="结果脱敏">
        <el-select :model-value="guard.masking ?? ''" :placeholder="MASKING_DEFAULT"
          @update:model-value="guard.masking = $event === '' ? null : $event">
          <el-option :label="MASKING_DEFAULT" value="" />
          <el-option label="开启" :value="true" />
          <el-option label="关闭" :value="false" />
        </el-select>
      </el-form-item>
    </div>
    <div v-if="shown('extraMaskRules')" class="guard-card is-wide">
      <el-form-item label="追加脱敏规则">
        <div class="rules">
          <el-alert v-if="guard.fixedMasking === false" type="warning" :closable="false" show-icon
            title="此数据源的字段脱敏已关闭，追加规则暂不生效。可通过管理 API 重新开启。" />
          <div v-for="(r, i) in guard.extraMaskRules" :key="i" class="rule">
            <el-input v-model="r.columnPattern" placeholder="列名正则" />
            <el-select v-model="r.strategy" class="rule__strategy">
              <el-option v-for="s in STRATEGIES" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
            <el-button link type="danger" @click="removeRule(i)">删除</el-button>
          </div>
          <el-button link type="primary" @click="addRule">+ 添加规则</el-button>
        </div>
      </el-form-item>
    </div>
  </div>
</template>

<style scoped>
/* 护栏项排成小卡片，一行放几张由宽度决定 */
.guard {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(170px, 1fr));
  gap: 10px;
}
.guard-card {
  padding: 10px 12px 2px;
  border: 1px solid var(--hub-line);
  border-radius: 8px;
  background: color-mix(in srgb, var(--hub-ink) 2%, var(--hub-surface));
}
/* 追加脱敏规则占满一行 */
.guard-card.is-wide {
  grid-column: 1 / -1;
}
.guard-card :deep(.el-form-item) {
  margin-bottom: 10px;
}
.guard-card :deep(.el-input-number),
.guard-card :deep(.el-select) {
  width: 100%;
}
.guard-card :deep(.el-input__inner) {
  text-align: left;
}
.rules {
  width: 100%;
}
.rule {
  display: flex;
  gap: 8px;
  margin-bottom: 8px;
}
.rule__strategy {
  flex: 0 0 130px;
}
</style>
