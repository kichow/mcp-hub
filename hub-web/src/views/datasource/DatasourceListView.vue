<script setup lang="ts">
import { computed, getCurrentScope, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listConnectors, listDatasources, setDatasourceEnabled, testDatasource } from '../../api/admin'
import type { ConnectorView, DatasourceView } from '../../api/types'
import EnvBadge from '../../components/EnvBadge.vue'
import StatusDot from '../../components/StatusDot.vue'
import TypeIcon from '../../components/TypeIcon.vue'
import IconDatasource from '../../components/icons/IconDatasource.vue'
import { account } from '../../session'
import { useViewport } from '../../composables/useViewport'
import { ENV_OPTIONS, envColorVar } from '../../utils/env'
import { conflictKind, notifyError } from '../../utils/errors'
import DatasourceDialog from './DatasourceDialog.vue'
import DatasourceRowActions from './DatasourceRowActions.vue'

const connectors = ref<ConnectorView[]>([])
const loadingConnectors = ref(false)
const connectorsReady = computed(() => connectors.value.length > 0)
const rows = ref<DatasourceView[]>([])
const loading = ref(false)
// 至少成功加载过一次：之前不显示空状态，避免先闪一下「登记第一个数据源」
const loaded = ref(false)
// 当前列表是不是带筛选条件查出来的：空列表时区分「还没有数据源」和「没有符合条件的」
const filtered = ref(false)
// 最近一次加载失败：空列表时提示失败并给出重试，不能让人误以为没有数据源
const failed = ref(false)
const filter = ref({ type: '', env: '', q: '' })
const dialogOpen = ref(false)
const editing = ref<DatasourceView | null>(null)
// 对话框是否只读查看（成员点「查看」）
const viewing = ref(false)
// 各行可并行测试，旧版本的响应不能覆盖新配置的测试状态。
const testing = ref(new Map<number, number>())
const isTesting = (row: DatasourceView) => testing.value.get(row.id) === row.version
const toggling = ref(new Set<number>())

// 数据源的新增、测试、编辑、启停只给管理员
const isAdmin = computed(() => account.me?.role === 'ADMIN')
// 成员只能查看数据源详情；账号还没加载出来时两种操作都不显示
const isMember = computed(() => account.me != null && account.me.role !== 'ADMIN')

// < 640 px 时表格改成行卡片
const { compact } = useViewport()

const connectorOf = (type: string) => connectors.value.find((c) => c.type === type)
const typeName = (type: string) => connectorOf(type)?.displayName ?? type
const toolGroup = (type: string) => connectorOf(type)?.toolGroup ?? ''
const supportedTypes = computed(() => connectors.value.map(c => c.displayName).join('、'))

// 页头概况：「共 5 个，2 个在生产环境」；带筛选时说明是筛选结果
const summary = computed(() => {
  if (!loaded.value) return ''
  const total = rows.value.length
  const prod = rows.value.filter((r) => r.env === 'prod').length
  if (filtered.value) return `筛选出 ${total} 个，${prod} 个在生产环境`
  if (total === 0) return '还没有登记数据源'
  return `共 ${total} 个，${prod} 个在生产环境`
})

// 没有任何数据源时显示引导，而不是空表格
const firstRun = computed(() => loaded.value && !failed.value && !filtered.value && rows.value.length === 0)

// 列表为空时的说明：加载失败、首次加载中、带筛选没有结果；不带筛选的空列表由上面的引导负责
const emptyText = computed(() => {
  if (failed.value) return '数据源列表加载失败'
  if (!loaded.value) return '正在加载…'
  return filtered.value ? '没有符合条件的数据源' : ''
})

// 行左侧的环境色条和生产行底色
const rowStyle = ({ row }: { row: DatasourceView }) => ({ '--hub-env-color': envColorVar(row.env) })
const rowClass = ({ row }: { row: DatasourceView }) => (row.env === 'prod' ? 'is-prod' : '')

// 请求序号：只采用最新一次请求的结果，忽略过期响应
const scope = getCurrentScope()
let seq = 0

