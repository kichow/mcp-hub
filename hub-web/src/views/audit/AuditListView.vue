<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getAuditSummary, listDatasources, listTokens, listTools, searchAudit } from '../../api/admin'
import type { AuditSummary, AuditView, DatasourceView, TokenRow } from '../../api/types'
import { useViewport } from '../../composables/useViewport'
import { envLabel } from '../../utils/env'
import { notifyError } from '../../utils/errors'
import { formatTime } from '../../utils/time'
import AuditDetailDrawer from './AuditDetailDrawer.vue'
import OutcomeTag from './OutcomeTag.vue'
import WriteTag from './WriteTag.vue'
import type { AuditQuery } from '../../api/admin'
import { buildAuditQuery, isWriteRow, OUTCOME_LABELS, startOfUtcDay, timeWindow, type AuditFilters } from './query'

const HOUR = 3600 * 1000
const REQUEST_ID = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i

const lastRange = (ms: number): [Date, Date] => {
  const now = new Date()
  return [new Date(now.getTime() - ms), now]
}
// 快捷项点击时记下跨度，随后的选择事件据此判断是预设还是手选
let pendingPreset: number | null = null
const preset = (ms: number) => () => {
  pendingPreset = ms
  return lastRange(ms)
}
// 相对时间预设：宽屏是范围选择器的快捷项，窄屏是单独的下拉框
const PRESETS = [
  { label: '最近 1 小时', ms: HOUR },
  { label: '最近 24 小时', ms: 24 * HOUR },
  { label: '最近 7 天', ms: 7 * 24 * HOUR },
]
const shortcuts = PRESETS.map((p) => ({ text: p.label, value: preset(p.ms) }))

const newFilters = (): AuditFilters => ({
  range: lastRange(24 * HOUR), requestId: '', tokenId: null, datasourceCode: '', tool: '', outcome: '', writeOnly: false,
})

const filters = reactive<AuditFilters>(newFilters())
// 相对时间跨度（毫秒）：非空时每次查询都按当前时间重新计算范围；手选日期后为 null
const presetSpan = ref<number | null>(24 * HOUR)
const page = ref(1)
const size = ref(50)
const total = ref(0)
const rows = ref<AuditView[]>([])
const loading = ref(false)
// 最近一次查询失败：空列表时提示失败并给出重试，不能让人误以为没有记录
const failed = ref(false)
const tokens = ref<TokenRow[]>([])
const datasources = ref<DatasourceView[]>([])
// 工具筛选的选项，取自服务端已注册的工具
const tools = ref<string[]>([])
const drawerOpen = ref(false)
const selected = ref<AuditView | null>(null)
// 页头「今天」概况；未加载或加载失败时为 null，不显示这一行
const summary = ref<AuditSummary | null>(null)
// 宽度 < 640 时表格改成行卡片
const { compact } = useViewport()

// 请求序号：只采用最新一次请求的结果，忽略过期响应
let seq = 0
// 上次点「查询」或「重置」时的全部条件（含时间窗口），翻页和改每页条数沿用，
// 避免时间窗口滑动或改了筛选未点查询就翻页导致结果错位
const snapshot = ref<AuditQuery>({ page: 1, size: 50 })
const emptyText = computed(() => {
  if (failed.value) return '审计记录加载失败'
  return snapshot.value.requestId ? '未找到记录，请检查请求编号和时间范围' : '暂无审计记录'
})

// 记下当前条件：相对预设按当前时刻滑动，选择器同步显示解析后的范围
function takeSnapshot() {
  if (presetSpan.value !== null) filters.range = lastRange(presetSpan.value)
  snapshot.value = buildAuditQuery(filters, 1, size.value, timeWindow(filters.range, presetSpan.value !== null))
}

// 概况的请求序号，与列表分开计数
let summarySeq = 0

