import { ElMessage } from 'element-plus'
import { createRouter, createWebHashHistory, type RouteLocationNormalized, type RouterHistory } from 'vue-router'
import { me } from './api/admin'
import { ApiError, setUnauthorizedHandler } from './api/http'
import { account, boot } from './session'
import { errorMessage } from './utils/errors'
import LoginView from './views/LoginView.vue'
import MainLayout from './layouts/MainLayout.vue'

export function createAppRouter(history: RouterHistory = createWebHashHistory()) {
  const router = createRouter({
    history,
    routes: [
      { path: '/login', component: LoginView },
      {
        path: '/',
        component: MainLayout,
        redirect: '/datasources',
        children: [
          // 各页面懒加载，首屏只下载登录页和布局
          { path: 'datasources', component: () => import('./views/datasource/DatasourceListView.vue') },
          { path: 'tokens', component: () => import('./views/token/TokenListView.vue') },
          { path: 'audit', component: () => import('./views/audit/AuditListView.vue') },
          // 只有管理员能进；成员在路由守卫里被带回数据源页
          { path: 'admins', component: () => import('./views/admin/AdminListView.vue'), meta: { adminOnly: true } },
        ],
      },
    ],
  })

  // 是否已确认登录；进入登录页时清除（连同 account.me）
  let authed = false

  // 管理员专属页面对成员改为 replace 到数据源页，回退时不会再回到被拒的地址
  const allowed = (to: RouteLocationNormalized) =>
    !to.meta.adminOnly || account.me?.role === 'ADMIN' ? true : { path: '/datasources', replace: true }

  router.beforeEach(async (to) => {
    if (to.path === '/login') {
      authed = false
      account.me = null
      return true
    }
    if (authed) return allowed(to)
    boot.checking = true
    try {
      // 结果留给布局里的账号菜单用，不再另外请求
      account.me = await me()
      authed = true
      return allowed(to)
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        return { path: '/login', query: { redirect: to.fullPath } }
      }
      // 服务端出错或网络不通：显示错误页和「重试」，不留白屏
      boot.error = `无法确认登录状态：${errorMessage(e)}`
      boot.retryPath = to.fullPath
      boot.reload = false
      return false
    } finally {
      boot.checking = false
    }
  })

  // 任何一次导航成功都说明已恢复，清掉错误页（例如用户没点「重试」而是直接改了地址）
  router.afterEach((_to, _from, failure) => {
    if (!failure) boot.error = ''
  })

  // 兜底：守卫抛错、页面分包加载失败（常见于平台升级后旧页面里的分包已不存在）都在这里显示错误页，重试时刷新整页
  router.onError((err, to) => {
    console.error(err)
    boot.error = '页面加载失败，可能是平台刚升级，请刷新页面后重试'
    boot.retryPath = to?.fullPath ?? '/'
    boot.reload = true
  })

  // 使用中收到 401：只跳转一次，已在登录页或正在跳转时忽略
  let redirecting = false
  setUnauthorizedHandler(() => {
    authed = false
    const current = router.currentRoute.value
    // 首次进入页面时还没有完成任何导航，由路由守卫负责跳到登录页，这里不提示"已过期"
    if (current.matched.length === 0) return
    if (redirecting || current.path === '/login') return
    redirecting = true
    ElMessage.error('登录已过期，请重新登录')
    router
      .replace({ path: '/login', query: { redirect: current.fullPath } })
      .catch(() => {})
      .finally(() => {
        redirecting = false
      })
  })

  return router
}
