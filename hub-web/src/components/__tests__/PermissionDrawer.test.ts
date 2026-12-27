import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { ApiError } from '../../api/http'
import { deferred } from '../../__tests__/deferred'
import { loki, mysql, nacos, skywalking, tempo, view, xxljob } from '../../views/datasource/__tests__/fixtures'

const api = vi.hoisted(() => ({
  listDatasources: vi.fn(),
  listConnectors: vi.fn(),
  getPermissions: vi.fn(),
  getMyPermissions: vi.fn(),
  putPermissions: vi.fn(),
  getDatasourceSchemas: vi.fn(),
}))
vi.mock('../../api/admin', () => api)

import PermissionDrawer from '../PermissionDrawer.vue'

const redis = { ...nacos, type: 'redis', displayName: 'Redis', toolGroup: 'redis' }
const dm = { ...mysql, type: 'dm', displayName: '达梦' }
const clickhouse = { ...mysql, type: 'clickhouse', displayName: 'ClickHouse', supportsWrite: false, schemaCaseSensitive: true }

async function mountDrawer(props: Record<string, unknown> = {}) {
  const wrapper = mount(PermissionDrawer, {
    props: { modelValue: true, subjectType: 'ADMIN', subjectId: 5, subjectName: '张三', title: '数据权限 - 张三', ...props },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

type W = Awaited<ReturnType<typeof mountDrawer>>
const block = (id: number) => document.body.querySelector<HTMLElement>(`[data-ds="${id}"]`)!
function box(id: number, text: string): HTMLInputElement {
  const el = [...block(id).querySelectorAll('.el-checkbox')].find((x) => x.textContent?.trim() === text)
  if (!el) throw new Error('找不到复选框 ' + text)
  return el.querySelector('input') as HTMLInputElement
}
async function click(el: HTMLElement) {
  el.click()
  await flushPromises()
}
function button(text: string): HTMLButtonElement {
  const b = [...document.body.querySelectorAll('button')].find((x) => x.textContent?.replace(/\s/g, '') === text)
  if (!b) throw new Error('找不到按钮 ' + text)
  return b as HTMLButtonElement
}
const hasButton = (text: string) =>
  [...document.body.querySelectorAll('button')].some((x) => x.textContent?.replace(/\s/g, '') === text)
// 某个数据源上的多选框：kind 为 read 或 write
const select = (w: W, id: number, kind: 'read' | 'write') =>
  w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes(`${kind}-schemas-${id}`))!
const optionValues = (w: W, id: number, kind: 'read' | 'write') =>
  select(w, id, kind).findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))

