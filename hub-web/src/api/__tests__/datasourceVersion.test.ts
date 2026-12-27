import { afterEach, expect, it, vi } from 'vitest'
import { setDatasourceEnabled } from '../admin'

afterEach(() => vi.unstubAllGlobals())

it('uses the version shown in the list for both datasource actions', async () => {
  const requests: string[] = []
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    requests.push(`${init.method} ${url}`)
    return new Response(null, { status: 204 })
  })
  await setDatasourceEnabled(7, true, 12)
  await setDatasourceEnabled(7, false, 13)
  expect(requests).toEqual([
    'POST /admin/api/datasources/7/enable?version=12',
    'POST /admin/api/datasources/7/disable?version=13',
  ])
})
