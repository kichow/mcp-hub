import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, ApiError, setUnauthorizedHandler } from '../http'

function jsonResponse(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function stubFetch(res: Response | (() => Response)) {
  const fn = vi.fn(async () => (typeof res === 'function' ? res() : res))
  vi.stubGlobal('fetch', fn)
  return fn
}

async function failure(p: Promise<unknown>): Promise<ApiError> {
  try {
    await p
  } catch (e) {
    return e as ApiError
  }
  throw new Error('expected rejection')
}

afterEach(() => {
  vi.unstubAllGlobals()
  setUnauthorizedHandler(() => {})
})

describe('api', () => {
  it('sends admin header, JSON and same-origin credentials', async () => {
    const fetchMock = stubFetch(jsonResponse(200, []))
    await api('GET', '/datasources', { query: { type: 'mysql' } })
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/admin/api/datasources?type=mysql')
    const headers = init.headers as Record<string, string>
    expect(headers['X-Hub-Admin']).toBe('1')
    expect(headers['Content-Type']).toBe('application/json')
    expect(init.credentials).toBe('same-origin')
    expect(init.method).toBe('GET')
  })

  it('sends the body as JSON', async () => {
    const fetchMock = stubFetch(jsonResponse(200, {}))
    await api('POST', '/login', { body: { username: 'a', password: 'b' } })
    const init = (fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1]
    expect(init.body).toBe('{"username":"a","password":"b"}')
  })

  it('drops undefined, null and empty query params', async () => {
    const fetchMock = stubFetch(jsonResponse(200, []))
    await api('GET', '/audit', { query: { type: undefined, env: '', q: null, page: 1 } })
    expect((fetchMock.mock.calls[0] as unknown as [string])[0]).toBe('/admin/api/audit?page=1')
  })

  it('returns undefined on 204', async () => {
    stubFetch(new Response(null, { status: 204 }))
    expect(await api('POST', '/logout')).toBeUndefined()
  })

  it('throws ApiError with server code and message', async () => {
    stubFetch(jsonResponse(400, { error: 'BAD_REQUEST', message: '缺少配置 host' }))
    const err = await failure(api('POST', '/datasources'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err.status).toBe(400)
    expect(err.code).toBe('BAD_REQUEST')
    expect(err.message).toBe('缺少配置 host')
  })

  it('falls back to a generic message when body is not JSON', async () => {
    stubFetch(new Response('Bad Gateway', { status: 502 }))
    const err = await failure(api('GET', '/me'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err.status).toBe(502)
    expect(err.message).toBe('请求失败（HTTP 502）')
  })

  it('calls the unauthorized handler on 401 except for login', async () => {
    const handler = vi.fn()
    setUnauthorizedHandler(handler)
    stubFetch(() => jsonResponse(401, { error: 'UNAUTHORIZED', message: '未登录' }))
    await expect(api('GET', '/me')).rejects.toBeInstanceOf(ApiError)
    expect(handler).toHaveBeenCalledTimes(1)

    handler.mockClear()
    stubFetch(() => jsonResponse(401, { error: 'UNAUTHORIZED', message: '用户名或密码错误' }))
    const err = await failure(api('POST', '/login', { body: {} }))
    expect(handler).not.toHaveBeenCalled()
    expect(err).toBeInstanceOf(ApiError)
    expect(err.message).toBe('用户名或密码错误')
  })

  it('H3: takes the error code from the body code field before error', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(
      JSON.stringify({ error: 'CONFLICT', code: 'VERSION_CONFLICT', message: '数据源已被他人修改' }),
      { status: 409, headers: { 'Content-Type': 'application/json' } },
    )))
    const e = await api('PUT', '/datasources/1').catch((x) => x)
    expect(e).toMatchObject({ status: 409, code: 'VERSION_CONFLICT', message: '数据源已被他人修改' })
    vi.unstubAllGlobals()
  })

  it('keeps the whole error body as details (remainingAttempts, retryAfterSeconds)', async () => {
    stubFetch(jsonResponse(401, { error: 'UNAUTHORIZED', message: '用户名或密码错误', remainingAttempts: 2 }))
    const err = await failure(api('POST', '/login', { body: {} }))
    expect(err.details.remainingAttempts).toBe(2)

    stubFetch(jsonResponse(429, { error: 'TOO_MANY_ATTEMPTS', message: '登录失败次数过多', retryAfterSeconds: 300 }))
    const locked = await failure(api('POST', '/login', { body: {} }))
    expect(locked.code).toBe('TOO_MANY_ATTEMPTS')
    expect(locked.details.retryAfterSeconds).toBe(300)
  })

  it('details is empty when the body is not JSON', async () => {
    stubFetch(new Response('Bad Gateway', { status: 502 }))
    const err = await failure(api('GET', '/me'))
    expect(err.details).toEqual({})
  })
})