describe('PermissionDrawer', () => {
  beforeEach(() => {
    Object.values(api).forEach((m) => m.mockReset())
    document.body.innerHTML = ''
    api.listConnectors.mockResolvedValue([mysql, nacos, redis, dm, loki, clickhouse])
    api.listDatasources.mockResolvedValue([
      view({ id: 7, code: 'orders', name: '订单库', env: 'pre', config: { allowedSchemas: 'shop,log' } }),
      view({ id: 8, code: 'cache', name: '缓存', type: 'redis', env: 'test' }),
    ])
    api.getPermissions.mockResolvedValue({ version: 3, items: [] })
    api.putPermissions.mockResolvedValue(undefined)
  })

  it('loads the permissions of the subject and lists one block per datasource', async () => {
    await mountDrawer()
    expect(api.getPermissions).toHaveBeenCalledWith('ADMIN', 5)
    expect(document.body.textContent).toContain('数据权限 - 张三')
    expect(block(7).textContent).toContain('orders')
    expect(block(8).textContent).toContain('缓存')
  })

  it('blocks a partial replacement until the datasource list covers every grant', async () => {
    const grant = { datasourceId: 9, statements: ['SELECT'], readSchemas: ['shop'], writeSchemas: [], allowUnconditional: false }
    api.getPermissions.mockResolvedValue({ version: 9, items: [grant] })
    await mountDrawer()
    expect(button('保存').disabled).toBe(true)
    expect(document.body.textContent).toContain('已授权的数据源')
    await click(button('保存'))
    expect(api.putPermissions).not.toHaveBeenCalled()

    api.listDatasources.mockResolvedValue([view(), view({ id: 9, code: 'new_db' })])
    await click(button('刷新'))
    expect(box(9, '授权').checked).toBe(true)
    await click(box(7, '授权'))
    await click(button('保存'))
    expect(api.putPermissions.mock.calls[0][2]).toEqual({
      version: 9, items: [{ ...grant, datasourceId: 7, readSchemas: [] }, grant],
    })
  })

  it('cannot silently clear a stored scope when the connector metadata is missing', async () => {
    api.listDatasources.mockResolvedValue([view(), view({ id: 9, code: 'jobs', type: 'xxljob' })])
    const grant = { datasourceId: 9, statements: [], readSchemas: ['pay-'], writeSchemas: [], allowUnconditional: false }
    api.getPermissions.mockResolvedValue({ version: 4, items: [grant] })
    await mountDrawer()
    expect(button('保存').disabled).toBe(true)
    expect(document.body.textContent).toContain('jobs')
    await click(button('保存'))
    expect(api.putPermissions).not.toHaveBeenCalled()

    api.listConnectors.mockResolvedValue([mysql, xxljob])
    await click(button('刷新'))
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, { version: 4, items: [grant] })
  })

  it('the write schemas only appear once a write statement is ticked', async () => {
    await mountDrawer()
    await click(box(7, '授权'))
    expect(block(7).textContent).toContain('可查的库')
    expect(block(7).textContent).not.toContain('可改的库')
    await click(box(7, 'UPDATE'))
    expect(block(7).textContent).toContain('可改的库')
  })

  it('ticking authorization defaults to SELECT', async () => {
    await mountDrawer()
    await click(box(7, '授权'))
    expect(box(7, 'SELECT').checked).toBe(true)
    expect(box(7, 'UPDATE').checked).toBe(false)
  })

  it('blocks saving when a write statement is ticked without write schemas', async () => {
    await mountDrawer()
    await click(box(7, '授权'))
    await click(box(7, 'UPDATE'))
    expect(button('保存').disabled).toBe(true)
    expect(block(7).textContent).toContain('请选择可改的库')
  })

  it('blocks saving when authorized with no statement at all', async () => {
    await mountDrawer()
    await click(box(7, '授权'))
    await click(box(7, 'SELECT'))
    expect(button('保存').disabled).toBe(true)
    expect(block(7).textContent).toContain('请至少选择一种语句')
  })

  it('unticking the last write statement clears the write schemas and the unconditional switch', async () => {
    api.getPermissions.mockResolvedValue({
      version: 3,
      items: [{ datasourceId: 7, statements: ['SELECT', 'UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: true }],
    })
    await mountDrawer()
    await click(box(7, 'UPDATE'))
    expect(block(7).textContent).not.toContain('可改的库')
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 7, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false }],
    })
  })

  it('the unconditional switch is only usable with UPDATE or DELETE', async () => {
    await mountDrawer()
    await click(box(7, '授权'))
    const sw = () => block(7).querySelector('.el-switch') as HTMLElement
    expect(sw().classList.contains('is-disabled')).toBe(true)
    await click(box(7, 'INSERT'))
    expect(sw().classList.contains('is-disabled')).toBe(true)
    await click(box(7, 'DELETE'))
    expect(sw().classList.contains('is-disabled')).toBe(false)
  })

  it('a redis row has only the authorization box and saves with empty fields', async () => {
    await mountDrawer()
    expect(block(8).querySelectorAll('.el-checkbox')).toHaveLength(1)
    await click(box(8, '授权'))
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 8, statements: [], readSchemas: [], writeSchemas: [], allowUnconditional: false }],
    })
  })

  it.each([loki, tempo, skywalking])('shows the $type scope and saves a read-only grant', async (connector) => {
    api.listConnectors.mockResolvedValue([loki, tempo, skywalking])
    api.listDatasources.mockResolvedValue([view({ id: 9, code: 'obs', name: '监控', type: connector.type })])
    await mountDrawer()
    await click(box(9, '授权'))
    expect(block(9).textContent).toContain(connector.notice)
    expect(block(9).querySelectorAll('.el-checkbox')).toHaveLength(1)
    expect(block(9).querySelector('.el-select')).toBeNull()
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 9, statements: [], readSchemas: [], writeSchemas: [], allowUnconditional: false }],
    })
  })

  it('keeps distinct ClickHouse database names and offers only read permissions', async () => {
    api.listDatasources.mockResolvedValue([view({
      id: 9, type: 'clickhouse', config: { defaultSchema: 'default', allowedSchemas: 'Sales,sales,Sales' },
    })])
    const w = await mountDrawer()
    await click(box(9, '授权'))
    expect(block(9).textContent).toContain('库名区分大小写')
    expect(optionValues(w, 9, 'read')).toEqual(['Sales', 'sales'])
    expect(block(9).textContent).not.toMatch(/UPDATE|INSERT|DELETE|可改的库|系统库/)
    select(w, 9, 'read').vm.$emit('update:modelValue', ['Sales', 'sales'])
    await click(button('保存'))
    expect(api.putPermissions.mock.calls[0][2].items[0].readSchemas).toEqual(['Sales', 'sales'])
  })

  it('a dm datasource has no write statement boxes', async () => {
    api.listDatasources.mockResolvedValue([view({ id: 9, code: 'legacy', name: '达梦库', type: 'dm' })])
    await mountDrawer()
    await click(box(9, '授权'))
    expect(box(9, 'SELECT')).toBeTruthy()
    expect(() => box(9, 'UPDATE')).toThrow()
  })

  it('candidates start from the datasource config; 从数据库读取 keeps the allowed ones', async () => {
    api.getDatasourceSchemas.mockResolvedValue(['shop', 'audit'])
    const w = await mountDrawer()
    await click(box(7, '授权'))
    expect(optionValues(w, 7, 'read')).toEqual(['shop', 'log'])
    const readBtn = [...block(7).querySelectorAll('button')].find((b) => b.textContent?.includes('从数据库读取'))!
    await click(readBtn as HTMLElement)
    expect(api.getDatasourceSchemas).toHaveBeenCalledWith(7)
    // 配了允许的库，读到的库名只留允许范围内的
    expect(optionValues(w, 7, 'read')).toEqual(['shop', 'log'])
  })

  it('tracks simultaneous schema requests per datasource and prevents duplicate reads', async () => {
    api.listDatasources.mockResolvedValue([view(), view({ id: 9, code: 'second' })])
    const first = deferred<string[]>()
    const second = deferred<string[]>()
    api.getDatasourceSchemas.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
    const w = await mountDrawer()
    const read = (id: number) => block(id).querySelector<HTMLButtonElement>('button.el-button')!
    for (const id of [7, 9]) {
      await click(box(id, '授权'))
      await click(read(id))
    }
    expect(read(7).disabled).toBe(true)
    expect(read(9).disabled).toBe(true)
    await click(read(7))
    expect(api.getDatasourceSchemas).toHaveBeenCalledTimes(2)
    second.resolve(['orders'])
    await flushPromises()
    expect(read(7).disabled).toBe(true)
    expect(read(9).disabled).toBe(false)
    first.resolve(['first'])
    await flushPromises()
    expect(optionValues(w, 7, 'read')).toEqual(['first'])
    expect(optionValues(w, 9, 'read')).toEqual(['orders'])
  })

  it('keeps the submitted permission draft stable until a save completes', async () => {
    const old = deferred()
    api.putPermissions.mockReturnValueOnce(old.promise)
    await mountDrawer()
    await click(box(7, '授权'))
    await click(button('保存'))
    expect(box(7, 'SELECT').disabled).toBe(true)
    expect(box(8, '授权').disabled).toBe(true)
    expect(button('从数据库读取').disabled).toBe(true)
    expect(button('取消').disabled).toBe(false)
    old.reject(new ApiError(409, 'VERSION_CONFLICT', '权限已修改'))
    await flushPromises()
    expect(box(7, 'SELECT').disabled).toBe(false)
    expect(box(7, 'SELECT').checked).toBe(true)
    expect(button('刷新').disabled).toBe(false)
  })

  it('with allowedSchemas configured, free input is off and fetched names are limited to it', async () => {
    api.getDatasourceSchemas.mockResolvedValue(['shop', 'audit', 'LOG'])
    const w = await mountDrawer()
    await click(box(7, '授权'))
    expect(select(w, 7, 'read').props('allowCreate')).toBe(false)
    const readBtn = [...block(7).querySelectorAll('button')].find((b) => b.textContent?.includes('从数据库读取'))!
    await click(readBtn as HTMLElement)
    expect(optionValues(w, 7, 'read')).toEqual(['shop', 'log'])
  })

  it('deduplicates ASCII schema case variants without losing distinct Unicode names', async () => {
    api.listDatasources.mockResolvedValue([view({ id: 7, config: { allowedSchemas: 'kpi,KPI,KPI' } })])
    const w = await mountDrawer()
    await click(box(7, '授权'))
    expect(optionValues(w, 7, 'read')).toEqual(['kpi', 'KPI'])
  })

  it('without allowedSchemas free input stays on', async () => {
    api.listDatasources.mockResolvedValue([view({ id: 7, code: 'orders', name: '订单库', config: {} })])
    const w = await mountDrawer()
    await click(box(7, '授权'))
    expect(select(w, 7, 'read').props('allowCreate')).toBe(true)
  })

  it('saves the chosen schemas; write schemas must be among the read schemas', async () => {
    const w = await mountDrawer()
    await click(box(7, '授权'))
    await click(box(7, 'DELETE'))
    select(w, 7, 'read').vm.$emit('update:modelValue', ['shop', 'log'])
    await flushPromises()
    select(w, 7, 'write').vm.$emit('update:modelValue', ['shop'])
    await flushPromises()
    expect(optionValues(w, 7, 'write')).toEqual(['shop', 'log'])
    // 收窄可查的库，可改的库里超出的跟着去掉
    select(w, 7, 'read').vm.$emit('update:modelValue', ['log'])
    await flushPromises()
    expect(block(7).textContent).toContain('请选择可改的库')
    select(w, 7, 'write').vm.$emit('update:modelValue', ['log'])
    await flushPromises()
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 7, datasourceVersion: 1, statements: ['SELECT', 'DELETE'], readSchemas: ['log'], writeSchemas: ['log'], allowUnconditional: false }],
    })
  })

  describe('production datasource', () => {
    beforeEach(() => {
      api.listDatasources.mockResolvedValue([view({ id: 7, code: 'orders', name: '订单库', env: 'prod' })])
    })
    async function tickDelete(w: W) {
      await click(box(7, '授权'))
      await click(box(7, 'DELETE'))
      select(w, 7, 'write').vm.$emit('update:modelValue', ['shop'])
      await flushPromises()
    }

    it('cancel in the confirmation does not save', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
      const w = await mountDrawer()
      await tickDelete(w)
      await click(button('保存'))
      expect(confirm.mock.calls[0][0]).toBe('将允许 张三 在生产库 orders 执行写操作，确定吗？')
      expect(api.putPermissions).not.toHaveBeenCalled()
      confirm.mockRestore()
    })

    it('confirm saves', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
      const w = await mountDrawer()
      await tickDelete(w)
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledTimes(1)
      confirm.mockRestore()
    })

    it('pins each expanded write to its own version and asks once per production database', async () => {
      const first = deferred<'confirm'>()
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValueOnce(first.promise as never)
        .mockResolvedValue('confirm' as never)
      try {
        api.listDatasources.mockResolvedValue([
          view({ id: 7, version: 8, code: 'shop', env: 'prod' }),
          view({ id: 9, version: 12, code: 'stats', env: 'prod' }),
          view({ id: 10, version: 4, code: 'logs', env: 'test' }),
          view({ id: 11, version: 15, code: 'dev', env: 'prod' }),
        ])
        const granted = (datasourceId: number) => ({
          datasourceId, statements: ['SELECT', 'UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false,
        })
        api.getPermissions.mockResolvedValue({ version: 5, items: [7, 9, 10, 11].map(granted) })
        const w = await mountDrawer()
        await click(box(7, 'DELETE'))
        await click(block(7).querySelector('.el-switch') as HTMLElement)
        await click(block(9).querySelector('.el-switch') as HTMLElement)
        select(w, 10, 'write').vm.$emit('update:modelValue', ['shop', 'log'])
        await click(box(11, 'UPDATE'))
        await click(button('保存'))
        await click(button('保存'))
        expect(confirm).toHaveBeenCalledTimes(1)
        expect(api.putPermissions).not.toHaveBeenCalled()
        first.resolve('confirm')
        await flushPromises()
        expect(confirm.mock.calls.map((c) => c[0])).toEqual([expect.stringContaining('shop'), expect.stringContaining('stats')])
        expect(api.putPermissions).toHaveBeenCalledTimes(1)
        expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
          version: 5,
          items: [
            { ...granted(7), statements: ['SELECT', 'UPDATE', 'DELETE'], allowUnconditional: true, datasourceVersion: 8 },
            { ...granted(9), allowUnconditional: true, datasourceVersion: 12 },
            { ...granted(10), writeSchemas: ['shop', 'log'], datasourceVersion: 4 },
            { ...granted(11), statements: ['SELECT'], writeSchemas: [] },
          ],
        })
      } finally {
        confirm.mockRestore()
      }
    })

    it('no confirmation when only reading, or when the write permission was already there', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
      api.getPermissions.mockResolvedValue({
        version: 1,
        items: [{ datasourceId: 7, statements: ['SELECT', 'DELETE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }],
      })
      await mountDrawer()
      await click(button('保存'))
      expect(confirm).not.toHaveBeenCalled()
      expect(api.putPermissions).toHaveBeenCalledTimes(1)
      confirm.mockRestore()
    })

    it.each([
      { schemas: ['shop', 'orders'], sensitive: false, asks: true },
      { schemas: ['SHOP'], sensitive: true, asks: true },
      { schemas: ['SHOP'], sensitive: false, asks: false },
    ])('checks newly writable schemas with the connector case rule $schemas / $sensitive', async ({ schemas, sensitive, asks }) => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
      api.listConnectors.mockResolvedValue([{ ...mysql, schemaCaseSensitive: sensitive }])
      api.getPermissions.mockResolvedValue({
        version: 1,
        items: [{ datasourceId: 7, statements: ['UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }],
      })
      const w = await mountDrawer()
      select(w, 7, 'write').vm.$emit('update:modelValue', schemas)
      await flushPromises()
      await click(button('保存'))
      expect(confirm).toHaveBeenCalledTimes(asks ? 1 : 0)
      expect(api.putPermissions).toHaveBeenCalledTimes(asks ? 0 : 1)
      confirm.mockRestore()
    })

    it.each([undefined, 'shop, \u3000shop'])('confirms distinct Unicode schema names in prod with allowlist %s', async (allowedSchemas) => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
      try {
        const names = ['shop', '\u3000shop']
        const grant = { datasourceId: 7, statements: ['UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }
        api.listDatasources.mockResolvedValue([view({ env: 'prod', version: 12, config: allowedSchemas ? { allowedSchemas } : {} })])
        api.getPermissions.mockResolvedValue({ version: 5, items: [grant] })
        api.getDatasourceSchemas.mockResolvedValue(names)
        const w = await mountDrawer()
        await click(button('从数据库读取'))
        expect(optionValues(w, 7, 'write')).toEqual(names)
        select(w, 7, 'write').vm.$emit('update:modelValue', names)
        await flushPromises()
        await click(button('保存'))
        expect(confirm).toHaveBeenCalledTimes(1)
        expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
          version: 5, items: [{ ...grant, writeSchemas: names, datasourceVersion: 12 }],
        })
      } finally {
        confirm.mockRestore()
      }
    })

    it('will not save a new subject using a pending confirmation for the previous subject', async () => {
      let approve!: () => void
      const approval = new Promise<'confirm'>((resolve) => { approve = () => resolve('confirm') })
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValue(approval as never)
      const w = await mountDrawer()
      await tickDelete(w)
      await click(button('保存'))
      await w.setProps({ subjectId: 6, subjectName: '李四' })
      await flushPromises()
      approve()
      await flushPromises()
      expect(api.putPermissions).not.toHaveBeenCalled()
      confirm.mockRestore()
    })

    it('does not submit permissions when the drawer is unmounted during confirmation', async () => {
      const approval = deferred<'confirm'>()
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockReturnValue(approval.promise as never)
      try {
        const w = await mountDrawer()
        await tickDelete(w)
        await click(button('保存'))
        expect(confirm).toHaveBeenCalledOnce()
        w.unmount()
        approval.resolve('confirm')
        await flushPromises()
        expect(api.putPermissions).not.toHaveBeenCalled()
      } finally {
        confirm.mockRestore()
      }
    })

    it('does not close another subject when an earlier save finishes', async () => {
      let finish!: () => void
      api.putPermissions.mockReturnValue(new Promise<void>((resolve) => { finish = resolve }))
      const w = await mountDrawer()
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledTimes(1)
      await w.setProps({ subjectId: 6 })
      await flushPromises()
      finish()
      await flushPromises()
      expect(w.emitted('saved')).toHaveLength(1)
      expect(w.emitted('update:modelValue')).toBeUndefined()
      expect(button('保存').disabled).toBe(false)
    })

    it('turning on the unconditional switch also asks', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
      api.getPermissions.mockResolvedValue({
        version: 1,
        items: [{ datasourceId: 7, statements: ['SELECT', 'DELETE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }],
      })
      await mountDrawer()
      await click(block(7).querySelector('.el-switch') as HTMLElement)
      await click(button('保存'))
      expect(confirm).toHaveBeenCalledTimes(1)
      expect(api.putPermissions).not.toHaveBeenCalled()
      confirm.mockRestore()
    })
  })

  describe('system schemas', () => {
    const sw = () => block(9).querySelector<HTMLElement>('[aria-label="可查系统库 perf"]')?.closest<HTMLElement>('.el-switch')
    beforeEach(() => {
      api.listDatasources.mockResolvedValue([
        view({ id: 7, code: 'orders', name: '订单库', env: 'pre', config: { allowedSchemas: 'shop,log' } }),
        view({ id: 9, code: 'perf', name: '排查库', env: 'pre', config: { allowSystemSchemas: 'true' } }),
      ])
    })

    it('the switch only appears on datasources that allow system schemas', async () => {
      await mountDrawer()
      await click(box(7, '授权'))
      await click(box(9, '授权'))
      expect(block(7).textContent).not.toContain('可查系统库')
      expect(block(9).textContent).toContain('可查系统库')
    })

    it('saves the switch only for datasources that allow it', async () => {
      await mountDrawer()
      await click(box(7, '授权'))
      await click(box(9, '授权'))
      await click(sw()!)
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
        version: 3,
        items: [
          { datasourceId: 7, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false },
          { datasourceId: 9, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false, readSystemSchemas: true },
        ],
      })
    })

    it('a stored flag is dropped once the datasource closes the switch', async () => {
      api.listDatasources.mockResolvedValue([view({ id: 9, code: 'perf', name: '排查库', env: 'pre', config: {} })])
      api.getPermissions.mockResolvedValue({
        version: 3,
        items: [{ datasourceId: 9, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false, readSystemSchemas: true }],
      })
      await mountDrawer()
      expect(block(9).textContent).not.toContain('可查系统库')
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
        version: 3,
        items: [{ datasourceId: 9, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false }],
      })
    })

    it('mine mode shows the switch disabled', async () => {
      api.getMyPermissions.mockResolvedValue({
        version: 1,
        items: [{ datasourceId: 9, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false, readSystemSchemas: true }],
      })
      await mountDrawer({ mine: true, subjectId: null })
      expect(sw()!.classList.contains('is-disabled')).toBe(true)
      expect(sw()!.classList.contains('is-checked')).toBe(true)
    })
  })

  it('applies XXL-JOB executor scope to jobs and logs without granting SQL privileges', async () => {
    api.listConnectors.mockResolvedValue([xxljob])
    api.listDatasources.mockResolvedValue([
      view({ id: 12, code: 'scheduler', name: '定时任务', type: 'xxljob',
        config: { allowedAppNamePrefixes: 'pay_,orders-', allowHandleMessage: 'true' } }),
    ])
    const w = await mountDrawer()
    await click(box(12, '授权'))
    expect(block(12).textContent).toContain('执行器 AppName 前缀')
    expect(block(12).textContent).toContain('已开启执行结果消息')
    expect(block(12).textContent).not.toContain('dataId')
    expect(block(12).textContent).not.toContain('SELECT')
    const select = w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes('key-prefixes-12'))!
    expect(select.props('placeholder')).toBe('留空沿用数据源的执行器范围')
    expect(select.findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))).toEqual(['pay_', 'orders-'])
    for (const prefix of ['Pay_', 'pay_%', 'pay_*', 'pay', 'admin-']) {
      select.vm.$emit('update:modelValue', [prefix])
      await flushPromises()
      expect(button('保存').disabled, prefix).toBe(true)
    }
    select.vm.$emit('update:modelValue', ['pay_sub'])
    await flushPromises()
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 12, statements: [], readSchemas: ['pay_sub'], writeSchemas: [], allowUnconditional: false }],
    })
  })

  it('offers only configured Kafka topic prefixes and saves a narrower grant', async () => {
    const kafka = {
      ...nacos, type: 'kafka', displayName: 'Kafka', toolGroup: 'kafka', prefixTarget: 'topic',
      prefixRule: { allowed: '[a-zA-Z0-9._-]{1,249}', excluded: '^__', reservedNames: [], message: '主题前缀错误' },
    }
    api.listConnectors.mockResolvedValue([kafka])
    api.listDatasources.mockResolvedValue([
      view({ id: 8, code: 'bus', name: '消息', type: 'kafka', config: {
        allowedTopicPrefixes: 'pay.,orders.', allowedGroupPrefixes: 'billing-', allowMessageRead: 'true',
      } }),
    ])
    const w = await mountDrawer()
    await click(box(8, '授权'))
    expect(block(8).textContent).toContain('可查主题前缀')
    expect(block(8).textContent).toContain('已开启消息读取')
    expect(block(8).textContent).toContain('billing-')
    const select = w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes('key-prefixes-8'))!
    expect(select.findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))).toEqual(['pay.', 'orders.'])
    for (const prefix of ['Pay.', 'pay.*', 'pay.foo/bar', 'pay.订单', '__internal']) {
      select.vm.$emit('update:modelValue', [prefix])
      await flushPromises()
      expect(button('保存').disabled, prefix).toBe(true)
    }
    select.vm.$emit('update:modelValue', ['pay.trade.'])
    await flushPromises()
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 8, statements: [], readSchemas: ['pay.trade.'], writeSchemas: [], allowUnconditional: false }],
    })
  })

  it('validates RocketMQ prefixes separately from Kafka and saves the topic grant', async () => {
    api.listConnectors.mockResolvedValue([
      {
        ...nacos, type: 'rocketmq', displayName: 'RocketMQ', toolGroup: 'rocketmq', prefixTarget: 'topic',
        prefixRule: {
          allowed: '(?!.*_REPLY_TOPIC$)[a-zA-Z0-9_%|-]{1,127}', excluded: '^rmq_sys_|^__|%RETRY%|%DLQ%',
          reservedNames: ['TBW102', 'SCHEDULE_TOPIC_XXXX', 'server_reserved'], message: '连接器禁止使用该主题前缀',
        },
      },
    ])
    api.listDatasources.mockResolvedValue([
      view({ id: 9, code: 'mq', name: '订单队列', type: 'rocketmq', config: { allowedGroupPrefixes: 'worker_' } }),
    ])
    const w = await mountDrawer()
    await click(box(9, '授权'))
    expect(block(9).textContent).toContain('pay_order_')
    expect(block(9).textContent).toContain('worker_')
    const select = w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes('key-prefixes-9'))!
    expect(select.props('placeholder')).toBe('留空沿用数据源的主题范围')
    for (const prefix of ['pay.order.', 'pay*', '%RETRY%pay', 'RMQ_SYS_test', 'a'.repeat(128),
      'TBW102', 'SCHEDULE_TOPIC_XXXX', 'server_reserved', 'pay_REPLY_TOPIC']) {
      select.vm.$emit('update:modelValue', [prefix])
      await flushPromises()
      expect(button('保存').disabled, prefix).toBe(true)
      expect(block(9).textContent).toContain('连接器禁止使用该主题前缀')
    }
    select.vm.$emit('update:modelValue', ['pay_order_'])
    await flushPromises()
    await click(button('保存'))
    expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
      version: 3,
      items: [{ datasourceId: 9, statements: [], readSchemas: ['pay_order_'], writeSchemas: [], allowUnconditional: false }],
    })
  })

  describe('redis key prefixes', () => {
    // 带「允许访问的 key 前缀」字段的 Redis 连接器
    const scopedRedis = {
      ...redis,
      prefixTarget: 'key',
      fields: [
        ...redis.fields,
        { key: 'allowedKeyPrefixes', label: '允许访问的 key 前缀', type: 'LIST' as const, required: false, secret: false,
          defaultValue: null, options: null, hint: null, endpoint: false, exposed: true },
      ],
    }
    const prefixes = (w: W) =>
      w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes('key-prefixes-8'))!
    beforeEach(() => {
      api.listConnectors.mockResolvedValue([mysql, nacos, scopedRedis, dm])
      api.listDatasources.mockResolvedValue([
        view({ id: 8, code: 'cache', name: '缓存', type: 'redis', env: 'test', config: { allowedKeyPrefixes: 'cache:,order:' } }),
      ])
    })

    it('offers the datasource prefixes and saves the chosen ones as is', async () => {
      const w = await mountDrawer()
      await click(box(8, '授权'))
      expect(block(8).textContent).toContain('可查的 key 前缀')
      expect(prefixes(w).props('placeholder')).toBe('不填则为数据源允许的全部 key')
      expect(prefixes(w).findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))).toEqual(['cache:', 'order:'])
      prefixes(w).vm.$emit('update:modelValue', ['cache:P:'])
      await flushPromises()
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
        version: 3,
        items: [{ datasourceId: 8, statements: [], readSchemas: ['cache:P:'], writeSchemas: [], allowUnconditional: false }],
      })
    })

    it('blocks saving a prefix outside the datasource prefixes, case sensitive', async () => {
      const w = await mountDrawer()
      await click(box(8, '授权'))
      prefixes(w).vm.$emit('update:modelValue', ['Cache:p:'])
      await flushPromises()
      expect(button('保存').disabled).toBe(true)
      expect(block(8).textContent).toContain('Cache:p: 不在数据源允许访问的 key 前缀里')
    })

    it('a stored prefix left outside a narrowed datasource does not block saving', async () => {
      api.getPermissions.mockResolvedValue({
        version: 3,
        items: [{ datasourceId: 8, statements: [], readSchemas: ['user:'], writeSchemas: [], allowUnconditional: false }],
      })
      const w = await mountDrawer()
      expect(button('保存').disabled).toBe(false)
      // 新填的范围外前缀仍然拦
      prefixes(w).vm.$emit('update:modelValue', ['user:', 'other:'])
      await flushPromises()
      expect(button('保存').disabled).toBe(true)
      expect(block(8).textContent).toContain('other: 不在数据源允许访问的 key 前缀里')
    })

    it('loads stored prefixes and shows them read only in mine mode', async () => {
      api.getMyPermissions.mockResolvedValue({
        version: 1,
        items: [{ datasourceId: 8, statements: [], readSchemas: ['order:'], writeSchemas: [], allowUnconditional: false }],
      })
      const w = await mountDrawer({ mine: true, subjectId: null })
      expect(prefixes(w).props('modelValue')).toEqual(['order:'])
      expect(prefixes(w).props('disabled')).toBe(true)
    })
  })

  describe('nacos dataId prefixes', () => {
    const scopedNacos = { ...nacos, prefixTarget: 'dataId' }
    const prefixes = (w: W) =>
      w.findAllComponents({ name: 'ElSelect' }).find((c) => c.classes().includes('key-prefixes-6'))!
    beforeEach(() => {
      api.listConnectors.mockResolvedValue([mysql, scopedNacos, redis, dm])
      api.listDatasources.mockResolvedValue([view({ id: 6, code: 'conf', name: '配置中心', type: 'nacos', env: 'test', config: {} })])
    })

    it('shows the dataId prefix editor and saves any prefix', async () => {
      const w = await mountDrawer()
      await click(box(6, '授权'))
      expect(block(6).textContent).toContain('可查的 dataId 前缀')
      expect(prefixes(w).props('placeholder')).toBe('不填则不限')
      expect(block(6).textContent).toContain('服务和实例不受限制')
      prefixes(w).vm.$emit('update:modelValue', ['order-service'])
      await flushPromises()
      expect(button('保存').disabled).toBe(false)
      await click(button('保存'))
      expect(api.putPermissions).toHaveBeenCalledWith('ADMIN', 5, {
        version: 3,
        items: [{ datasourceId: 6, statements: [], readSchemas: ['order-service'], writeSchemas: [], allowUnconditional: false }],
      })
    })

    it('a connector without prefixTarget keeps only the authorization box', async () => {
      api.listConnectors.mockResolvedValue([mysql, nacos, redis, dm])
      await mountDrawer()
      await click(box(6, '授权'))
      expect(block(6).textContent).not.toContain('前缀')
    })
  })

  it('readonly disables every control and has no save button', async () => {
    api.getPermissions.mockResolvedValue({
      version: 1,
      items: [{ datasourceId: 7, statements: ['SELECT', 'UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }],
    })
    await mountDrawer({ readonly: true })
    expect(hasButton('保存')).toBe(false)
    expect(box(7, '授权').disabled).toBe(true)
    expect(box(7, 'UPDATE').disabled).toBe(true)
    expect(box(8, '授权').disabled).toBe(true)
    expect(block(7).querySelector('.el-switch')!.classList.contains('is-disabled')).toBe(true)
    expect(block(7).querySelector('.el-select.is-disabled, .el-select__wrapper.is-disabled')).toBeTruthy()
    expect(hasButton('从数据库读取')).toBe(false)
  })

  it('a 409 shows the server message and offers a refresh', async () => {
    api.putPermissions.mockRejectedValue(new ApiError(409, 'CONFLICT', '令牌已关联账号，请到账号上配置权限'))
    await mountDrawer()
    await click(box(8, '授权'))
    await click(button('保存'))
    expect(document.body.textContent).toContain('令牌已关联账号，请到账号上配置权限')
    expect(document.body.querySelector('.el-drawer')).toBeTruthy()
    expect(hasButton('刷新')).toBe(false)
  })

  it('a VERSION_CONFLICT 409 offers a refresh that reloads', async () => {
    api.putPermissions.mockRejectedValue(new ApiError(409, 'VERSION_CONFLICT', '权限已被他人修改，请刷新后重试'))
    await mountDrawer()
    await click(box(8, '授权'))
    await click(button('保存'))
    api.getPermissions.mockClear()
    await click(button('刷新'))
    expect(api.getPermissions).toHaveBeenCalledTimes(1)
  })

  describe('datasource changes during a write grant', () => {
    const grant = { datasourceId: 7, statements: ['SELECT', 'UPDATE'], readSchemas: [], writeSchemas: ['shop'], allowUnconditional: false }
    beforeEach(() => {
      api.getPermissions.mockResolvedValue({ version: 3, items: [grant] })
      api.listDatasources.mockResolvedValueOnce([view({ version: 8, env: 'test' })])
        .mockResolvedValue([view({ version: 9, env: 'prod', name: '生产订单库' })])
      api.putPermissions.mockRejectedValueOnce(new ApiError(409, 'VERSION_CONFLICT', '请刷新后重新确认'))
    })

    it('keeps the draft, refreshes its environment and confirms only on explicit resubmission', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
      try {
        const w = await mountDrawer({ subjectType: 'TOKEN' })
        await click(box(7, 'DELETE'))
        await click(button('保存'))
        const updated = { ...grant, statements: ['SELECT', 'UPDATE', 'DELETE'] }
        expect(api.putPermissions).toHaveBeenCalledWith('TOKEN', 5, {
          version: 3, items: [{ ...updated, datasourceVersion: 8 }],
        })
        expect(w.emitted('saved')).toBeUndefined()
        expect(box(7, 'DELETE').checked).toBe(true)
        expect(button('保存').disabled).toBe(true)
        await click(button('刷新'))
        expect(block(7).textContent).toContain('生产订单库')
        expect(box(7, 'DELETE').checked).toBe(true)
        expect(confirm).not.toHaveBeenCalled()
        expect(api.putPermissions).toHaveBeenCalledTimes(1)
        await click(button('保存'))
        expect(confirm).toHaveBeenCalledTimes(1)
        expect(api.putPermissions).toHaveBeenLastCalledWith('TOKEN', 5, {
          version: 3, items: [{ ...updated, datasourceVersion: 9 }],
        })
        expect(w.emitted('saved')).toHaveLength(1)
      } finally {
        confirm.mockRestore()
      }
    })

    it('keeps edits after a failed refresh and blocks a draft outside the new schema scope', async () => {
      const w = await mountDrawer()
      select(w, 7, 'write').vm.$emit('update:modelValue', ['shop', 'log'])
      await flushPromises()
      await click(button('保存'))
      expect(api.putPermissions.mock.calls[0][2].items[0].datasourceVersion).toBe(8)
      api.listDatasources.mockRejectedValueOnce(new Error('offline'))
      await click(button('刷新'))
      expect(select(w, 7, 'write').props('modelValue')).toEqual(['shop', 'log'])
      expect(button('保存').disabled).toBe(true)
      api.listDatasources.mockResolvedValueOnce([view({ version: 9, env: 'prod', config: { allowedSchemas: 'shop' } })])
      await click(button('刷新'))
      expect(button('保存').disabled).toBe(true)
      expect(block(7).querySelector('.perm-problem')?.textContent).toContain('log')
      expect(api.putPermissions).toHaveBeenCalledTimes(1)
    })

    it('will not overwrite another permission edit with an old draft', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValueOnce('cancel').mockResolvedValueOnce('confirm' as never)
      try {
        await mountDrawer()
        await click(block(7).querySelector('.el-switch') as HTMLElement)
        await click(button('保存'))
        expect(api.putPermissions.mock.calls[0][2].items[0].datasourceVersion).toBe(8)
        api.getPermissions.mockResolvedValue({ version: 4, items: [] })
        await click(button('刷新'))
        expect(confirm).toHaveBeenCalledTimes(1)
        expect(box(7, '授权').checked).toBe(true)
        expect(button('保存').disabled).toBe(true)
        await click(button('刷新'))
        expect(box(7, '授权').checked).toBe(false)
        expect(api.putPermissions).toHaveBeenCalledTimes(1)
      } finally {
        confirm.mockRestore()
      }
    })
  })

  it('emits saved and closes after a successful save', async () => {
    const w = await mountDrawer()
    await click(box(8, '授权'))
    await click(button('保存'))
    expect(w.emitted('saved')).toHaveLength(1)
    expect(w.emitted('update:modelValue')![0]).toEqual([false])
  })

  it('mine mode loads through getMyPermissions, needs no subjectId, and hides edit controls', async () => {
    api.listDatasources.mockResolvedValue([view()])
    api.listConnectors.mockResolvedValue([mysql])
    api.getMyPermissions.mockResolvedValue({
      version: 1,
      items: [{ datasourceId: 7, statements: ['SELECT'], readSchemas: ['a'], writeSchemas: [], allowUnconditional: false }],
    })
    await mountDrawer({ mine: true, readonly: true, subjectId: null, title: '我的数据权限' })
    expect(api.getMyPermissions).toHaveBeenCalledTimes(1)
    expect(api.getPermissions).not.toHaveBeenCalled()
    const text = document.body.textContent ?? ''
    expect(text).not.toContain('从数据库读取')
    expect(text).not.toContain('保存')
    expect(block(7).querySelector<HTMLInputElement>('input')!.checked).toBe(true)
  })

  it('mine alone implies readonly: no save, no 从数据库读取, controls disabled', async () => {
    api.listDatasources.mockResolvedValue([view()])
    api.listConnectors.mockResolvedValue([mysql])
    api.getMyPermissions.mockResolvedValue({
      version: 1,
      items: [{ datasourceId: 7, statements: ['SELECT'], readSchemas: [], writeSchemas: [], allowUnconditional: false }],
    })
    await mountDrawer({ mine: true, subjectId: null, title: '我的数据权限' })
    const text = document.body.textContent ?? ''
    expect(text).not.toContain('从数据库读取')
    expect(text).not.toContain('保存')
    expect(box(7, 'SELECT').disabled).toBe(true)
    expect(block(7).querySelector<HTMLInputElement>('input')!.disabled).toBe(true)
  })
})