// 今天（UTC 0 点到现在）的调用、被拒绝、出错数：只发 from，结束时间由服务端取当前时间。
// 概况只是辅助信息，失败时不弹提示，只隐藏这一行，避免和列表的错误提示重复
async function loadSummary() {
  const mine = ++summarySeq
  try {
    const res = await getAuditSummary({ from: startOfUtcDay(new Date()) })
    if (mine === summarySeq) summary.value = res
  } catch {
    if (mine === summarySeq) summary.value = null
  }
}

async function load() {
  const mine = ++seq
  loading.value = true
  try {
    const res = await searchAudit({ ...snapshot.value, page: page.value, size: size.value })
    if (mine !== seq) return
    // 列表按主键倒序。翻页和调整每页条数时固定首次查询的上界，避免新记录挤动后面的页。
    if (res.page === 1 && res.items.length && snapshot.value.maxId === undefined) {
      snapshot.value.maxId = res.items[0].id
    }
    rows.value = res.items
    total.value = res.total
    failed.value = false
  } catch (e) {
    if (mine !== seq) return
    // 查询失败时不能把上一次的记录显示在新条件下。保留页码，重试仍查原页。
    rows.value = []
    failed.value = true
    notifyError(e)
  } finally {
    if (mine === seq) loading.value = false
  }
}

// 筛选选项只在挂载时加载一次，失败不影响查询
async function loadOptions() {
  const [t, d, n] = await Promise.allSettled([listTokens(), listDatasources(), listTools()])
  if (t.status === 'fulfilled') tokens.value = t.value
  else notifyError(t.reason)
  if (d.status === 'fulfilled') datasources.value = d.value
  else notifyError(d.reason)
  if (n.status === 'fulfilled') tools.value = n.value
  else notifyError(n.reason)
}

onMounted(() => {
  takeSnapshot()
  load()
  loadSummary()
  loadOptions()
})

function onSearch() {
  // 手选范围时开始不能晚于结束：服务端不校验，颠倒的范围只会查出 0 条；不发请求，翻页仍沿用上次的条件
  const r = filters.range
  if (presetSpan.value === null && r && r[0].getTime() > r[1].getTime()) {
    ElMessage.error('开始时间不能晚于结束时间')
    return
  }
  const id = filters.requestId?.trim()
  if (id && !REQUEST_ID.test(id)) {
    ElMessage.error('请输入完整的请求编号（36 位 UUID，含连字符）')
    return
  }
  filters.requestId = id
  page.value = 1
  takeSnapshot()
  load()
  loadSummary()
}

function onRange(value: [Date, Date] | null) {
  filters.range = value
  presetSpan.value = pendingPreset
  pendingPreset = null
}

// 窄屏时范围面板放不下，拆成开始、结束两个单独的选择器，各改范围的一端；手选任一端都按手选范围处理
const rangeEnd = (i: 0 | 1) => computed<Date | null>({
  get: () => filters.range?.[i] ?? null,
  set: (v) => {
    if (!v) return
    const [from, to] = filters.range ?? [v, v]
    // 开始设到结束之后，结束跟着移到开始；结束设到开始之前，开始跟着移到结束
    if (i === 0) onRange([v, v.getTime() > to.getTime() ? v : to])
    else onRange([v.getTime() < from.getTime() ? v : from, v])
  },
})
const startTime = rangeEnd(0)
const endTime = rangeEnd(1)

// 本地日期的零点，选择器的 disabled-date 按天判断
const dayStart = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()

// 结束日期不能早于开始日期，开始日期不能晚于结束日期；同一天内的时分由 set 同步和查询时的校验兜底
function endDisabled(d: Date): boolean {
  const start = filters.range?.[0]
  return start ? d.getTime() < dayStart(start) : false
}
function startDisabled(d: Date): boolean {
  const end = filters.range?.[1]
  return end ? dayStart(d) > dayStart(end) : false
}

// 窄屏的预设下拉框：手选时间后为空，显示「自定义时间」；选中预设后按当前时间重算范围并开始滑动
const presetModel = computed<number | null>({
  get: () => presetSpan.value,
  set: (ms) => {
    if (ms !== null) onRange(preset(ms)())
  },
})

