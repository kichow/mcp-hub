<script setup lang="ts">
import { computed, getCurrentScope, inject, onMounted, onScopeDispose, ref, watch } from 'vue'
import { matchedRouteKey, onBeforeRouteLeave } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { listTokens, setTokenEnabled } from '../../api/admin'
import type { CreatedToken, TokenRow } from '../../api/types'
import { notifyError } from '../../utils/errors'
import { formatTime } from '../../utils/time'
import StatusDot from '../../components/StatusDot.vue'
import IconMore from '../../components/icons/IconMore.vue'
import { useViewport } from '../../composables/useViewport'
import PermissionDrawer from '../../components/PermissionDrawer.vue'
import { account } from '../../session'
import IssuedTokenDialog from './IssuedTokenDialog.vue'
import TokenDialog from './TokenDialog.vue'
import TokenLinkDialog from './TokenLinkDialog.vue'

const rows = ref<TokenRow[]>([])
const loading = ref(false)
// 首次加载成功后才显示页头概况，避免先闪一下「共 0 个」
const loaded = ref(false)
// 最近一次加载失败：空列表时提示失败并给出重试，不能让人误以为没有令牌
const failed = ref(false)
// 宽度 < 640 时表格改成行卡片
const { compact } = useViewport()
const dialogOpen = ref(false)
const editing = ref<TokenRow | null>(null)
const permissionsOpen = ref(false)
const permissionsFor = ref<TokenRow | null>(null)
const linkOpen = ref(false)
const linkFor = ref<TokenRow | null>(null)
// 成员看不到「授权」和「关联账号」：权限只有管理员能配
const isAdmin = computed(() => account.me?.role === 'ADMIN')
// 关联了账号的令牌按账号的权限执行，没有自己的授权可配
const canGrant = (row: TokenRow) => isAdmin.value && row.adminId === null
// 一次性展示的令牌，对话框关闭后立即置空
const issued = ref<CreatedToken | null>(null)
const issuedOpen = ref(false)

// 关窗后仍要等写入及列表刷新完成，避免用旧值再次提交。
// null 代表正在发放的新令牌，没有对应的列表行。
const saving = ref(new Set<number | null>())
function trackSave(id: number | null, active: boolean) {
  if (active) saving.value.add(id)
  else saving.value.delete(id)
}
const rowLocked = (row: TokenRow) => saving.value.has(row.id) || loading.value || failed.value

// 原文只能返回一次。仅在当前页面、当前登录会话里展示，退出和过期跳转不受阻。
const oneTimeResult = computed(() => saving.value.has(null) || issuedOpen.value)
function forgetIssuance() {
  saving.value.delete(null)
  onIssuedToggle(false)
}
watch([() => account.me?.id, () => account.me?.loginAt], forgetIssuance, { flush: 'sync' })
onScopeDispose(forgetIssuance)

if (inject(matchedRouteKey, null)) {
  onBeforeRouteLeave(async (to) => {
    if (!oneTimeResult.value || to.path === '/login' || !account.me) return
    try {
      await ElMessageBox.confirm('离开本页后将无法再查看令牌原文，确定离开吗？', '令牌只显示一次', {
        type: 'warning', confirmButtonText: '仍然离开', cancelButtonText: '留在本页',
      })
    } catch {
      return false
    }
  })
}

watch(oneTimeResult, (active, _, onCleanup) => {
  if (!active) return
  const warn = (event: BeforeUnloadEvent) => event.preventDefault()
  window.addEventListener('beforeunload', warn)
  onCleanup(() => window.removeEventListener('beforeunload', warn))
})

