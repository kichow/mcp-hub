<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { feishuConfig, feishuStart, login } from '../api/admin'
import { ApiError } from '../api/http'
import IconBrand from '../components/icons/IconBrand.vue'
import { loadQrSdk, renderQr } from '../composables/feishuQr'
import { errorMessage, remainingAttempts, retryAfterMinutes } from '../utils/errors'
import { feishuErrorText, feishuResultText } from '../utils/feishuMessages'

// 二维码容器的 id，飞书 SDK 按 id 把二维码画进去
const QR_ID = 'hub-feishu-qr'
// 二维码和授权码一样约 5 分钟失效
const QR_TTL_MS = 5 * 60 * 1000
// 每隔多久按真实时间检查一次二维码是否到期；电脑休眠或标签页在后台时定时器会暂停，不能只靠一次 5 分钟的定时器
const QR_CHECK_MS = 10 * 1000
// 「下载飞书 App」的官方下载页，新窗口打开
const FEISHU_DOWNLOAD_URL = 'https://www.feishu.cn/download'

const route = useRoute()
const router = useRouter()
const username = ref('')
const password = ref('')
const loading = ref(false)
const error = ref('')

// 配置查询完成前不显示卡片，避免先闪一下单栏表单再展开成两栏
const ready = ref(false)
// 服务端是否配置了飞书；配置了就左栏扫码、右栏账号密码，两栏同时显示
const feishuEnabled = ref(false)
// 二维码加载失败，左栏改为「二维码加载失败」和「在飞书页面登录」，右栏表单不受影响
const qrFailed = ref(false)
// 自动刷新失败时显示「二维码已过期，点击刷新」，等用户手动重试
const qrExpired = ref(false)
const jumping = ref(false)
// 「在飞书页面登录」失败的提示，显示在左栏，不写进右栏密码表单的错误
const jumpError = ref('')
// 扫码结果或错误提示条；info 是正常结果，error 是失败或被拒
const notice = ref<{ type: 'info' | 'error'; text: string } | null>(null)

let stopQr: (() => void) | null = null
let checkTimer: ReturnType<typeof setInterval> | undefined
// 当前二维码的签发时间（Date.now()），没有显示中的二维码时为 0
let qrIssuedAt = 0
// 正在取新二维码，避免定时检查和切回前台同时触发两次
let refreshing = false
let disposed = false

function clearQr() {
  stopQr?.()
  stopQr = null
  qrIssuedAt = 0
}

// 取授权地址、加载 SDK 并渲染二维码。手动加载失败时左栏显示加载失败和跳转按钮；
// 自动刷新（auto）失败时保留二维码位置，显示「二维码已过期，点击刷新」
async function showQr(auto = false) {
  if (refreshing) return
  refreshing = true
  if (!auto) qrExpired.value = false
  try {
    const [{ qrAuthorizeUrl }] = await Promise.all([feishuStart('login'), loadQrSdk()])
    if (disposed) return
    clearQr()
    // 先恢复二维码容器，再等它渲染出来交给 SDK
    qrFailed.value = false
    qrExpired.value = false
    await nextTick()
    const box = document.getElementById(QR_ID)
    if (box) box.innerHTML = ''
    // 二维码 SDK 只接受旧版授权地址
    stopQr = renderQr(QR_ID, qrAuthorizeUrl)
    qrIssuedAt = Date.now()
  } catch {
    if (disposed) return
    clearQr()
    if (auto) qrExpired.value = true
    else qrFailed.value = true
  } finally {
    refreshing = false
  }
}

// 二维码满 5 分钟（按真实时间）且页面在前台时自动换新；已显示过期遮罩时等用户点击，不再自动重试
function refreshIfDue() {
  if (disposed || document.hidden || refreshing || qrExpired.value || qrFailed.value) return
  if (qrIssuedAt > 0 && Date.now() - qrIssuedAt >= QR_TTL_MS) void showQr(true)
}

// 回到前台时立即检查一次：在后台期间到期的二维码马上换新
function onVisibilityChange() {
  if (!document.hidden) refreshIfDue()
}

