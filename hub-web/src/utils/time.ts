const pad = (n: number) => String(n).padStart(2, '0')

// 带 Z 的 ISO 时间按浏览器本地时区显示，空值显示 -
export function formatTime(iso: string | null | undefined): string {
  if (!iso) return '-'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ` +
    `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

// 提交给后端的时间一律是带 Z 的 ISO-8601
export function toIsoUtc(d: Date): string {
  return d.toISOString()
}

const HOUR_MS = 60 * 60 * 1000
const DAY_MS = 24 * HOUR_MS

// 本地日期的零点，用来判断「今天」「昨天」
function startOfDay(d: Date): number {
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
}

// 账号菜单第一行：「登录于 今天 09:12，12 小时后需重新登录」；时间缺失或无法解析时返回空串
export function formatLoginInfo(
  loginAt: string | null | undefined,
  sessionExpiresAt: string | null | undefined,
  now: Date = new Date(),
): string {
  if (!loginAt || !sessionExpiresAt) return ''
  const login = new Date(loginAt)
  const expires = new Date(sessionExpiresAt)
  if (Number.isNaN(login.getTime()) || Number.isNaN(expires.getTime())) return ''

  const days = Math.round((startOfDay(now) - startOfDay(login)) / DAY_MS)
  const day = days === 0 ? '今天' : days === 1 ? '昨天' : `${login.getMonth() + 1}月${login.getDate()}日`
  const head = `登录于 ${day} ${pad(login.getHours())}:${pad(login.getMinutes())}`

  const leftMs = expires.getTime() - now.getTime()
  if (leftMs <= 0) return `${head}，会话已到期，请重新登录`
  // 不足 1 小时按分钟（向上取整）显示，否则按整小时向下取，不会出现「0 小时」
  const left = leftMs < HOUR_MS ? `${Math.ceil(leftMs / 60000)} 分钟` : `${Math.floor(leftMs / HOUR_MS)} 小时`
  return `${head}，${left}后需重新登录`
}