// 编辑、授权和关联账号都可能触发刷新，只接受最后一次请求的结果。
const scope = getCurrentScope()
let seq = 0
async function load() {
  if (!scope?.active) return
  const mine = ++seq
  const current = () => scope.active && mine === seq
  loading.value = true
  try {
    const list = await listTokens()
    if (!current()) return
    rows.value = list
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

onMounted(load)

// 只在最近的有效期到达时更新状态和计数。标签页恢复时重新对时，不轮询服务器。
const expired = ref(new Set<number>())
watch(rows, (list, _, onCleanup) => {
  const deadlines = list.flatMap(row => row.enabled && row.expiresAt
    ? [{ id: row.id, at: Date.parse(row.expiresAt) }] : [])
  let timer: ReturnType<typeof setTimeout> | undefined
  function updateExpiry() {
    clearTimeout(timer)
    const now = Date.now()
    const ids = new Set<number>()
    let next = Infinity
    for (const { id, at } of deadlines) {
      if (at <= now) ids.add(id)
      else if (at < next) next = at
    }
    expired.value = ids
    // 浏览器的单次定时器延迟不能超过有符号 32 位整数。
    if (next < Infinity) timer = setTimeout(updateExpiry, Math.min(next - now, 2_147_483_647))
  }
  updateExpiry()
  if (!deadlines.length) return
  document.addEventListener('visibilitychange', updateExpiry)
  onCleanup(() => {
    clearTimeout(timer)
    document.removeEventListener('visibilitychange', updateExpiry)
  })
})
const isExpired = (row: TokenRow) => expired.value.has(row.id)

// 先展示令牌自身的问题。关联账号不可用会阻断鉴权，但不会改变令牌的启停开关。
function status(row: TokenRow): { tone: 'ok' | 'warn' | 'off'; label: string } {
  if (!row.enabled) return { tone: 'off', label: '已停用' }
  if (isExpired(row)) return { tone: 'warn', label: '已过期' }
  if (row.adminId !== null && row.adminActive === false) return { tone: 'off', label: '账号不可用' }
  return { tone: 'ok', label: '可用' }
}

// 使用者下面的一行小字：「备注 · 已授权 N 个数据源」，没有备注时只显示后半句；关联了账号的显示权限来自哪个账号
function meta(row: TokenRow): string {
  const grants = row.adminId === null
    ? `已授权 ${row.grantCount ?? 0} 个数据源`
    : `权限来自账号：${row.adminName ?? '已删除'}`
  return row.remark ? `${row.remark} · ${grants}` : grants
}

// 列表里的时间精确到分钟，900 px 宽时日期和时间也能放在一行
const formatMinute = (iso: string | null) => formatTime(iso).slice(0, 16)

// 页头概况：总数和当前可用的个数
const summary = computed(() => {
  const usable = rows.value.filter((r) => status(r).tone === 'ok').length
  return `共 ${rows.value.length} 个，${usable} 个可用`
})

function openCreate() {
  editing.value = null
  dialogOpen.value = true
}
function openEdit(row: TokenRow) {
  editing.value = row
  dialogOpen.value = true
}
function openPermissions(row: TokenRow) {
  permissionsFor.value = row
  permissionsOpen.value = true
}
function openLink(row: TokenRow) {
  linkFor.value = row
  linkOpen.value = true
}

function onIssued(created: CreatedToken) {
  if (!saving.value.has(null) || !account.me) return
  issued.value = created
  issuedOpen.value = true
  load()
}

function onIssuedToggle(open: boolean) {
  issuedOpen.value = open
  if (!open) issued.value = null
}

// 「···」菜单：关联账号（仅管理员）、停用 / 启用
function onCommand(row: TokenRow, command: string) {
  if (rowLocked(row)) return
  if (command === 'toggle') onToggle(row)
  else if (command === 'link') openLink(row)
}

async function onToggle(row: TokenRow) {
  const { id, enabled, revision } = row
  if (!account.me) return
  const { id: actorId, loginAt } = account.me
  const current = () => scope?.active && actorId === account.me?.id && loginAt === account.me?.loginAt
  // 从二次确认开始锁住该行，取消、过期、写入失败都要解锁。
  trackSave(id, true)
  try {
    if (enabled) {
      try {
        await ElMessageBox.confirm(`确定停用「${row.userName}」的令牌吗？停用后该令牌将无法再访问平台。`, '停用令牌', {
          type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消',
        })
      } catch {
        return
      }
    }
    // 列表可能在确认时刷新。旧版接口没有版本标识，只接受原来的那一行。
    if (!current() || failed.value || loading.value) return
    const latest = rows.value.find((r) => r.id === id)
    if (!latest || latest.enabled !== enabled || (revision == null ? latest !== row : latest.revision !== revision)) return
    try {
      if (revision == null) await setTokenEnabled(id, !enabled)
      else await setTokenEnabled(id, !enabled, revision)
    } catch (e) {
      if (current()) notifyError(e)
    }
    if (current()) await load()
  } finally {
    trackSave(id, false)
  }
}
</script>

<template>
  <div>
    <div class="hub-page-header">
      <div class="hub-page-header__main">
        <h1 class="hub-page-header__title">令牌</h1>
        <p class="hub-page-header__summary">{{ loaded ? summary : '\u00a0' }}</p>
      </div>
      <div class="hub-page-header__actions">
        <el-button type="primary" @click="openCreate">+ 发放令牌</el-button>
      </div>
    </div>

    <el-alert v-if="failed && rows.length" type="warning" :closable="false" title="令牌列表刷新失败，请重试后再操作">
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <!-- 窄屏：每个令牌一张行卡片 -->
    <div v-if="compact" v-loading="loading" class="token-cards">
      <div v-for="row in rows" :key="row.id" class="token-card">
        <div class="token-card__head">
          <span class="token-user__name" :title="row.userName">{{ row.userName }}</span>
          <StatusDot :tone="status(row).tone" :label="status(row).label" />
        </div>
        <div class="token-user__meta" :title="meta(row)">{{ meta(row) }}</div>
        <div class="token-card__info">
          <span class="hub-mono token-prefix">{{ row.tokenPrefix }}</span>
          <span>{{ row.expiresAt === null ? '永不过期' : `${formatMinute(row.expiresAt)} 过期` }}</span>
          <span>最后使用 {{ formatMinute(row.lastUsedAt) }}</span>
        </div>
        <div class="row-actions token-card__actions">
          <button v-if="canGrant(row)" type="button" class="row-btn" :disabled="rowLocked(row)" @click="openPermissions(row)">授权</button>
          <button type="button" class="row-btn" :disabled="rowLocked(row)" @click="openEdit(row)">编辑</button>
          <el-dropdown trigger="click" @command="onCommand(row, $event)">
            <button type="button" class="row-btn is-more" :disabled="rowLocked(row)" aria-label="更多操作"><IconMore /></button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-if="isAdmin" command="link">关联账号</el-dropdown-item>
                <el-dropdown-item command="toggle" :class="{ 'hub-menu-danger': row.enabled }">
                  {{ row.enabled ? '停用' : '启用' }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </div>
      <p v-if="!loading && rows.length === 0" class="token-cards__empty">
        {{ failed ? '令牌列表加载失败' : '暂无令牌' }}
        <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
      </p>
    </div>

    <div v-else class="hub-panel">
      <el-table v-loading="loading" :data="rows" row-key="id">
        <template #empty>
          <span class="token-table__empty">
            {{ failed ? '令牌列表加载失败' : '暂无令牌' }}
            <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
          </span>
        </template>
        <el-table-column label="使用者" min-width="150">
          <template #default="{ row }">
            <div class="token-user">
              <span class="token-user__name">{{ row.userName }}</span>
              <span class="token-user__meta" :title="meta(row)">{{ meta(row) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="令牌前缀" min-width="100">
          <template #default="{ row }"><span class="hub-mono token-prefix">{{ row.tokenPrefix }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="108">
          <template #default="{ row }">
            <StatusDot :tone="status(row).tone" :label="status(row).label" />
          </template>
        </el-table-column>
        <el-table-column label="过期时间" min-width="150">
          <template #default="{ row }">
            <span v-if="row.expiresAt === null" class="muted">永不过期</span>
            <span v-else class="nowrap">{{ formatMinute(row.expiresAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="最后使用" min-width="150">
          <template #default="{ row }"><span class="nowrap">{{ formatMinute(row.lastUsedAt) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <button v-if="canGrant(row)" type="button" class="row-btn" :disabled="rowLocked(row)" @click="openPermissions(row)">授权</button>
              <button type="button" class="row-btn" :disabled="rowLocked(row)" @click="openEdit(row)">编辑</button>
              <el-dropdown trigger="click" @command="onCommand(row, $event)">
                <button type="button" class="row-btn is-more" :disabled="rowLocked(row)" aria-label="更多操作"><IconMore /></button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="isAdmin" command="link">关联账号</el-dropdown-item>
                    <el-dropdown-item command="toggle" :class="{ 'hub-menu-danger': row.enabled }">
                      {{ row.enabled ? '停用' : '启用' }}
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <TokenDialog v-model="dialogOpen" :token="editing" @saving="trackSave" @saved="load" @refresh="load" @issued="onIssued" />
    <IssuedTokenDialog
      :model-value="issuedOpen"
      :created="issued"
      :grant-blocked="permissionsOpen || dialogOpen || linkOpen"
      @update:model-value="onIssuedToggle"
      @grant="openPermissions"
    />
    <PermissionDrawer
      v-model="permissionsOpen"
      subject-type="TOKEN"
      :subject-id="permissionsFor?.id ?? null"
      :subject-name="permissionsFor?.userName ?? ''"
      :title="`数据权限 - ${permissionsFor?.userName ?? ''}`"
      @saved="load"
    />
    <TokenLinkDialog v-model="linkOpen" :token="linkFor" @saving="trackSave" @saved="load" @refresh="load" />
  </div>
</template>

<style scoped>
.token-user {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 20px;
}
.token-user__name {
  font-size: 14px;
  color: var(--hub-ink);
}
.token-user__meta {
  font-size: 12px;
  line-height: 18px;
  color: var(--hub-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.token-prefix {
  font-size: 13px;
}
.muted {
  color: var(--hub-muted);
}
.nowrap {
  font-size: 13px;
  white-space: nowrap;
}
/* 行卡片 */
.token-cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 60px;
}
.token-card {
  padding: 10px 12px 6px;
  background: var(--hub-surface);
  border: 1px solid var(--hub-line);
  border-radius: 8px;
}
.token-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
/* 名字过长时用省略号截断，不把右侧的状态圆点挤出卡片 */
.token-card__head .token-user__name {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.token-card__head .hub-status-dot {
  flex-shrink: 0;
}
.token-card__info {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 12px;
  margin-top: 4px;
  font-size: 12px;
  line-height: 18px;
  color: var(--hub-muted);
}
.token-card__info .token-prefix {
  font-size: 12px;
  color: var(--hub-ink);
}
/* 行操作的样式在 theme.css，卡片里靠右排 */
.token-card__actions {
  justify-content: flex-end;
  margin-top: 4px;
}
.token-table__empty {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.token-cards__empty {
  margin: 24px 0;
  text-align: center;
  font-size: 13px;
  color: var(--hub-muted);
}
</style>