async function load() {
  if (!scope?.active) return
  const mine = ++seq
  const current = () => scope.active && mine === seq
  loading.value = true
  try {
    const f: { type?: string; env?: string; q?: string } = {}
    if (filter.value.type) f.type = filter.value.type
    if (filter.value.env) f.env = filter.value.env
    if (filter.value.q.trim()) f.q = filter.value.q.trim()
    const list = await listDatasources(f)
    if (!current()) return
    rows.value = list
    filtered.value = Object.keys(f).length > 0
    loaded.value = true
    failed.value = false
  } catch (e) {
    if (!current()) return
    failed.value = true
    notifyError(e)
  } finally {
    if (current()) loading.value = false
  }
}

async function loadConnectors() {
  if (loadingConnectors.value) return
  loadingConnectors.value = true
  try {
    const list = await listConnectors()
    if (scope?.active) connectors.value = list
  } catch (e) {
    if (scope?.active) notifyError(e)
  } finally {
    loadingConnectors.value = false
  }
}

onMounted(async () => {
  // 连接器和列表都回来之前一直显示加载状态
  loading.value = true
  await loadConnectors()
  await load()
})

function openCreate() {
  editing.value = null
  viewing.value = false
  dialogOpen.value = true
}
function openEdit(row: DatasourceView) {
  editing.value = row
  viewing.value = false
  dialogOpen.value = true
}
function openView(row: DatasourceView) {
  editing.value = row
  viewing.value = true
  dialogOpen.value = true
}

