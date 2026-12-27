import { reactive } from 'vue'
import type { Me } from './api/types'

// 进入页面的状态：路由守卫和 router.onError 写入，App.vue 据此显示加载提示或错误页
export const boot = reactive({
  // 正在向服务端确认登录状态
  checking: false,
  // 进入页面失败的原因，非空时显示错误页
  error: '',
  // 点「重试」时要进入的地址
  retryPath: '',
  // 页面资源加载失败（如平台升级后旧的分包已不存在），重试需要刷新整页
  reload: false,
})

// 当前登录的管理员：路由守卫确认登录时写入，布局里的账号菜单直接读，首屏只请求一次 /me。
// 进入登录页（退出、改密码后、会话过期）时清空，重新登录后由守卫重新获取
export const account = reactive({
  me: null as Me | null,
  // 待审批的飞书申请数：导航角标读它；布局在路由切换时刷新，「管理员」页每次加载列表后写回，操作后角标立即变化
  pending: 0,
})