function onReset() {
  Object.assign(filters, newFilters())
  presetSpan.value = 24 * HOUR
  page.value = 1
  takeSnapshot()
  load()
  loadSummary()
}

function onPage(p: number) {
  page.value = p
  load()
}

function onSize(s: number) {
  size.value = s
  page.value = 1
  load()
}

// 「详情」按钮与点击整行（或行卡片）效果相同，供键盘和读屏用户使用
// 列表里的使用者：调用时关联了账号的写上账号；独立令牌不加标注，详情里才写「（独立令牌）」
function userText(row: AuditView): string {
  const name = row.userName ?? '-'
  return row.adminName ? `${name}（账号：${row.adminName}）` : name
}

function onRowClick(row: AuditView) {
  selected.value = row
  drawerOpen.value = true
}
</script>

<template>
  <div class="audit-page">
    <div class="hub-page-header">
      <div class="hub-page-header__main">
        <h1 class="hub-page-header__title">审计</h1>
        <!-- 概况行始终占位，加载前后页面不跳动 -->
        <p class="hub-page-header__summary audit-summary" title="今天按 UTC 0 点起算">
          <template v-if="summary">今天 调用 {{ summary.total }} · 被拒绝 {{ summary.rejected }} · 出错 {{ summary.error }}</template>
        </p>
      </div>
    </div>

    <!-- 只在点「查询」或在编号框回车时查询，下拉框选项不会触发提交 -->
    <form class="hub-filter-bar" @submit.prevent>
      <!-- 窄屏：预设下拉框加开始、结束两个单独的选择器，单个面板约 322 px，放得下 -->
      <template v-if="compact">
        <el-select v-model="presetModel" data-test="preset" aria-label="时间范围" placeholder="自定义时间" class="preset">
          <el-option v-for="p in PRESETS" :key="p.ms" :label="p.label" :value="p.ms" />
        </el-select>
        <el-date-picker
          v-model="startTime"
          type="datetime"
          placeholder="开始时间"
          aria-label="开始时间"
          :clearable="false"
          :disabled-date="startDisabled"
          class="range-end"
        />
        <el-date-picker
          v-model="endTime"
          type="datetime"
          placeholder="结束时间"
          aria-label="结束时间"
          :clearable="false"
          :disabled-date="endDisabled"
          class="range-end"
        />
      </template>
      <el-date-picker
        v-else
        :model-value="filters.range"
        type="datetimerange"
        range-separator="至"
        start-placeholder="开始时间"
        end-placeholder="结束时间"
        :shortcuts="shortcuts"
        :clearable="false"
        class="range"
        @update:model-value="onRange"
      />
      <el-select v-model="filters.tokenId" data-test="token" aria-label="使用者" clearable filterable placeholder="全部使用者" class="w">
        <el-option
          v-for="t in tokens"
          :key="t.id"
          :label="`${t.userName}（${t.tokenPrefix}）`"
          :value="t.id"
        />
      </el-select>
      <el-select v-model="filters.datasourceCode" data-test="datasource" aria-label="数据源" clearable filterable placeholder="全部数据源" class="w">
        <el-option v-for="d in datasources" :key="d.code" :label="d.code" :value="d.code" />
      </el-select>
      <el-select v-model="filters.tool" data-test="tool" aria-label="工具" clearable placeholder="全部工具" class="tool-filter">
        <el-option v-for="t in tools" :key="t" :label="t" :value="t" />
      </el-select>
      <el-select v-model="filters.outcome" data-test="outcome" aria-label="结果" clearable placeholder="全部结果" class="w-sm">
        <el-option v-for="(label, key) in OUTCOME_LABELS" :key="key" :label="label" :value="key" />
      </el-select>
      <el-input
        v-model="filters.requestId"
        aria-label="请求编号"
        placeholder="完整请求编号"
        :spellcheck="false"
        clearable
        class="request-id"
        @keydown.enter.prevent="onSearch"
      />
      <el-checkbox v-model="filters.writeOnly" data-test="write-only">只看写操作</el-checkbox>
      <div class="actions">
        <el-button type="primary" @click="onSearch">查询</el-button>
        <el-button @click="onReset">重置</el-button>
      </div>
    </form>

    <div v-loading="loading" class="hub-panel">
      <!-- 窄屏：每条记录一张行卡片，点卡片或「详情」打开抽屉；键盘用户用「详情」按钮，与表格一致 -->
      <template v-if="compact">
        <ul v-if="rows.length" class="audit-cards">
          <li
            v-for="row in rows"
            :key="row.id"
            class="audit-card"
            @click="onRowClick(row)"
          >
            <div class="audit-card__head">
              <span class="time">{{ formatTime(row.createdAt) }}</span>
              <span class="tags"><WriteTag v-if="isWriteRow(row)" /><OutcomeTag :outcome="row.outcome" /></span>
            </div>
            <div class="stmt-cell ellipsis hub-mono" :title="row.statement ?? ''">{{ row.statement ?? '-' }}</div>
            <div class="call-meta">{{ userText(row) }} · {{ row.tool }}</div>
            <div class="audit-card__foot">
              <span class="audit-card__info">
                <template v-if="row.datasourceCode">
                  <span class="ds-code hub-mono" :class="{ 'is-prod': row.env === 'prod' }">{{ row.datasourceCode }}</span>
                  <span class="ds-env" :class="{ 'is-prod': row.env === 'prod' }">{{ row.env ? envLabel(row.env) : '-' }}</span>
                  ·
                </template>
                {{ row.durationMs === null ? '-' : `${row.durationMs} ms` }}
              </span>
              <el-button link type="primary" @click.stop="onRowClick(row)">详情</el-button>
            </div>
          </li>
        </ul>
        <div v-else class="audit-empty">
          {{ emptyText }}
          <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
        </div>
      </template>

      <el-table v-else :data="rows" row-key="id" class="clickable" @row-click="onRowClick">
        <template #empty>
          <span class="audit-table__empty">
            {{ emptyText }}
            <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
          </span>
        </template>
        <el-table-column label="时间" width="164">
          <template #default="{ row }"><span class="time">{{ formatTime(row.createdAt) }}</span></template>
        </el-table-column>
        <!-- 调用：语句（等宽）在上，使用者 · 工具在下 -->
        <el-table-column label="调用" min-width="186">
          <template #default="{ row }">
            <div class="stmt-cell ellipsis hub-mono" :title="row.statement ?? ''">{{ row.statement ?? '-' }}</div>
            <div class="call-meta ellipsis">{{ userText(row) }} · {{ row.tool }}</div>
          </template>
        </el-table-column>
        <el-table-column label="数据源" width="136">
          <template #default="{ row }">
            <template v-if="row.datasourceCode">
              <div class="ds-code hub-mono ellipsis" :class="{ 'is-prod': row.env === 'prod' }" :title="row.datasourceCode">{{ row.datasourceCode }}</div>
              <div class="ds-env" :class="{ 'is-prod': row.env === 'prod' }">{{ row.env ? envLabel(row.env) : '-' }}</div>
            </template>
            <template v-else>-</template>
          </template>
        </el-table-column>
        <!-- 单位放进单元格，表头不会因为过长折成两行 -->
        <el-table-column label="耗时" width="84">
          <template #default="{ row }">{{ row.durationMs === null ? '-' : `${row.durationMs} ms` }}</template>
        </el-table-column>
        <el-table-column label="结果" width="160" fixed="right">
          <template #default="{ row }">
            <div class="outcome-cell">
              <WriteTag v-if="isWriteRow(row)" class="write-tag" />
              <OutcomeTag :outcome="row.outcome" />
              <span v-if="row.outcome === 'REJECTED' && row.rule" class="rule" :title="row.rule">{{ row.rule }}</span>
            </div>
          </template>
        </el-table-column>
        <!-- 表头只给读屏用：给键盘和读屏用户的「详情」入口，效果与点整行相同 -->
        <el-table-column width="60" fixed="right" align="center">
          <template #header><span class="sr-only">操作</span></template>
          <template #default="{ row }">
            <el-button link type="primary" @click.stop="onRowClick(row)">详情</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div v-if="!failed" class="pager">
      <el-pagination
        :disabled="loading"
        :current-page="page"
        :page-size="size"
        :page-sizes="[20, 50, 100, 200]"
        :pager-count="compact ? 5 : 7"
        :total="total"
        :layout="compact ? 'total, prev, pager, next' : 'total, sizes, prev, pager, next'"
        @current-change="onPage"
        @size-change="onSize"
      />
    </div>

    <AuditDetailDrawer v-model="drawerOpen" :row="selected" />
  </div>
