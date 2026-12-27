<script setup lang="ts">
import { computed } from 'vue'
import { ElMessage } from 'element-plus'
import type { AuditView, EnvCode } from '../../api/types'
import EnvBadge from '../../components/EnvBadge.vue'
import { useViewport } from '../../composables/useViewport'
import { COPY_FAIL, COPY_OK, copyText } from '../../utils/clipboard'
import { ENV_ORDER } from '../../utils/env'
import { formatTime } from '../../utils/time'
import OutcomeTag from './OutcomeTag.vue'
import WriteTag from './WriteTag.vue'
import { isWriteRow } from './query'

// 列表行已包含全部字段，抽屉直接展示，不再额外请求
const props = defineProps<{ modelValue: boolean; row: AuditView | null }>()
defineEmits<{ 'update:modelValue': [value: boolean] }>()

// 使用者：令牌使用者加上调用时关联的账号；没有关联账号的是独立令牌
const userText = computed(() => {
  const r = props.row
  if (!r) return '-'
  const name = r.userName ?? '-'
  if (r.tokenId === null) return name
  return r.adminName ? `${name}（账号：${r.adminName}）` : `${name}（独立令牌）`
})

// 窄屏时抽屉占满宽度，避免左侧只剩一条窄缝
const { compact } = useViewport()

// 只有已知环境才显示环境标签，旧数据里的未知值不显示
const knownEnv = (env: string | null): env is EnvCode => ENV_ORDER.includes(env as EnvCode)

async function copy(text: string | null) {
  if (!text) return
  if (await copyText(text)) ElMessage.success(COPY_OK)
  else ElMessage.error(COPY_FAIL)
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="审计详情"
    :size="compact ? '100%' : '560px'"
    direction="rtl"
    class="audit-drawer"
    @update:model-value="$emit('update:modelValue', $event)"
  >
    <template v-if="row">
      <p class="audit-time">{{ formatTime(row.createdAt) }}</p>

      <section class="audit-field" data-field="result">
        <div class="audit-field__label">结果</div>
        <div class="audit-field__value">
          <div class="result-line">
            <WriteTag v-if="isWriteRow(row)" />
            <OutcomeTag :outcome="row.outcome" />
            <span v-if="row.rule" class="result-rule">护栏规则 {{ row.rule }}</span>
          </div>
          <div v-if="row.errorMessage" class="block-title">
            <span>原因</span>
            <el-button link type="primary" aria-label="复制原因" @click="copy(row.errorMessage)">复制</el-button>
          </div>
          <pre v-if="row.errorMessage" class="audit-text err">{{ row.errorMessage }}</pre>
        </div>
      </section>

      <section class="audit-field" data-field="statement">
        <div class="audit-field__head">
          <span class="audit-field__label">语句</span>
          <el-button v-if="row.statement" link type="primary" aria-label="复制语句" @click="copy(row.statement)">复制</el-button>
        </div>
        <div class="audit-field__value">
          <pre v-if="row.statement" class="audit-text stmt hub-mono">{{ row.statement }}</pre>
          <span v-else class="empty">-</span>
        </div>
      </section>

      <dl class="audit-grid">
        <div class="audit-field" data-field="user">
          <dt class="audit-field__label">使用者</dt>
          <dd class="audit-field__value">{{ userText }}</dd>
        </div>
        <div class="audit-field" data-field="tool">
          <dt class="audit-field__label">工具</dt>
          <dd class="audit-field__value">{{ row.tool }}</dd>
        </div>
        <div class="audit-field" data-field="datasource">
          <dt class="audit-field__label">数据源</dt>
          <dd class="audit-field__value">
            <template v-if="row.datasourceCode">
              <span class="hub-mono">{{ row.datasourceCode }}</span>
              <EnvBadge v-if="knownEnv(row.env)" :env="row.env" class="ds-env" />
            </template>
            <template v-else>-</template>
          </dd>
        </div>
        <div class="audit-field" data-field="duration">
          <dt class="audit-field__label">耗时</dt>
          <dd class="audit-field__value">
            {{ row.durationMs === null ? '-' : `${row.durationMs} ms` }}<template v-if="row.rowCount !== null"> · {{ row.rowCount }} 行</template><template v-if="row.affectedRows !== null"> · 影响 {{ row.affectedRows }} 行</template>
          </dd>
        </div>
        <div class="audit-field" data-field="clientIp">
          <dt class="audit-field__label">来源 IP</dt>
          <dd class="audit-field__value">{{ row.clientIp ?? '-' }}</dd>
        </div>
        <div class="audit-field" data-field="requestId">
          <dt class="audit-field__label">请求编号</dt>
          <dd class="audit-field__value request-line">
            <template v-if="row.requestId">
              <span class="audit-request-id hub-mono">{{ row.requestId }}</span>
              <el-button link type="primary" aria-label="复制请求编号" @click="copy(row.requestId)">复制</el-button>
            </template>
            <template v-else>-</template>
          </dd>
        </div>
      </dl>
    </template>
  </el-drawer>
</template>

<style scoped>
.audit-time {
  margin: -8px 0 16px;
  font-size: 12.5px;
  color: var(--hub-muted);
}
.audit-field {
  margin-bottom: 16px;
}
/* 标签行：左侧字段名，右侧可放「复制」 */
.audit-field__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 0 0 6px;
}
.audit-field__head .audit-field__label {
  margin: 0;
}
.audit-field__label {
  display: block;
  margin: 0 0 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--hub-muted);
}
.audit-field__value {
  margin: 0;
  font-size: 14px;
  color: var(--hub-ink);
  overflow-wrap: anywhere;
}
.result-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.result-rule {
  font-size: 13px;
  color: var(--hub-muted);
}
.block-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 12px 0 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--hub-muted);
}
/* 使用者、工具等短字段两列排布，窄屏时一列 */
.audit-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 24px;
  margin: 0;
  padding-top: 16px;
  border-top: 1px solid var(--hub-line);
}
@media (max-width: 639.98px) {
  .audit-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
/* 请求编号独占一行，编号很长时折行 */
.audit-grid [data-field='requestId'] {
  grid-column: 1 / -1;
}
.request-line {
  display: flex;
  align-items: center;
  gap: 8px;
}
.audit-request-id {
  font-size: 13px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.ds-env {
  margin-left: 6px;
  vertical-align: 1px;
}
/* 语句和原因的文本框：保留换行并自动折行，超长内容不撑破抽屉；语句另加 hub-mono 用等宽字体 */
.audit-text {
  margin: 0;
  padding: 10px 12px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--hub-line);
  border-radius: 6px;
  font-family: var(--hub-font);
  font-size: 13px;
  line-height: 1.55;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-all;
  max-height: 40vh;
  overflow: auto;
}
.audit-text.stmt {
  font-family: var(--hub-font-mono);
}
.audit-text.err {
  color: var(--hub-danger);
}
.empty {
  color: var(--hub-muted);
}
</style>