// 兜底：整页跳到飞书授权页。每次都重新取授权地址，缓存的地址可能已过期或对应的 state Cookie 已被用掉
async function jumpToFeishu() {
  if (jumping.value) return
  jumping.value = true
  jumpError.value = ''
  try {
    window.location.href = (await feishuStart('login')).authorizeUrl
  } catch (e) {
    jumpError.value = errorMessage(e)
  } finally {
    jumping.value = false
  }
}

// 读取回调带回的扫码结果或错误编码，显示后从地址里清掉
async function consumeFeishuQuery() {
  const { feishu, feishu_error: feishuError, ...rest } = route.query
  if (feishu === undefined && feishuError === undefined) return
  const result = typeof feishu === 'string' ? feishuResultText(feishu) : null
  const failure = typeof feishuError === 'string' ? feishuErrorText(feishuError) : null
  if (failure) notice.value = { type: 'error', text: failure }
  else if (result) {
    notice.value = { type: feishu === 'rejected' || feishu === 'disabled' ? 'error' : 'info', text: result }
  }
  await router.replace({ query: rest })
}

onMounted(async () => {
  await consumeFeishuQuery()
  try {
    feishuEnabled.value = (await feishuConfig()).enabled
  } catch {
    // 查不到配置就当没配飞书，只留账号密码登录
    feishuEnabled.value = false
  }
  if (disposed) return
  ready.value = true
  if (!feishuEnabled.value) return
  document.addEventListener('visibilitychange', onVisibilityChange)
  checkTimer = setInterval(refreshIfDue, QR_CHECK_MS)
  await showQr()
})