async function onToggle(row: DatasourceView) {
  const { id, enabled, version } = row
  if (toggling.value.has(id) || loading.value) return
  const opened = seq
  toggling.value.add(id)
  try {
    if (enabled) {
      try {
        await ElMessageBox.confirm(
          `确定停用「${row.name}」吗？停用后客户端几秒内无法再访问该数据源。`,
          '停用数据源',
          { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' },
        )
      } catch {
        return
      }
    }
    // 离开页面、列表刷新或切换身份后，旧确认不能作用于新数据。
    if (!scope?.active || !isAdmin.value || opened !== seq ||
      !rows.value.some((r) => r.id === id && r.version === version && r.enabled === enabled)) return
    await setDatasourceEnabled(id, !enabled, version)
    await load()
  } catch (e) {
    if (!scope?.active) return
    notifyError(e)
    if (conflictKind(e) === 'version') await load()
  } finally {
    toggling.value.delete(id)
  }
}

// 列表里的测试连接：密文留空，由后端按数据源 id 使用已保存的值；有提醒（如账号有写权限）时一并提示
async function onTest(row: DatasourceView) {
  if (isTesting(row)) return
  testing.value.set(row.id, row.version)
  const current = () => scope?.active && isTesting(row) && rows.value.some((r) => r.id === row.id && r.version === row.version)
  try {
    const r = await testDatasource({
      id: row.id, type: row.type, env: row.env, config: row.config, secrets: {}, guard: row.guard,
    })
    if (!current()) return
    const warnings = r.warnings ?? []
    const success = `${row.code} 连接成功（${r.elapsedMs} ms）`
    if (!r.ok) ElMessage.error(`${row.code}：${r.message}`)
    else if (warnings.length) ElMessage.warning(`${success}，但${warnings.join('；')}`)
    else ElMessage.success(success)
  } catch (e) {
    if (current()) notifyError(e)
  } finally {
    if (isTesting(row)) testing.value.delete(row.id)
  }
}
</script>

<template>
  <div class="ds-page">
    <div class="hub-page-header">
      <div class="hub-page-header__main">
        <h1 class="hub-page-header__title">数据源</h1>
        <p class="hub-page-header__summary">{{ summary }}</p>
      </div>
      <div v-if="isAdmin" class="hub-page-header__actions">
        <el-button type="primary" :disabled="!connectorsReady" @click="openCreate">+ 新增数据源</el-button>
      </div>
    </div>

    <el-alert v-if="!connectorsReady && !loadingConnectors" type="warning" :closable="false" title="未加载到可用的连接器">
      <el-button size="small" @click="loadConnectors">重试</el-button>
    </el-alert>

    <div class="hub-filter-bar">
      <el-select v-model="filter.type" placeholder="全部类型" clearable style="width: 140px" @change="load">
        <el-option v-for="c in connectors" :key="c.type" :label="c.displayName" :value="c.type" />
      </el-select>
      <el-select v-model="filter.env" placeholder="全部环境" clearable style="width: 120px" @change="load">
        <el-option v-for="o in ENV_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
      </el-select>
      <el-input
        v-model="filter.q"
        class="hub-filter-bar__grow"
        placeholder="按编码或名称搜索"
        clearable
        @keyup.enter="load"
        @clear="load"
      />
      <el-button @click="load">查询</el-button>
    </div>

    <!-- 还没有任何数据源：引导登记第一个 -->
    <div v-if="firstRun" class="hub-panel ds-empty">
      <IconDatasource class="ds-empty__icon" />
      <h2 class="ds-empty__title">{{ isAdmin ? '登记第一个数据源' : '还没有数据源' }}</h2>
      <p v-if="isAdmin" class="ds-empty__desc">
        登记后给账号或令牌授权，AI 客户端就能通过 /mcp 查询{{ supportedTypes || '已授权的数据源' }}。
      </p>
      <el-button v-if="isAdmin" type="primary" :disabled="!connectorsReady" @click="openCreate">新增数据源</el-button>
    </div>

    <template v-else>
      <!-- 窄屏：每条一张行卡片，操作按钮始终露出 -->
      <div v-if="compact" v-loading="loading" class="ds-cards">
        <article
          v-for="row in rows"
          :key="row.id"
          class="ds-card"
          :class="{ 'is-prod': row.env === 'prod' }"
          :style="{ '--hub-env-color': envColorVar(row.env) }"
        >
          <div class="ds-card__head">
            <div class="ds-ident">
              <span class="hub-mono ds-code">{{ row.code }}</span>
              <span class="ds-name">{{ row.name }}</span>
            </div>
            <EnvBadge :env="row.env" />
          </div>
          <div class="ds-card__meta">
            <span class="ds-type"><TypeIcon :tool-group="toolGroup(row.type)" />{{ typeName(row.type) }}</span>
            <span class="ds-status">
              <StatusDot v-if="row.loadError" tone="danger" label="配置损坏" />
              <StatusDot v-else-if="row.needsSecretReentry" tone="warn" label="需重填密码" />
              <StatusDot v-else :tone="row.enabled ? 'ok' : 'off'" :label="row.enabled ? '已启用' : '已停用'" />
              <span v-if="!row.loadError && row.needsSecretReentry && !row.enabled" class="ds-status__extra">已停用</span>
            </span>
          </div>
          <p v-if="row.loadError" class="ds-card__error">{{ row.loadError }}</p>
          <DatasourceRowActions v-if="isAdmin || isMember" :row="row" :admin="isAdmin" :ready="connectorsReady"
            :testing="isTesting(row)" :toggling="toggling.has(row.id)"
            @test="onTest" @edit="openEdit" @view="openView" @toggle="onToggle" />
        </article>
        <p v-if="rows.length === 0 && emptyText" class="ds-cards__empty">
          {{ emptyText }}
          <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
        </p>
      </div>

      <div v-else class="hub-panel">
        <el-table
          v-loading="loading"
          class="ds-table"
          :data="rows"
          row-key="id"
          :row-style="rowStyle"
          :row-class-name="rowClass"
        >
          <template #empty>
            <span class="ds-table__empty">
              {{ emptyText }}
              <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
            </span>
          </template>
          <el-table-column label="数据源" min-width="180">
            <template #default="{ row }">
              <div class="ds-ident">
                <span class="hub-mono ds-code">{{ row.code }}</span>
                <span class="ds-name">{{ row.name }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="类型" min-width="110">
            <template #default="{ row }">
              <span class="ds-type"><TypeIcon :tool-group="toolGroup(row.type)" />{{ typeName(row.type) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="环境" width="80">
            <template #default="{ row }"><EnvBadge :env="row.env" /></template>
          </el-table-column>
          <el-table-column label="状态" min-width="120">
            <template #default="{ row }">
              <!-- 配置读不出来的行不可用，不显示启用状态，悬停看原因 -->
              <el-tooltip v-if="row.loadError" :content="row.loadError" placement="top">
                <span class="ds-status" tabindex="0"><StatusDot tone="danger" label="配置损坏" /></span>
              </el-tooltip>
              <span v-else class="ds-status">
                <StatusDot v-if="row.needsSecretReentry" tone="warn" label="需重填密码" />
                <StatusDot v-else :tone="row.enabled ? 'ok' : 'off'" :label="row.enabled ? '已启用' : '已停用'" />
                <span v-if="row.needsSecretReentry && !row.enabled" class="ds-status__extra">已停用</span>
              </span>
            </template>
          </el-table-column>
          <el-table-column v-if="isAdmin || isMember" label="操作" :width="isAdmin ? 150 : 80" fixed="right">
            <template #default="{ row }">
              <DatasourceRowActions :row="row" :admin="isAdmin" :ready="connectorsReady"
                :testing="isTesting(row)" :toggling="toggling.has(row.id)"
                @test="onTest" @edit="openEdit" @view="openView" @toggle="onToggle" />
            </template>
          </el-table-column>
        </el-table>
      </div>

      <!-- 环境图例 -->
      <div class="env-legend">
        <span
          v-for="o in ENV_OPTIONS"
          :key="o.value"
          class="env-legend__item"
          :style="{ '--hub-env-color': envColorVar(o.value) }"
        ><i class="env-legend__bar" aria-hidden="true" />{{ o.label }}</span>
      </div>
    </template>

    <DatasourceDialog
      v-model="dialogOpen"
      :datasource="editing"
      :connectors="connectors"
      :readonly="viewing"
      @saved="load"
      @refresh="load"
    />
  </div>
</template>

<style scoped>
/* 数据源列：编码（等宽）在上，名称（次要文字）在下 */
.ds-ident {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 20px;
}
.ds-code {
  font-size: 13px;
  color: var(--hub-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ds-name {
  font-size: 12.5px;
  color: var(--hub-row-muted, var(--hub-muted));
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ds-type {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.ds-status {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px 8px;
}
.ds-status__extra {
  font-size: 12px;
  color: var(--hub-row-muted, var(--hub-muted));
}

/* 表格：行左侧 3 px 环境色条，生产行铺淡红底 */
.ds-table :deep(.el-table__body tr > td:first-child) {
  box-shadow: inset 3px 0 var(--hub-env-color);
}
.ds-table :deep(.el-table__body tr.is-prod) {
  --el-table-tr-bg-color: var(--hub-prod-row);
  --el-table-row-hover-bg-color: color-mix(in srgb, var(--hub-env-prod) 8%, var(--hub-prod-row));
}

/* 行操作的样式在 theme.css；生产行换成对比度更高的两个颜色 */
.ds-table :deep(tr.is-prod) .row-actions,
.ds-card.is-prod .row-actions {
  --row-accent: var(--hub-prod-row-accent);
  --row-muted: var(--hub-prod-row-muted);
}

/* 行卡片 */
.ds-cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 60px;
}
.ds-card {
  padding: 10px 12px 8px 14px;
  border: 1px solid var(--hub-line);
  border-radius: 8px;
  background: var(--hub-surface);
  box-shadow: inset 3px 0 var(--hub-env-color);
}
.ds-card.is-prod {
  background: var(--hub-prod-row);
}
.ds-card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}
.ds-card__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 16px;
  margin-top: 6px;
  font-size: 13px;
}
.ds-card__error {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--hub-row-muted, var(--hub-muted));
  overflow-wrap: anywhere;
}
.ds-card .row-actions {
  justify-content: flex-end;
  margin-top: 6px;
}
.ds-cards__empty {
  margin: 0;
  padding: 20px 0;
  text-align: center;
  font-size: 13px;
  color: var(--hub-muted);
}
/* 生产行淡红底上的次要文字（名称、「已停用」、配置损坏原因）统一换成对比度更高的颜色；StatusDot 也读这个变量 */
.ds-table :deep(tr.is-prod),
.ds-card.is-prod {
  --hub-row-muted: var(--hub-prod-row-muted);
}
.ds-table__empty {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

/* 环境图例 */
.env-legend {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin-top: 10px;
  font-size: 12px;
  color: var(--hub-muted);
}
.env-legend__item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.env-legend__bar {
  width: 3px;
  height: 12px;
  border-radius: 1px;
  background: var(--hub-env-color);
}

/* 空状态 */
.ds-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 48px 24px;
  text-align: center;
}
.ds-empty__icon {
  font-size: 36px;
  color: var(--hub-muted);
}
.ds-empty__title {
  margin: 12px 0 6px;
  font-size: 16px;
  font-weight: 500;
  color: var(--hub-ink);
}
.ds-empty__desc {
  max-width: 420px;
  margin: 0 0 16px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--hub-muted);
}
</style>
