import { ElMessage } from 'element-plus'
import { ApiError } from '../api/http'

// 接口错误显示服务端消息，其他错误（如网络异常）显示中文兜底，不暴露英文原文
export function errorMessage(e: unknown): string {
  return e instanceof ApiError ? e.message : '请求失败，请检查网络后重试'
}

// 弹出错误提示；401 由未授权处理函数统一提示并跳转，这里不重复弹
// 相同内容的提示合并成一条并显示次数，避免网络断开时几个请求各弹一条叠在一起
export function notifyError(e: unknown): void {
  if (e instanceof ApiError && e.status === 401) return
  ElMessage.error({ message: errorMessage(e), grouping: true })
}

// 乐观锁冲突的统一提示
export const CONFLICT_TEXT = '已被他人修改，请刷新后重试'

// 409 的结论：version 为确认的版本冲突（服务端带 VERSION_CONFLICT 编码）；
// unknown 为未带编码的 409（编码重复、唯一索引冲突等也是 409），提示用服务端原话；none 为其他错误
export type ConflictKind = 'version' | 'unknown' | 'none'

export function conflictKind(e: unknown): ConflictKind {
  if (!(e instanceof ApiError) || e.status !== 409) return 'none'
  return e.code === 'VERSION_CONFLICT' ? 'version' : 'unknown'
}

// 登录或改密码失败时服务端给出的剩余尝试次数；没有这个字段时返回 null
export function remainingAttempts(e: unknown): number | null {
  if (!(e instanceof ApiError)) return null
  const n = e.details.remainingAttempts
  return typeof n === 'number' && Number.isFinite(n) ? Math.max(0, Math.floor(n)) : null
}

// 被锁定时还要等几分钟，向上取整、至少 1 分钟；不是 TOO_MANY_ATTEMPTS 或没带秒数时返回 null
export function retryAfterMinutes(e: unknown): number | null {
  if (!(e instanceof ApiError) || e.code !== 'TOO_MANY_ATTEMPTS') return null
  const s = e.details.retryAfterSeconds
  return typeof s === 'number' && Number.isFinite(s) ? Math.max(1, Math.ceil(s / 60)) : null
}
