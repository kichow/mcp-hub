// 飞书扫码相关的页面文案；跳转地址里只带编码，文案在前端映射

// 扫码结果（?feishu=…）
const RESULT_TEXT: Record<string, string> = {
  applied: '已提交申请，等待管理员审批',
  pending: '申请正在审批中',
  rejected: '申请未通过，请联系管理员',
  disabled: '账号已停用，请联系管理员',
  bound: '已绑定飞书，下次可以扫码登录',
}

// 错误编码（?feishu_error=…）
const ERROR_TEXT: Record<string, string> = {
  state_mismatch: '登录已失效，请重新扫码',
  code_invalid: '二维码已过期或已使用，请重新扫码',
  no_permission: '你不在这个飞书应用的可用范围内，请联系管理员',
  feishu_unavailable: '暂时连不上飞书，请稍后再试或改用账号密码登录',
  pending_full: '待审批的申请过多，请联系管理员',
  bind_conflict: '这个飞书账号已绑定其他账号或已提交申请',
  bind_expired: '绑定已失效，请重新登录后再绑定',
  too_many_attempts: '尝试次数过多，请稍后再试',
  cancelled: '已取消飞书授权',
}

// Object.hasOwn 避免 'constructor' 这类原型属性被当成编码
export const feishuResultText = (code: string): string | null =>
  Object.hasOwn(RESULT_TEXT, code) ? RESULT_TEXT[code] : null

export const feishuErrorText = (code: string): string | null =>
  Object.hasOwn(ERROR_TEXT, code) ? ERROR_TEXT[code] : null
