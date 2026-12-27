<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  createDatasource, getDatasourceDetail, getGuardDefaults, testDatasource, updateDatasource,
} from '../../api/admin'
import type { ConnectorView, DatasourceView, FieldSpec, GuardDefaults, TestResult } from '../../api/types'
import { useDialogSession } from '../../composables/useDialogSession'
import { CONFLICT_TEXT, conflictKind, errorMessage } from '../../utils/errors'
import { ENV_OPTIONS, envColorVar } from '../../utils/env'
import { formatTime } from '../../utils/time'
import DynamicField from './DynamicField.vue'
import GuardOverridesForm from './GuardOverridesForm.vue'
import { buildRequest, canClearSecret, emptyForm, endpointChanged, formFromView, secretRequired, type DatasourceForm } from './form'

const props = defineProps<{
  modelValue: boolean
  datasource: DatasourceView | null
  connectors: ConnectorView[]
  // 只读查看（成员）：输入框全部禁用，没有测试连接和保存，不调用只有管理员能用的接口
  readonly?: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [boolean]; saved: []; refresh: [] }>()

const isEdit = computed(() => props.datasource !== null)
function blankForm(): DatasourceForm {
  return emptyForm({ type: '', displayName: '', toolGroup: '', fields: [], notice: null, guardOverrideKeys: [] })
}

const form = ref<DatasourceForm>(blankForm())
const { session, invalidate } = useDialogSession(() => props.modelValue, () => props.datasource?.id, () => props.readonly)
let editVersion = 0
const errorText = ref('')
// 保存时可能是版本冲突：显示「刷新」按钮
const conflict = ref(false)
const testResult = ref<TestResult | null>(null)
const testError = ref('')
const testing = ref<symbol | null>(null)
const saving = ref(false)
const locked = computed(() => props.readonly || saving.value || !session.value)

const connector = computed(() => props.connectors.find((c) => c.type === form.value.type) ?? null)

// 只监听实际影响测试的字段。不要序列化或缓存包含密码的请求快照。
watch(
  () => [form.value.type, form.value.env, form.value.values, form.value.clearSecrets, form.value.guard],
  () => {
    testing.value = null
    testResult.value = null
    testError.value = ''
  },
  { deep: true, flush: 'sync' },
)

// 平台护栏默认值：护栏项留空时显示「默认 N」；加载失败时只显示「默认」，下次打开再试
const guardDefaults = ref<GuardDefaults | null>(null)
async function loadGuardDefaults(mine: symbol) {
  if (guardDefaults.value) return
  try {
    const defaults = await getGuardDefaults()
    if (mine === session.value) guardDefaults.value = defaults
  } catch {
    // 只影响占位文字，不打扰用户
  }
}

// 上次修改的时间和操作人：时间先用列表行里的，操作人要查详情；查询失败时只显示时间
const lastAt = ref<string | null>(null)
const lastBy = ref<string | null>(null)
async function loadLastChange(ds: DatasourceView, mine: symbol) {
  lastAt.value = ds.updatedAt
  lastBy.value = null
  try {
    const detail = await getDatasourceDetail(ds.id)
    if (mine !== session.value) return
    lastBy.value = detail.updatedBy
    if (detail.updatedAt) lastAt.value = detail.updatedAt
  } catch {
    // 只影响底部的操作人，不打扰用户
  }
}
// 底部左侧：「上次修改：2026-12-10 09:12，admin」，新建时不显示
const lastChange = computed(() => {
  if (!isEdit.value || !lastAt.value) return ''
  const at = formatTime(lastAt.value).slice(0, 16)
  return `上次修改：${at}${lastBy.value ? `，${lastBy.value}` : ''}`
})

// 每次打开时重置表单
watch(
  session,
  (mine) => {
    saving.value = false
    errorText.value = ''
    conflict.value = false
    if (!mine) {
      // 关闭时立即清掉密码，不等退出动画。
      form.value = blankForm()
      return
    }
    const ds = props.datasource
    editVersion = ds?.version ?? 0
    const c = ds ? props.connectors.find((x) => x.type === ds.type) : props.connectors[0]
    // 找不到连接器时也要清空，避免显示上一次的表单
    form.value = c ? (ds ? formFromView(ds, c) : emptyForm(c)) : blankForm()
    void loadGuardDefaults(mine)
    if (ds) void loadLastChange(ds, mine)
    else {
      lastAt.value = null
      lastBy.value = null
    }
  },
  { immediate: true },
)

