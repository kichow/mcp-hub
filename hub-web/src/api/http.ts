// 统一的接口客户端：所有请求发往 /admin/api，带管理头与同源凭证
const BASE = '/admin/api'

export class ApiError extends Error {
  status: number
  code: string
  // 错误响应体原样保留，读取 remainingAttempts、retryAfterSeconds 等附加字段；响应体不是 JSON 时为空对象
  details: Record<string, unknown>

  constructor(status: number, code: string, message: string, details: Record<string, unknown> = {}) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.details = details
  }
}

type Query = Record<string, string | number | undefined | null>

let unauthorizedHandler: () => void = () => {}

// 注册未授权（401）处理函数，登录请求除外
export function setUnauthorizedHandler(handler: () => void): void {
  unauthorizedHandler = handler
}

function buildQuery(query?: Query): string {
  if (!query) return ''
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    // 空值不发送
    if (value === undefined || value === null || value === '') continue
    params.append(key, String(value))
  }
  const text = params.toString()
  return text ? `?${text}` : ''
}

export async function api<T>(
  method: 'GET' | 'POST' | 'PUT',
  path: string,
  options: { body?: unknown; query?: Query } = {},
): Promise<T> {
  const res = await fetch(`${BASE}${path}${buildQuery(options.query)}`, {
    method,
    headers: { 'X-Hub-Admin': '1', 'Content-Type': 'application/json' },
    credentials: 'same-origin',
    body: options.body === undefined ? undefined : JSON.stringify(options.body),
  })
  if (res.status === 204) return undefined as T
  if (!res.ok) {
    let code = 'HTTP_ERROR'
    let message = `请求失败（HTTP ${res.status}）`
    let details: Record<string, unknown> = {}
    try {
      const data = await res.json()
      if (data && typeof data === 'object') details = data
      if (data && typeof data.message === 'string' && data.message) message = data.message
      if (data && typeof data.error === 'string' && data.error) code = data.error
      // 细分的错误编码（如 VERSION_CONFLICT）放在 code 字段，优先于 error
      if (data && typeof data.code === 'string' && data.code) code = data.code
    } catch {
      // 响应体不是 JSON，使用默认提示
    }
    // 登录接口的 401 是凭证错误，不触发跳转
    if (res.status === 401 && path !== '/login') unauthorizedHandler()
    throw new ApiError(res.status, code, message, details)
  }
  return (await res.json()) as T
}
