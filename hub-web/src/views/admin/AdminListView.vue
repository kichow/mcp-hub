<script setup lang="ts">
import { computed, getCurrentScope, onMounted, ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { approveAdmin, listAdmins, rejectAdmin, setAdminEnabled, setAdminRole } from '../../api/admin'
import type { AdminAccount } from '../../api/types'
import StatusDot from '../../components/StatusDot.vue'
import IconMore from '../../components/icons/IconMore.vue'
import { useViewport } from '../../composables/useViewport'
import { account } from '../../session'
import { notifyError } from '../../utils/errors'
import { formatTime } from '../../utils/time'
import AdminAvatar from '../../components/AdminAvatar.vue'
import PermissionDrawer from '../../components/PermissionDrawer.vue'

const rows = ref<AdminAccount[]>([])
const loading = ref(false)
// 首次加载成功后才显示页头概况
const loaded = ref(false)
// 最近一次加载失败：空列表时提示失败并给出重试，不能让人误以为没有账号
const failed = ref(false)
// 宽度 < 640 时表格改成行卡片
const { compact } = useViewport()

// 不同行的审批可以并行完成，晚到的刷新不能把待审批数改回去。
const scope = getCurrentScope()
let seq = 0
async function load() {
  if (!scope?.active) return
  const mine = ++seq
  const current = () => scope.active && mine === seq
  loading.value = true
  try {
    const list = await listAdmins()
    if (!current()) return
    rows.value = list
    account.pending = rows.value.filter((r) => r.status === 'PENDING').length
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

// 待审批的单独放在最上面；其余按服务端顺序
const pendingRows = computed(() => rows.value.filter((r) => r.status === 'PENDING'))
const otherRows = computed(() => rows.value.filter((r) => r.status !== 'PENDING'))
const summary = computed(() => `共 ${rows.value.length} 个，${pendingRows.value.length} 个待审批`)

const isSelf = (row: AdminAccount) => row.id === account.me?.id

function signIn(row: AdminAccount): string {
  if (row.hasPassword && row.feishuBound) return '密码 + 飞书'
  return row.hasPassword ? '密码' : '飞书'
}

// 已拒绝的账号没有角色
const roleLabel = (row: AdminAccount) => (row.status === 'REJECTED' ? '—' : row.role === 'ADMIN' ? '管理员' : '成员')

function status(row: AdminAccount): { tone: 'ok' | 'warn' | 'off'; label: string } {
  if (row.status === 'ACTIVE') return { tone: 'ok', label: '已启用' }
  if (row.status === 'REJECTED') return { tone: 'warn', label: '已拒绝' }
  return { tone: 'off', label: '已停用' }
}

const appliedAt = (row: AdminAccount) => (row.appliedAt ? formatTime(row.appliedAt).slice(0, 16) : '')

// 正在执行动作的行；请求期间这一行的通过、拒绝和「···」菜单都禁用，防止重复点击
const busyIds = ref<number[]>([])
const isBusy = (row: AdminAccount) => busyIds.value.includes(row.id)

// 执行一个动作；失败时弹出服务端原话（如 409 的保护规则），无论成败都重新加载，列表与服务端保持一致。
// 同一行已有动作在进行时直接忽略。需要二次确认的（ask）从确认框打开起就锁住这一行，取消后解除，避免弹出两次确认框
async function run(row: AdminAccount, action: () => Promise<void>, ask?: () => Promise<boolean>) {
  if (isBusy(row)) return
  busyIds.value = [...busyIds.value, row.id]
  try {
    if (ask && !(await ask())) return
    if (!scope?.active) return
    try {
      await action()
    } catch (e) {
      if (scope.active) notifyError(e)
    }
    await load()
  } finally {
    busyIds.value = busyIds.value.filter((id) => id !== row.id)
  }
}

async function confirmed(message: string, title: string, okText: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, {
      type: 'warning', confirmButtonText: okText, cancelButtonText: '取消',
    })
    return true
  } catch {
    return false
  }
}

const approve = (row: AdminAccount) => run(row, () => approveAdmin(row.id))
const reject = (row: AdminAccount) => run(row, () => rejectAdmin(row.id))

async function toggleEnabled(row: AdminAccount) {
  const enable = row.status === 'DISABLED'
  const ask = () => confirmed(`确定停用「${row.displayName}」吗？停用后，该账号已登录的会话立即失效。`, '停用账号', '停用')
  await run(row, () => setAdminEnabled(row.id, enable), enable ? undefined : ask)
}

async function toggleRole(row: AdminAccount) {
  const toMember = row.role === 'ADMIN'
  const ask = () => confirmed(`确定把「${row.displayName}」设为成员吗？该账号将不能再进入管理员页，已登录的会话也会立即失效。`, '设为成员', '设为成员')
  await run(row, () => setAdminRole(row.id, toMember ? 'MEMBER' : 'ADMIN'), toMember ? ask : undefined)
}

function onCommand(row: AdminAccount, command: string) {
  if (isBusy(row)) return
  if (command === 'role') toggleRole(row)
  else if (command === 'enabled') toggleEnabled(row)
  else if (command === 'permission') openPermission(row)
}

// 数据权限抽屉：打开哪个账号的权限
const permissionOpen = ref(false)
const permissionFor = ref<AdminAccount | null>(null)
function openPermission(row: AdminAccount) {
  permissionFor.value = row
  permissionOpen.value = true
}
</script>

<template>
  <div>
    <div class="hub-page-header">
      <div class="hub-page-header__main">
        <h1 class="hub-page-header__title">管理员</h1>
        <p class="hub-page-header__summary">{{ loaded ? summary : ' ' }}</p>
      </div>
    </div>

    <!-- 待审批：飞书扫码申请，通过后默认成为成员 -->
    <div v-if="pendingRows.length" class="hub-panel admin-pending">
      <div class="admin-pending__title">待审批</div>
      <div v-for="row in pendingRows" :key="row.id" class="admin-pending__row">
        <AdminAvatar :name="row.displayName" :src="row.avatar" />
        <span class="admin-name" :title="row.displayName">{{ row.displayName }}</span>
        <span v-if="row.feishuId" class="admin-feishu-id">飞书 ID …{{ row.feishuId }}</span>
        <span class="admin-muted">飞书</span>
        <span class="admin-muted admin-pending__time">申请于 {{ appliedAt(row) }}</span>
        <div class="row-actions">
          <button type="button" class="row-btn" :disabled="isBusy(row)" @click="approve(row)">通过</button>
          <button type="button" class="row-btn" :disabled="isBusy(row)" @click="reject(row)">拒绝</button>
        </div>
      </div>
    </div>

    <!-- 窄屏：每个账号一张行卡片 -->
    <div v-if="compact" v-loading="loading" class="admin-cards">
      <div v-for="row in otherRows" :key="row.id" class="admin-card">
        <div class="admin-card__head">
          <AdminAvatar :name="row.displayName" :src="row.avatar" />
          <span class="admin-name" :title="row.displayName">{{ row.displayName }}</span>
          <span v-if="row.feishuId" class="admin-feishu-id">飞书 ID …{{ row.feishuId }}</span>
          <span v-if="isSelf(row)" class="admin-muted">（你）</span>
          <StatusDot class="admin-card__status" :tone="status(row).tone" :label="status(row).label" />
        </div>
        <div class="admin-card__info">
          <span>{{ signIn(row) }}</span>
          <span>{{ roleLabel(row) }}</span>
        </div>
        <div class="row-actions admin-card__actions">
          <button v-if="row.status === 'REJECTED'" type="button" class="row-btn" :disabled="isBusy(row)" @click="approve(row)">通过</button>
          <el-dropdown v-else trigger="click" @command="onCommand(row, $event)">
            <button type="button" class="row-btn is-more" aria-label="更多操作" :disabled="isBusy(row)"><IconMore /></button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-if="row.status === 'ACTIVE' && !isSelf(row)" command="role" :disabled="isBusy(row)">
                  {{ row.role === 'ADMIN' ? '设为成员' : '设为管理员' }}
                </el-dropdown-item>
                <el-dropdown-item v-if="row.status === 'ACTIVE'" command="permission" :disabled="isBusy(row)">
                  数据权限
                </el-dropdown-item>
                <el-dropdown-item v-if="!isSelf(row)" command="enabled" :disabled="isBusy(row)" :class="{ 'hub-menu-danger': row.status === 'ACTIVE' }">
                  {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </div>
      <p v-if="!loading && otherRows.length === 0 && pendingRows.length === 0" class="admin-cards__empty">
        {{ failed ? '管理员列表加载失败' : '暂无账号' }}
        <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
      </p>
    </div>

    <!-- 只有待审批、没有其他账号时不显示空表格 -->
    <div v-else-if="otherRows.length || !pendingRows.length" class="hub-panel">
      <el-table v-loading="loading" :data="otherRows" row-key="id">
        <template #empty>
          <span class="admin-table__empty">
            {{ failed ? '管理员列表加载失败' : '暂无账号' }}
            <el-button v-if="failed" link type="primary" @click="load">重试</el-button>
          </span>
        </template>
        <el-table-column label="账号" min-width="160">
          <template #default="{ row }">
            <div class="admin-account">
              <AdminAvatar :name="row.displayName" :src="row.avatar" />
              <span class="admin-name" :title="row.displayName">{{ row.displayName }}</span>
              <span v-if="row.feishuId" class="admin-feishu-id">飞书 ID …{{ row.feishuId }}</span>
              <span v-if="isSelf(row)" class="admin-muted">（你）</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="登录方式" min-width="110">
          <template #default="{ row }">{{ signIn(row) }}</template>
        </el-table-column>
        <el-table-column label="角色" width="88">
          <template #default="{ row }">{{ roleLabel(row) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="96">
          <template #default="{ row }">
            <StatusDot :tone="status(row).tone" :label="status(row).label" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110" fixed="right">
          <template #default="{ row }">
            <div class="row-actions">
              <button v-if="row.status === 'REJECTED'" type="button" class="row-btn" :disabled="isBusy(row)" @click="approve(row)">通过</button>
              <el-dropdown v-else trigger="click" @command="onCommand(row, $event)">
                <button type="button" class="row-btn is-more" aria-label="更多操作" :disabled="isBusy(row)"><IconMore /></button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="row.status === 'ACTIVE' && !isSelf(row)" command="role" :disabled="isBusy(row)">
                      {{ row.role === 'ADMIN' ? '设为成员' : '设为管理员' }}
                    </el-dropdown-item>
                    <el-dropdown-item v-if="row.status === 'ACTIVE'" command="permission" :disabled="isBusy(row)">
                      数据权限
                    </el-dropdown-item>
                    <el-dropdown-item v-if="!isSelf(row)" command="enabled" :disabled="isBusy(row)" :class="{ 'hub-menu-danger': row.status === 'ACTIVE' }">
                      {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <PermissionDrawer
      v-model="permissionOpen"
      subject-type="ADMIN"
      :subject-id="permissionFor?.id ?? null"
      :subject-name="permissionFor?.displayName ?? ''"
      :title="`数据权限 - ${permissionFor?.displayName ?? ''}`"
    />
  </div>
</template>

<style scoped>
.admin-account,
.admin-pending__row,
.admin-card__head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.admin-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 14px;
  color: var(--hub-ink);
}
/* 飞书 ID：姓名旁边的浅色小字，审批时核对是不是同一个人 */
.admin-feishu-id {
  flex-shrink: 0;
  font-size: 12px;
  color: var(--hub-muted);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.admin-muted {
  flex-shrink: 0;
  font-size: 13px;
  color: var(--hub-muted);
  white-space: nowrap;
}
/* 待审批区：与下方列表同样的面板，标题一行，每个申请一行 */
.admin-pending {
  margin-bottom: 12px;
}
.admin-pending__title {
  padding: 10px 12px 6px;
  font-size: 13px;
  font-weight: 500;
  color: var(--hub-muted);
}
.admin-pending__row {
  flex-wrap: wrap;
  padding: 8px 12px;
  border-top: 1px solid var(--hub-line);
}
.admin-pending__row .admin-name {
  flex: 0 1 auto;
}
.admin-pending__time {
  flex: 1 1 auto;
}
/* 行卡片 */
.admin-cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 60px;
}
.admin-card {
  padding: 10px 12px 6px;
  background: var(--hub-surface);
  border: 1px solid var(--hub-line);
  border-radius: 8px;
}
.admin-card__head .admin-name {
  flex: 0 1 auto;
}
.admin-card__status {
  flex-shrink: 0;
  margin-left: auto;
}
.admin-card__info {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 12px;
  margin-top: 4px;
  font-size: 12px;
  line-height: 18px;
  color: var(--hub-muted);
}
.admin-card__actions {
  justify-content: flex-end;
  margin-top: 4px;
}
.admin-table__empty {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.admin-cards__empty {
  margin: 24px 0;
  text-align: center;
  font-size: 13px;
  color: var(--hub-muted);
}
</style>