// 连接字段分行：主机和紧随其后的端口放在同一行，其余各占一行
const fieldRows = computed<FieldSpec[][]>(() => {
  const fields = connector.value?.fields ?? []
  const rows: FieldSpec[][] = []
  for (let i = 0; i < fields.length; i++) {
    if (fields[i].key === 'host' && fields[i + 1]?.key === 'port') {
      rows.push([fields[i], fields[i + 1]])
      i++
    } else rows.push([fields[i]])
  }
  return rows
})

// 环境单选组按 roving tabindex 处理：整组只有一个 Tab 停留点（选中项，未选时是第一项）
const envTabStop = computed(() => form.value.env || ENV_OPTIONS[0].value)
// 方向键在选项间移动并选中（首尾相接），Home / End 跳到第一项和最后一项
function onEnvKey(e: KeyboardEvent, index: number) {
  if (locked.value) return
  const n = ENV_OPTIONS.length
  const step: Record<string, number> = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }
  let next: number
  if (e.key in step) next = (index + step[e.key] + n) % n
  else if (e.key === 'Home') next = 0
  else if (e.key === 'End') next = n - 1
  else return
  e.preventDefault()
  form.value.env = ENV_OPTIONS[next].value
  const buttons = (e.currentTarget as HTMLElement).parentElement?.querySelectorAll<HTMLElement>('.env-option')
  buttons?.[next]?.focus()
}

// 测试连接返回的提醒（如账号有写权限），旧后端不带时当作没有
const testWarnings = computed(() => testResult.value?.warnings ?? [])

// 新建时切换类型：保留基本信息，重置连接配置
function onTypeChange(type: string) {
  const c = props.connectors.find((x) => x.type === type)
  if (!c) return
  const old = form.value
  form.value = { ...emptyForm(c), code: old.code, name: old.name, env: old.env, remark: old.remark, guard: old.guard }
}

const reentry = computed(() => props.datasource?.needsSecretReentry === true)

// 触发重填的字段由连接器声明，例如 Loki 的租户也属于连接信息。
const reentryHint = computed(() => {
  const fields = connector.value?.fields ?? []
  const endpoints = fields.filter(f => f.endpoint && !f.secret).map(f => f.label)
  const secrets = fields.filter(f => f.secret).map(f => f.label)
  if (!endpoints.length || !secrets.length) return ''
  const names = endpoints.join('、') + (endpoints.length > 1 ? '中的任一项' : '')
  const clear = !props.readonly && fields.some(f => canClearSecret(f, props.datasource))
  return `修改${names}后，需重新填写已设置的${secrets.join('、')}` + (clear ? '。取消认证时可勾选清除可选凭据' : '')
})

// 编辑时改了连接地址或账号，原有密码不能沿用。
const endpointDirty = computed(() => {
  const c = connector.value
  return c !== null && endpointChanged(form.value, props.datasource, c)
})

function fieldRequired(field: FieldSpec) {
  return field.secret
    ? secretRequired(field, props.datasource, endpointDirty.value, form.value.clearSecrets.includes(field.key))
    : field.required
}

function savedSecret(field: FieldSpec) {
  return field.secret && !props.readonly && !reentry.value && props.datasource?.secretsSet[field.key] === true
}

function setClearSecret(key: string, clear: boolean) {
  const f = form.value
  f.values[key] = ''
  f.clearSecrets = f.clearSecrets.filter(k => k !== key)
  if (clear) f.clearSecrets.push(key)
}

// 前端必填校验：返回缺失项提示，空串表示通过
function missingText(): string {
  const f = form.value
  const c = connector.value
  const missing: string[] = []
  if (!f.code.trim()) missing.push('编码')
  if (!f.name.trim()) missing.push('名称')
  if (!f.env) missing.push('环境')
  for (const field of c?.fields ?? []) {
    const v = f.values[field.key]
    if (fieldRequired(field) && field.type !== 'BOOLEAN' && (field.secret ? String(v ?? '') : String(v ?? '').trim()) === '') missing.push(field.label)
  }
  return missing.length ? `请填写${missing.join('、')}` : ''
}