</template>

<style scoped>
/* 日期选择器的根元素不带本组件的作用域属性，要用 :deep */
.hub-filter-bar :deep(.range) {
  /* 两端都要放得下「年-月-日 时:分:秒」，窄了秒数会被截断 */
  flex: 0 1 400px;
}
.hub-filter-bar .w {
  width: 140px;
}
.hub-filter-bar .tool-filter {
  width: 204px;
  flex-basis: 204px;
}
.hub-filter-bar .w-sm {
  width: 112px;
}
.hub-filter-bar .request-id {
  flex: 1 1 280px;
  max-width: 360px;
  min-width: 0;
}
.request-id :deep(input:not(:placeholder-shown)) {
  font-family: var(--hub-font-mono);
  font-size: 12px;
}
/* 概况行留出一行的高度，加载前后页面不跳动 */
.audit-summary {
  min-height: 18px;
}
/* 窄屏：预设独占一行；开始、结束至少 200 px，日期和时间能看全，600 宽时并排，更窄时各占一行 */
.hub-filter-bar .preset {
  flex: 1 1 100%;
}
.hub-filter-bar :deep(.range-end) {
  flex: 1 1 200px;
  width: auto;
}
.hub-filter-bar .actions {
  display: flex;
  gap: 0;
}
.clickable :deep(tbody tr) {
  cursor: pointer;
}
.time {
  color: var(--hub-muted);
  font-size: 13px;
  white-space: nowrap;
}
/* 单行截断，悬停通过 title 查看完整内容 */
.ellipsis {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.stmt-cell {
  font-size: 13px;
  color: var(--hub-ink);
}
.call-meta {
  margin-top: 2px;
  font-size: 12px;
  color: var(--hub-muted);
}
/* 数据源：编码等宽；生产数据源编码和环境文字用生产红 */
.ds-code {
  font-size: 13px;
}
.ds-env {
  margin-top: 2px;
  font-size: 12px;
  color: var(--hub-muted);
}
.ds-code.is-prod,
.ds-env.is-prod {
  color: var(--hub-env-prod);
  font-weight: 500;
}
/* 结果列定宽：标签不收缩，规则编码过长时截断，悬停查看 */
.outcome-cell {
  display: flex;
  align-items: center;
  min-width: 0;
}
.write-tag {
  margin-right: 4px;
}
.tags {
  display: inline-flex;
  gap: 4px;
}
.rule {
  margin-left: 6px;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  color: var(--hub-muted);
  font-size: 12px;
}
/* 行卡片 */
.audit-cards {
  margin: 0;
  padding: 0;
  list-style: none;
}
.audit-card {
  padding: 10px 12px;
  border-bottom: 1px solid var(--hub-line);
  cursor: pointer;
}
.audit-card:last-child {
  border-bottom: none;
}
.audit-card:hover {
  background: var(--hub-hover);
}
.audit-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}
.audit-card__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 4px;
}
.audit-card__info {
  min-width: 0;
  font-size: 12px;
  color: var(--hub-muted);
}
.audit-card__info .ds-env {
  margin: 0 0 0 4px;
}
.audit-table__empty {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.audit-empty {
  padding: 32px 12px;
  text-align: center;
  color: var(--hub-muted);
  font-size: 13px;
}
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 16px;
}
</style>
