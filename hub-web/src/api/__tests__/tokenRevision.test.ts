import { afterEach, expect, it, vi } from 'vitest'
import { setTokenAdmin, setTokenEnabled, updateToken } from '../admin'

afterEach(() => vi.unstubAllGlobals())

it.each(['R1+/=&', undefined])('sends a token revision only when supplied (%s)', async (revision) => {
  const calls: Array<[string, string, unknown]> = []
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push([init.method!, url, init.body ? JSON.parse(String(init.body)) : undefined])
    return new Response(null, { status: 204 })
  })
  await updateToken(7, { userName: '甲', revision })
  await setTokenAdmin(7, null, revision)
  await setTokenEnabled(7, true, revision)
  await setTokenEnabled(7, false, revision)
  const query = revision ? '?revision=R1%2B%2F%3D%26' : ''
  expect(calls).toStrictEqual([
    ['PUT', '/admin/api/tokens/7', revision ? { userName: '甲', revision } : { userName: '甲' }],
    ['PUT', '/admin/api/tokens/7/admin', revision ? { adminId: null, revision } : { adminId: null }],
    ['POST', '/admin/api/tokens/7/enable' + query, undefined],
    ['POST', '/admin/api/tokens/7/disable' + query, undefined],
  ])
})