// 连接器列表未加载或找不到对应类型时无法组装请求，给出提示而不是没有反应
const CONNECTOR_MISSING = '连接器列表未加载，请刷新重试'

function valid(): boolean {
  testError.value = ''
  conflict.value = false
  errorText.value = connector.value ? missingText() : CONNECTOR_MISSING
  return errorText.value === ''
}

async function onTest() {
  const c = connector.value
  if (locked.value || testing.value || !valid() || !c) return
  const mine = Symbol()
  testResult.value = null
  testing.value = mine
  try {
    const req = buildRequest(form.value, c)
    const result = await testDatasource({
      id: props.datasource?.id ?? null,
      type: req.type,
      env: req.env,
      config: req.config,
      secrets: req.secrets,
      ...(req.clearSecrets ? { clearSecrets: req.clearSecrets } : {}),
      guard: req.guard,
    })
    if (mine === testing.value) testResult.value = result
  } catch (e) {
    if (mine === testing.value) testError.value = errorMessage(e)
  } finally {
    if (mine === testing.value) testing.value = null
  }
}

async function onSave() {
  const c = connector.value
  if (locked.value || testing.value || !valid() || !c) return
  const mine = session.value
  saving.value = true
  try {
    const req = buildRequest(form.value, c)
    // 编辑时带上打开时的版本号，别人先保存过则服务端返回 409
    if (props.datasource) await updateDatasource(props.datasource.id, { ...req, version: editVersion })
    else await createDatasource(req)
    // 旧窗口保存成功仍需刷新列表，但不能关闭用户后续打开的窗口。
    emit('saved')
    if (mine === session.value) emit('update:modelValue', false)
  } catch (e) {
    if (mine !== session.value) return
    // 失败时保留对话框和已填内容，错误就近显示。只有服务端明确是版本冲突时才换成统一提示；
    // 未带编码的 409 原样显示服务端的话，编辑时仍给出「刷新」按钮（可能是旧版服务端的版本冲突），新建时不给
    const kind = conflictKind(e)
    conflict.value = kind === 'version' || (kind === 'unknown' && props.datasource !== null)
    errorText.value = kind === 'version' ? CONFLICT_TEXT : errorMessage(e)
  } finally {
    if (mine === session.value) saving.value = false
  }
}

// 版本冲突后刷新：关闭对话框并重新加载列表，再打开编辑即是最新内容
function onRefresh() {
  emit('refresh')
  emit('update:modelValue', false)
}

