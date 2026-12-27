<script setup lang="ts">
import { computed, getCurrentScope, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { feishuStart, logout, me as fetchMe, unbindFeishu } from '../api/admin'
import type { Me } from '../api/types'
import { account } from '../session'
import { notifyError } from '../utils/errors'
import { formatLoginInfo } from '../utils/time'
import ChangePasswordDialog from './ChangePasswordDialog.vue'
import PermissionDrawer from './PermissionDrawer.vue'
import AdminAvatar from './AdminAvatar.vue'
import IconChevron from './icons/IconChevron.vue'

const props = withDefaults(defineProps<{ me: Me | null; collapsed?: boolean; feishuEnabled?: boolean }>(), {
  collapsed: false,
  feishuEnabled: false,
})

const router = useRouter()
const scope = getCurrentScope()
// 操作与发起它的登录账号绑定，切换账号或退出页面后不能继续解绑、跳转或覆盖新账号信息。
const currentAccount = (id: number | undefined) => scope?.active && id !== undefined && props.me?.id === id
const root = ref<HTMLElement>()
const trigger = ref<HTMLButtonElement>()
const menu = ref<HTMLElement>()
const open = ref(false)
const passwordOpen = ref(false)
// 「我的数据权限」只读抽屉
const permOpen = ref(false)
// 打开菜单时按当时的时间算一次登录信息
const loginInfo = ref('')

// 显示名优先，没有时退回用户名
const username = computed(() => props.me?.displayName || props.me?.username || '')
// 只有 ADMIN 显示管理员；没有账号信息或角色未知时为空，不能默认成管理员
const roleText = computed(() => {
  if (props.me?.role === 'ADMIN') return '管理员'
  if (props.me?.role === 'MEMBER') return '成员'
  return ''
})
// 只有设置了密码的账号才能改密码、绑定或解绑飞书
const hasPassword = computed(() => props.me?.hasPassword ?? false)
const showBind = computed(() => hasPassword.value && props.feishuEnabled && !props.me?.feishuBound)
const showUnbind = computed(() => hasPassword.value && props.feishuEnabled && !!props.me?.feishuBound)

function menuItems(): HTMLElement[] {
  return Array.from(menu.value?.querySelectorAll<HTMLElement>('[role="menuitem"]') ?? [])
}

// 打开时把焦点移到第一项，键盘用户可以直接用方向键或 Tab 选择
async function toggle() {
  if (open.value) {
    open.value = false
    return
  }
  loginInfo.value = formatLoginInfo(props.me?.loginAt, props.me?.sessionExpiresAt)
  open.value = true
  await nextTick()
  menuItems()[0]?.focus()
}

// 关闭菜单；需要时把焦点还给账号按钮
function close(restoreFocus = false) {
  open.value = false
  if (restoreFocus) trigger.value?.focus()
}

// 点菜单外面关闭
function onOutside(e: MouseEvent) {
  if (root.value && !root.value.contains(e.target as Node)) close()
}

// Esc 在捕获阶段处理，焦点所在的组件吞掉事件也能关闭
function onKey(e: KeyboardEvent) {
  if (e.key === 'Escape') close(true)
}

// 焦点移到菜单和按钮之外的元素时关闭；relatedTarget 为空（如点在不可聚焦处）交给点击外部的处理
function onFocusOut(e: FocusEvent) {
  const next = e.relatedTarget as Node | null
  if (open.value && next && root.value && !root.value.contains(next)) close()
}

// 菜单内的方向键：上下移动、Home / End 到首尾，首尾相接
function onMenuKey(e: KeyboardEvent) {
  const items = menuItems()
  if (!items.length) return
  const current = items.indexOf(document.activeElement as HTMLElement)
  let next: number
  if (e.key === 'ArrowDown') next = (current + 1) % items.length
  // 焦点在菜单容器上（不在任何一项）时，↑ 跳到最后一项
  else if (e.key === 'ArrowUp') next = current < 0 ? items.length - 1 : (current - 1 + items.length) % items.length
  else if (e.key === 'Home') next = 0
  else if (e.key === 'End') next = items.length - 1
  else return
  e.preventDefault()
  items[next].focus()
}

// 只在菜单打开期间监听全局事件
function unlisten() {
  document.removeEventListener('mousedown', onOutside)
  document.removeEventListener('keydown', onKey, true)
}

watch(open, (v) => {
  if (v) {
    document.addEventListener('mousedown', onOutside)
    document.addEventListener('keydown', onKey, true)
  } else {
    unlisten()
  }
})

onBeforeUnmount(unlisten)

// 先把焦点放回账号按钮再打开对话框，对话框关闭后焦点回到这里而不是 body
function onChangePassword() {
  close(true)
  passwordOpen.value = true
}

// 打开只读的「我的数据权限」；所有角色都有
function onMyPermissions() {
  close(true)
  permOpen.value = true
}

// 对话框关闭后焦点回到账号按钮（改密码成功时组件会随页面跳转卸载，按钮已不存在则跳过）
watch([passwordOpen, permOpen], async ([pw, perm]) => {
  if (pw || perm) return
  await nextTick()
  trigger.value?.focus()
})

// 绑定：取授权地址后整页跳到飞书（用跳转用的新版地址），回来时由布局显示结果
async function onBindFeishu() {
  const id = props.me?.id
  close(true)
  try {
    const { authorizeUrl } = await feishuStart('bind')
    if (currentAccount(id)) window.location.href = authorizeUrl
  } catch (e) {
    if (currentAccount(id)) notifyError(e)
  }
}

// 解绑：二次确认，成功后重新取 /me 写回共享状态，留在当前页面
async function onUnbindFeishu() {
  const id = props.me?.id
  close(true)
  try {
    await ElMessageBox.confirm('解绑后将不能再用飞书扫码登录这个账号，确定解绑吗？', '解绑飞书', {
      type: 'warning',
      confirmButtonText: '解绑',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  if (!currentAccount(id)) return
  try {
    await unbindFeishu()
  } catch (e) {
    if (currentAccount(id)) notifyError(e)
    return
  }
  if (!currentAccount(id)) return
  ElMessage.success('已解绑飞书')
  // 解绑已成功，刷新 /me 失败只提示错误，不能说成解绑失败
  try {
    const me = await fetchMe()
    if (currentAccount(id)) account.me = me
  } catch (e) {
    if (currentAccount(id)) notifyError(e)
  }
}

async function onLogout() {
  close()
  try {
    await logout()
  } catch {
    // 退出失败也回到登录页
  }
  await router.replace('/login')
}
</script>

<template>
  <div ref="root" class="hub-account" :class="{ 'is-collapsed': collapsed, 'is-open': open }" @focusout="onFocusOut">
    <button
      ref="trigger"
      type="button"
      class="hub-account__trigger"
      aria-haspopup="menu"
      :aria-controls="open ? 'hub-account-menu' : undefined"
      :aria-expanded="open"
      :aria-label="collapsed ? `账号 ${username}` : undefined"
      :title="collapsed ? username : undefined"
      @click="toggle"
    >
      <AdminAvatar class="hub-account__avatar" :name="username" :src="me?.avatar ?? null" />
      <template v-if="!collapsed">
        <span class="hub-account__text">
          <span class="hub-account__name">{{ username }}</span>
          <span class="hub-account__role">{{ roleText }}</span>
        </span>
        <IconChevron class="hub-account__chevron" />
      </template>
    </button>
    <!-- 菜单放在按钮后面，Tab 顺序是按钮 → 菜单项；视觉上靠绝对定位向上弹出。
         tabindex=-1 让点在菜单空白处时焦点仍留在菜单里，不会被当成离开而关闭 -->
    <div
      v-if="open"
      id="hub-account-menu"
      ref="menu"
      class="hub-account__menu"
      role="menu"
      aria-label="账号菜单"
      :aria-describedby="loginInfo ? 'hub-account-session' : undefined"
      tabindex="-1"
      @keydown="onMenuKey"
    >
      <!-- 收起时账号块只有头像，用户名放进菜单 -->
      <div v-if="collapsed" class="hub-account__user">{{ username }}<template v-if="roleText"> · {{ roleText }}</template></div>
      <div v-if="loginInfo" id="hub-account-session" class="hub-account__session">{{ loginInfo }}</div>
      <button v-if="hasPassword" type="button" role="menuitem" class="hub-account__item" @click="onChangePassword">修改密码</button>
      <button v-if="showBind" type="button" role="menuitem" class="hub-account__item" @click="onBindFeishu">绑定飞书</button>
      <button v-if="showUnbind" type="button" role="menuitem" class="hub-account__item" @click="onUnbindFeishu">解绑飞书</button>
      <button type="button" role="menuitem" class="hub-account__item" @click="onMyPermissions">我的数据权限</button>
      <button type="button" role="menuitem" class="hub-account__item is-danger" @click="onLogout">退出登录</button>
    </div>
    <ChangePasswordDialog v-model="passwordOpen" />
    <PermissionDrawer
      v-if="permOpen"
      v-model="permOpen"
      mine
      readonly
      subject-type="ADMIN"
      :subject-id="null"
      title="我的数据权限"
    />
  </div>
</template>

<style scoped>
.hub-account {
  position: relative;
  padding: 8px;
  border-top: 1px solid var(--hub-line);
}
.hub-account__trigger {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 6px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--hub-ink);
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.hub-account__trigger:hover,
.is-open .hub-account__trigger {
  background: var(--hub-hover);
}
.hub-account__trigger:focus-visible {
  outline: 2px solid var(--hub-accent);
  outline-offset: -2px;
}
.is-collapsed .hub-account__trigger {
  justify-content: center;
  padding: 6px 0;
}
/* 头像组件自带圆形和底色，这里只定尺寸；多写一层选择器让它盖过组件自己的 28px */
.hub-account .hub-account__avatar {
  width: 30px;
  height: 30px;
}
.hub-account__text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.3;
}
.hub-account__name {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  font-size: 13px;
  font-weight: 500;
}
.hub-account__role {
  font-size: 12px;
  color: var(--hub-muted);
}
.hub-account__chevron {
  flex-shrink: 0;
  margin-left: auto;
  font-size: 14px;
  color: var(--hub-muted);
}
/* 菜单向上弹出，宽度不受侧栏收起影响 */
.hub-account__menu {
  position: absolute;
  left: 8px;
  bottom: calc(100% + 4px);
  z-index: 2000;
  /* 按内容定宽，登录信息尽量一行放下；窄屏时不超出视口 */
  width: max-content;
  min-width: 200px;
  max-width: min(320px, calc(100vw - 16px));
  padding: 6px;
  box-sizing: border-box;
  border: 1px solid var(--hub-line);
  border-radius: 8px;
  background: var(--hub-surface);
  box-shadow: var(--el-box-shadow-light);
}
.hub-account__user {
  padding: 6px 10px 0;
  font-size: 13px;
  font-weight: 500;
  color: var(--hub-ink);
}
.hub-account__session {
  margin-bottom: 4px;
  padding: 6px 10px 8px;
  border-bottom: 1px solid var(--hub-line);
  font-size: 12px;
  line-height: 1.5;
  color: var(--hub-muted);
}
.hub-account__item {
  display: block;
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--hub-ink);
  font: inherit;
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}
.hub-account__menu:focus {
  outline: none;
}
.hub-account__item:hover,
.hub-account__item:focus-visible {
  background: var(--hub-hover);
  outline: none;
}
.hub-account__item.is-danger {
  color: var(--hub-env-prod);
}
</style>