onBeforeUnmount(() => {
  disposed = true
  clearInterval(checkTimer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
  clearQr()
})

// 只允许站内路径，避免被构造的 redirect 跳到别处
function target(): string {
  const r = route.query.redirect
  return typeof r === 'string' && r.startsWith('/') && !r.startsWith('//') ? r : '/'
}

// 登录失败提示：密码错带剩余次数，被锁定带等待分钟数；LOGIN_BUSY 等其他情况用服务端原话
function failureText(e: unknown): string {
  if (e instanceof ApiError && e.status === 401) {
    const n = remainingAttempts(e)
    if (n !== null) return n > 0 ? `用户名或密码错误，还可尝试 ${n} 次` : '用户名或密码错误，已达到尝试上限，请稍后再试'
  }
  const minutes = retryAfterMinutes(e)
  if (minutes !== null) return `登录失败次数过多，请 ${minutes} 分钟后再试`
  return errorMessage(e)
}

async function submit() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    await login(username.value, password.value)
    await router.replace(target())
  } catch (e) {
    error.value = failureText(e)
    password.value = ''
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="hub-login">
    <header class="hub-login__brand">
      <IconBrand class="hub-login__mark" />
      <span>MCP Hub</span>
    </header>
    <main class="hub-login__main">
      <div class="hub-login__heading">
        <h1 class="hub-login__title">MCP Hub · 管理后台</h1>
        <p class="hub-login__title-en">MCP HUB · ADMIN CONSOLE</p>
      </div>
      <div class="hub-login__panel" :class="{ 'is-split': feishuEnabled }">
        <el-alert
          v-if="notice"
          :title="notice.text"
          :type="notice.type"
          :closable="false"
          show-icon
          class="hub-login__notice"
        />
        <div v-show="ready" class="hub-login__card">
          <section v-if="feishuEnabled" class="hub-login__qr" aria-label="扫码登录">
            <p class="hub-login__qr-title">扫码登录</p>
            <div v-if="qrFailed" class="hub-login__qr-failed">
              <p class="hub-login__qr-failed-text">二维码加载失败</p>
              <el-button class="hub-login__feishu" :loading="jumping" @click="jumpToFeishu">在飞书页面登录</el-button>
              <p v-if="jumpError" class="hub-login__qr-failed-error" role="alert">{{ jumpError }}</p>
            </div>
            <template v-else>
              <div class="hub-login__qr-box">
                <div :id="QR_ID" class="hub-login__qr-code" />
                <button v-if="qrExpired" type="button" class="hub-login__qr-expired" @click="showQr()">
                  二维码已过期，点击刷新
                </button>
              </div>
              <p class="hub-login__qr-hint">打开飞书扫一扫登录</p>
            </template>
            <a class="hub-login__download" :href="FEISHU_DOWNLOAD_URL" target="_blank" rel="noopener noreferrer">
              下载飞书 App
            </a>
          </section>
          <section class="hub-login__form" aria-label="账号密码登录">
            <el-form label-position="top" @submit.prevent="submit">
              <el-form-item label="用户名">
                <el-input v-model="username" autocomplete="username" autofocus />
              </el-form-item>
              <el-form-item label="密码">
                <el-input v-model="password" type="password" show-password autocomplete="current-password" />
              </el-form-item>
              <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon class="hub-login__error" />
              <el-button type="primary" native-type="submit" :loading="loading" class="hub-login__submit">登录</el-button>
            </el-form>
            <p v-if="feishuEnabled" class="hub-login__tip">
              <svg class="hub-login__tip-icon" viewBox="0 0 16 16" width="14" height="14" aria-hidden="true">
                <circle cx="8" cy="8" r="6.5" fill="none" stroke="currentColor" stroke-width="1.2" />
                <path d="M8 7.2v4" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" />
                <circle cx="8" cy="4.9" r="0.85" fill="currentColor" />
              </svg>
              <span>账号密码登录仅供初始管理员应急使用</span>
            </p>
          </section>
        </div>
        <p class="hub-login__foot">忘记密码请联系平台管理员重置</p>
      </div>
    </main>
  </div>
</template>

<style scoped>
/*
 * 整页：左上角品牌，中间是标题和登录卡片。底色取 canvas，叠几道主色的淡斜线和两团光晕，
 * 全部用渐变画，不放图片；颜色都按主题令牌混色，深色模式随令牌自动适配。字重只用 400 和 500。
 */
.hub-login {
  position: relative;
  display: flex;
  flex-direction: column;
  min-height: 100vh;
  box-sizing: border-box;
  overflow: hidden;
  isolation: isolate;
  background:
    radial-gradient(560px 420px at 12% 8%, color-mix(in srgb, var(--hub-accent) 14%, transparent), transparent 70%),
    radial-gradient(620px 460px at 92% 96%, color-mix(in srgb, var(--hub-accent) 10%, transparent), transparent 70%),
    var(--hub-canvas);
}
/* 淡斜线：四道细线加两道宽一些的柔和色带，铺在内容下面 */
.hub-login::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  pointer-events: none;
  --stripe: color-mix(in srgb, var(--hub-accent) 9%, transparent);
  --band: color-mix(in srgb, var(--hub-accent) 4%, transparent);
  background:
    linear-gradient(115deg, transparent 0 18%, var(--stripe) 18% calc(18% + 1px), transparent calc(18% + 1px)),
    linear-gradient(115deg, transparent 0 24%, var(--band) 24% 30%, transparent 30%),
    linear-gradient(115deg, transparent 0 34%, var(--stripe) 34% calc(34% + 1px), transparent calc(34% + 1px)),
    linear-gradient(115deg, transparent 0 68%, var(--stripe) 68% calc(68% + 1px), transparent calc(68% + 1px)),
    linear-gradient(115deg, transparent 0 74%, var(--band) 74% 82%, transparent 82%),
    linear-gradient(115deg, transparent 0 88%, var(--stripe) 88% calc(88% + 1px), transparent calc(88% + 1px));
}
.hub-login__brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 20px 28px;
  font-size: 17px;
  font-weight: 500;
  color: var(--hub-ink);
}
.hub-login__mark {
  font-size: 28px;
  color: var(--hub-accent);
}
.hub-login__main {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 8px 16px 64px;
}
.hub-login__heading {
  margin-bottom: 28px;
  text-align: center;
}
/* 标题两侧各一道渐隐的横线 */
.hub-login__title {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 16px;
  margin: 0;
  font-size: 24px;
  font-weight: 500;
  color: var(--hub-ink);
}
.hub-login__title::before,
.hub-login__title::after {
  content: '';
  width: 64px;
  height: 1px;
}
.hub-login__title::before {
  background: linear-gradient(to right, transparent, var(--hub-line));
}
.hub-login__title::after {
  background: linear-gradient(to left, transparent, var(--hub-line));
}
.hub-login__title-en {
  margin: 8px 0 0;
  font-size: 12px;
  letter-spacing: 0.24em;
  color: var(--hub-muted);
}
/* 提示条、卡片、底部说明同宽：两栏时 680，只有表单时收窄到 380 */
.hub-login__panel {
  width: 100%;
  max-width: 380px;
}
.hub-login__panel.is-split {
  max-width: 680px;
}
.hub-login__notice {
  margin-bottom: 16px;
}
.hub-login__card {
  display: flex;
  border: 1px solid var(--hub-line);
  border-radius: 12px;
  background: var(--hub-surface);
  box-shadow: 0 8px 28px color-mix(in srgb, var(--hub-ink) 8%, transparent);
}
/* 左栏：扫码 */
.hub-login__qr {
  display: flex;
  flex-direction: column;
  align-items: center;
  flex: 0 0 300px;
  box-sizing: border-box;
  padding: 28px 24px 24px;
  text-align: center;
}
.hub-login__qr-title {
  margin: 0 0 16px;
  font-size: 16px;
  font-weight: 500;
  color: var(--hub-ink);
}
/* 飞书二维码页面要 320×320 才不出滚动条：iframe 按 320 渲染，整体缩到 0.75，外框 240×240 裁掉多余部分 */
.hub-login__qr-box {
  position: relative;
  width: 240px;
  height: 240px;
  overflow: hidden;
  border-radius: 8px;
}
.hub-login__qr-code {
  width: 320px;
  height: 320px;
  transform: scale(0.75);
  transform-origin: top left;
}
.hub-login__qr-code :deep(iframe) {
  display: block;
  width: 320px;
  height: 320px;
  border: 0;
}
.hub-login__qr-expired {
  position: absolute;
  inset: 0;
  border: 0;
  cursor: pointer;
  font-size: 14px;
  color: var(--hub-ink);
  background: color-mix(in srgb, var(--hub-surface) 92%, transparent);
}
.hub-login__qr-hint {
  margin: 12px 0 0;
  font-size: 13px;
  color: var(--hub-muted);
}
/* 二维码加载失败：占住二维码的位置，居中放说明和跳转按钮 */
.hub-login__qr-failed {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 16px;
  width: 240px;
  height: 240px;
  box-sizing: border-box;
  border: 1px dashed var(--hub-line);
  border-radius: 8px;
}
.hub-login__qr-failed-text {
  margin: 0;
  font-size: 14px;
  color: var(--hub-muted);
}
/* 跳转失败的提示：放在按钮下面，宽度不超过虚线框 */
.hub-login__qr-failed-error {
  margin: 0;
  padding: 0 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--el-color-danger);
}
.hub-login__download {
  margin-top: 8px;
  font-size: 13px;
  color: var(--hub-accent);
  text-decoration: none;
}
.hub-login__download:hover {
  text-decoration: underline;
}
.hub-login__download:focus-visible {
  outline: 2px solid var(--hub-accent);
  outline-offset: 2px;
  border-radius: 2px;
}
/* 右栏：账号密码；两栏时左边一道竖线 */
.hub-login__form {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  justify-content: center;
  padding: 28px 32px;
}
.hub-login__qr + .hub-login__form {
  border-left: 1px solid var(--hub-line);
}
.hub-login__error {
  margin-bottom: 16px;
}
.hub-login__submit {
  width: 100%;
  margin-top: 4px;
}
.hub-login__tip {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin: 14px 0 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--hub-muted);
}
.hub-login__tip-icon {
  flex: none;
  margin-top: 2px;
}
.hub-login__foot {
  margin: 16px 0 0;
  text-align: center;
  font-size: 12px;
  color: var(--hub-muted);
}
/* 窄屏：两栏上下排列，二维码在上，竖线改为横线 */
@media (max-width: 639px) {
  .hub-login__brand {
    padding: 16px 20px;
  }
  .hub-login__title {
    font-size: 20px;
    gap: 12px;
  }
  .hub-login__title::before,
  .hub-login__title::after {
    width: 32px;
  }
  .hub-login__card {
    flex-direction: column;
  }
  .hub-login__qr {
    flex-basis: auto;
  }
  .hub-login__form {
    padding: 24px;
  }
  .hub-login__qr + .hub-login__form {
    border-left: 0;
    border-top: 1px solid var(--hub-line);
  }
}
</style>