defineExpose({ form })
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="readonly ? '查看数据源' : isEdit ? '编辑数据源' : '新增数据源'"
    width="min(720px, calc(100vw - 32px))"
    top="6vh"
    class="ds-dialog"
    :close-on-click-modal="false"
    destroy-on-close
    @update:model-value="emit('update:modelValue', $event)"
    @close="invalidate"
  >
    <el-form :model="form" label-position="top" class="ds-form" :disabled="locked" @submit.prevent>
      <!-- 库里这一行的配置读不出来：说明原因和修复办法 -->
      <div v-if="datasource?.loadError" class="ds-alert">
        <el-alert
          type="error"
          show-icon
          :closable="false"
          :title="`该数据源的配置无法读取：${datasource.loadError}`"
          :description="readonly ? '修复前该数据源不可用。' : '修复前该数据源不可用。请重新填写全部字段后保存即可修复（密码也要重填）。'"
        />
      </div>
      <div v-if="reentry" class="ds-alert">
        <el-alert
          type="warning"
          show-icon
          :closable="false"
          title="该数据源的密码需要重新填写"
        />
      </div>

      <section class="ds-section">
        <header class="ds-section__head">
          <h3 class="ds-section__title">基本信息</h3>
          <span class="ds-section__desc">编码和类型保存后不能修改</span>
        </header>
        <div class="ds-grid">
          <el-form-item label="类型">
            <el-select v-model="form.type" :disabled="isEdit || locked" style="width: 100%" @change="onTypeChange">
              <el-option v-for="c in connectors" :key="c.type" :label="c.displayName" :value="c.type" />
            </el-select>
          </el-form-item>
          <el-form-item label="编码" required>
            <el-input v-model="form.code" :disabled="isEdit || locked" class="hub-mono" />
            <div class="hint">工具调用时用它指定目标</div>
          </el-form-item>
          <el-form-item label="名称" required>
            <el-input v-model="form.name" />
          </el-form-item>
          <el-form-item label="环境" required>
            <!-- 四个环境并排，选中生产时红框红底 -->
            <div class="env-picker" role="radiogroup" aria-label="环境">
              <button
                v-for="(o, i) in ENV_OPTIONS"
                :key="o.value"
                type="button"
                role="radio"
                class="env-option"
                :class="{ 'is-active': form.env === o.value, 'is-prod': form.env === o.value && o.value === 'prod' }"
                :style="{ '--hub-env-color': envColorVar(o.value) }"
                :aria-checked="form.env === o.value"
                :tabindex="envTabStop === o.value ? 0 : -1"
                :disabled="locked"
                @click="form.env = o.value"
                @keydown="onEnvKey($event, i)"
              >
                <i class="env-option__dot" aria-hidden="true" />{{ o.label }}
              </button>
            </div>
          </el-form-item>
          <el-form-item label="备注" class="is-wide">
            <el-input v-model="form.remark" type="textarea" :rows="2" />
          </el-form-item>
        </div>
      </section>

      <template v-if="connector">
        <!-- 切换编辑对象时重建输入框，避免沿用上次的密码明文显示状态。 -->
        <section :key="datasource?.id" class="ds-section">
          <header class="ds-section__head">
            <h3 class="ds-section__title">连接</h3>
            <span v-if="reentryHint" class="ds-section__desc">{{ reentryHint }}</span>
          </header>
          <!-- 连接器级提示，文案由连接器提供 -->
          <div v-if="connector.notice" class="ds-alert">
            <el-alert
              type="warning"
              show-icon
              :closable="false"
              :title="connector.notice"
            />
          </div>
          <div v-for="row in fieldRows" :key="connector.type + row[0].key" :class="{ 'field-row': row.length > 1 }">
            <DynamicField
              v-for="f in row"
              :key="connector.type + f.key"
              v-model="form.values[f.key]"
              :class="row.length > 1 && (f.key === 'port' ? 'field-row__port' : 'field-row__main')"
              :field="f"
              :required="fieldRequired(f)"
              :secret-kept="savedSecret(f) && !endpointDirty"
              :secret-reset="savedSecret(f) && endpointDirty"
              :can-clear="!readonly && canClearSecret(f, datasource)"
              :clear-secret="form.clearSecrets.includes(f.key)"
              @update:clear-secret="setClearSecret(f.key, $event)"
            />
          </div>
        </section>

        <section class="ds-section">
          <header class="ds-section__head">
            <h3 class="ds-section__title">护栏</h3>
            <span class="ds-section__desc">留空使用平台默认值</span>
          </header>
          <GuardOverridesForm
            :guard="form.guard"
            :keys="connector.guardOverrideKeys"
            :defaults="guardDefaults"
            :tool-group="connector.toolGroup"
            :env="form.env"
          />
        </section>
      </template>
    </el-form>

    <div v-if="errorText || testError" class="ds-alert">
      <el-alert type="error" show-icon :closable="false" :title="errorText || testError">
        <el-button v-if="conflict" size="small" @click="onRefresh">刷新</el-button>
      </el-alert>
    </div>
    <!-- 测试连接结果：整行的绿色或红色提示条；有提醒时再加一条琥珀色的。与上面的提示条同一套样式 -->
    <div v-if="testResult" class="ds-alert test-banner" :class="testResult.ok ? 'is-ok' : 'is-error'">
      <el-alert
        :type="testResult.ok ? 'success' : 'error'"
        show-icon
        :closable="false"
        :title="testResult.ok ? `连接成功（${testResult.elapsedMs} ms）` : testResult.message"
      />
    </div>
    <div v-if="testResult && testWarnings.length" class="ds-alert test-banner is-warn">
      <el-alert type="warning" show-icon :closable="false">
        <ul class="test-banner__list">
          <li v-for="(w, i) in testWarnings" :key="i">{{ w }}</li>
        </ul>
      </el-alert>
    </div>

    <template #footer>
      <div class="ds-dialog__footer">
        <span v-if="lastChange" class="ds-dialog__meta">{{ lastChange }}</span>
        <span v-if="readonly" class="ds-dialog__buttons">
          <el-button @click="emit('update:modelValue', false)">关闭</el-button>
        </span>
        <span v-else class="ds-dialog__buttons">
          <el-button :loading="!!testing" :aria-busy="!!testing" :disabled="locked" @click="onTest">测试连接</el-button>
          <el-button type="primary" :loading="saving" :aria-busy="saving" :disabled="!!testing || !session" @click="onSave">保存</el-button>
        </span>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
/* 表单和下面的提示条之间留出间距 */
.ds-form {
  margin-bottom: 16px;
}
/* 分区：标题旁一句说明，区与区之间一条分隔线 */
.ds-section + .ds-section {
  margin-top: 4px;
  padding-top: 16px;
  border-top: 1px solid var(--hub-line);
}
.ds-section__head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 10px;
  margin-bottom: 12px;
}
.ds-section__title {
  margin: 0;
  font-size: 14px;
  font-weight: 500;
  color: var(--hub-ink);
}
.ds-section__desc {
  font-size: 12px;
  color: var(--hub-muted);
}
/* 基本信息两列排布，备注占满一行；很窄时改成一列 */
.ds-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  column-gap: 16px;
}
.ds-grid > .is-wide {
  grid-column: 1 / -1;
}
@media (max-width: 639.98px) {
  .ds-grid {
    grid-template-columns: 1fr;
  }
}
.ds-form :deep(.el-form-item__label) {
  margin-bottom: 4px;
  line-height: 20px;
  font-size: 13px;
  color: var(--hub-ink);
}
/* 提示写在字段下方 */
.hint {
  width: 100%;
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--hub-muted);
}
.hub-mono :deep(.el-input__inner) {
  font-family: var(--hub-font-mono);
}
/* 主机和端口同一行，端口固定宽度 */
.field-row {
  display: flex;
  gap: 12px;
}
.field-row > .field-row__main {
  flex: 1 1 auto;
  min-width: 0;
}
.field-row > .field-row__port {
  flex: 0 0 120px;
}
/* 环境：四个并排的选项 */
.env-picker {
  display: flex;
  gap: 6px;
  width: 100%;
}
.env-option {
  flex: 1 1 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-width: 0;
  height: 32px;
  padding: 0 6px;
  border: 1px solid var(--hub-line);
  border-radius: 6px;
  background: var(--hub-surface);
  color: var(--hub-ink);
  font: inherit;
  font-size: 13px;
  white-space: nowrap;
  cursor: pointer;
}
.env-option:hover {
  background: var(--hub-hover);
}
.env-option:focus-visible {
  outline: 2px solid var(--hub-accent);
  outline-offset: 1px;
}
.env-option__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--hub-env-color);
}
.env-option.is-active {
  border-color: var(--hub-env-color);
  background: color-mix(in srgb, var(--hub-env-color) 10%, var(--hub-surface));
  color: var(--hub-env-color);
  font-weight: 500;
}
/* 选中生产：红框红底 */
.env-option.is-prod {
  border-color: var(--hub-env-prod);
  box-shadow: inset 0 0 0 1px var(--hub-env-prod);
  background: var(--hub-prod-row);
  color: var(--hub-env-prod);
}
/* 提示条（配置损坏、重填密码、连接器提示、错误和测试结果）的颜色和边框是 theme.css 里的全局样式，这里只管间距。
   el-alert 的根元素套在 transition 里，接不到 class，所以在外面包一层 div.ds-alert */
.ds-alert {
  margin-bottom: 12px;
}
.test-banner__list {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
}
/* 底部：左侧上次修改，右侧按钮；放不下时上下排 */
.ds-dialog__footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
}
.ds-dialog__meta {
  font-size: 12px;
  color: var(--hub-muted);
}
.ds-dialog__buttons {
  display: flex;
  gap: 8px;
  margin-left: auto;
}
.ds-dialog__buttons > .el-button + .el-button {
  margin-left: 0;
}
</style>
