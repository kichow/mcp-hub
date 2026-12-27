<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import {
  getDatasourceSchemas, getMyPermissions, getPermissions, listConnectors, listDatasources, putPermissions,
} from '../api/admin'
import type { ConnectorView, DatasourceView, Permission, SubjectType } from '../api/types'
import { trimConfigValue } from '../utils/datasource'
import { envColorVar } from '../utils/env'
import { conflictKind, errorMessage, notifyError } from '../utils/errors'
import EnvBadge from './EnvBadge.vue'

const props = defineProps<{
  modelValue: boolean
  subjectType: SubjectType
  subjectId: number | null
  // 主体的名字（账号显示名或令牌使用者），生产库二次确认里写明给谁开权限
  subjectName?: string
  title: string
  readonly?: boolean
  // 看当前登录账号自己的权限（走 /me/permissions），此时不需要 subjectId，也不能保存
  mine?: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [boolean]; saved: [] }>()

// 语句关键字：读类在前，写类在后
const READ_STATEMENTS = ['SELECT', 'SHOW', 'DESCRIBE', 'EXPLAIN']
const WRITE_STATEMENTS = ['INSERT', 'UPDATE', 'DELETE']
// SQL 工具分组使用语句和库，按名字前缀授权的连接器复用 readSchemas。
const SQL_GROUP = 'sql'

// 一个数据源在抽屉里的编辑状态
interface RowState {
  enabled: boolean
  statements: string[]
  readSchemas: string[]
  writeSchemas: string[]
  allowUnconditional: boolean
  readSystemSchemas: boolean
}

// 看自己的权限时一律只读
const ro = computed(() => props.readonly || props.mine)

const datasources = ref<DatasourceView[]>([])
// 按连接器声明决定授权方式和范围提示。
const connectorByType = ref<Record<string, ConnectorView>>({})
const prefixRules = computed(() => {
  const rules = new Map<string, (value: string) => string>()
  for (const { type, prefixRule } of Object.values(connectorByType.value)) {
    if (!prefixRule) continue
    const allowed = new RegExp(`^(?:${prefixRule.allowed})$`)
    const excluded = prefixRule.excluded ? new RegExp(prefixRule.excluded, 'i') : null
    const reserved = new Set(prefixRule.reservedNames)
    rules.set(type, (value) =>
      allowed.test(value) && !excluded?.test(value) && !reserved.has(value) ? '' : prefixRule.message)
  }
  return rules
})
const rows = ref<Record<number, RowState>>({})
// 加载时的权限，用来判断哪些写权限是这次新开的
const original = ref<Record<number, Permission>>({})
// 从数据库读出的库名，按数据源缓存
const fetched = ref<Record<number, string[]>>({})
const fetching = ref(new Set<number>())
const loading = ref(false)
const busy = ref(false)
const errorText = ref('')
// 加载成功后才允许保存，避免用空集合覆盖数据
const loaded = ref(false)
// 读取时的版本号，保存时原样带回
const version = ref(0)
// 保存冲突后显示「刷新」按钮
const conflict = ref(false)
const locked = computed(() => ro.value || busy.value || loading.value || !loaded.value)
// 每次打开递增，丢弃过期的响应
let loadSeq = 0

const isSql = (d: DatasourceView) => connectorByType.value[d.type]?.toolGroup === SQL_GROUP
const isKeyScoped = (d: DatasourceView) => !!connectorByType.value[d.type]?.prefixTarget
const prefixTarget = (d: DatasourceView) => connectorByType.value[d.type]?.prefixTarget ?? 'key'
// 同一前缀类型的输入提示、候选值和范围校验共用一份定义。
const prefixFields = new Map([
  ['key', { label: '可查的 key 前缀', placeholder: '不填则为数据源允许的全部 key', configKey: 'allowedKeyPrefixes', name: 'key' }],
  ['dataId', { label: '可查的 dataId 前缀', placeholder: '不填则不限', configKey: 'allowedKeyPrefixes', name: 'dataId' }],
  ['topic', { label: '可查主题前缀', placeholder: '留空沿用数据源的主题范围', configKey: 'allowedTopicPrefixes', name: '主题' }],
  ['appName', {
    label: '执行器 AppName 前缀', placeholder: '留空沿用数据源的执行器范围', configKey: 'allowedAppNamePrefixes', name: 'appName',
  }],
])

function prefixField(d: DatasourceView) {
  const target = prefixTarget(d)
  return prefixFields.get(target) ?? {
    label: `可查的 ${target} 前缀`, placeholder: `不填则为数据源允许的全部 ${target}`, configKey: 'allowedKeyPrefixes', name: target,
  }
}
// 数据源允许访问的名字前缀，区分大小写
const allowedKeyPrefixes = (d: DatasourceView) => splitList(d.config[prefixField(d).configKey])
// 旧后端没有能力标记时，仅 MySQL 显示写选项。
const canWrite = (d: DatasourceView) => connectorByType.value[d.type]?.supportsWrite ?? (d.type === 'mysql')
const caseSensitive = (d: DatasourceView) => connectorByType.value[d.type]?.schemaCaseSensitive
// 与 SQL 护栏一致，忽略大小写时只折叠 ASCII 字母。
function schemaKey(d: DatasourceView, raw: string) {
  const name = trimConfigValue(raw)
  return caseSensitive(d) ? name : name.replace(/[A-Z]/g, (letter) => letter.toLowerCase())
}
const hasWrite = (r: RowState) => r.statements.some((s) => WRITE_STATEMENTS.includes(s))
const hasUpdateOrDelete = (r: RowState) => r.statements.includes('UPDATE') || r.statements.includes('DELETE')
// 数据源开启了「允许查询系统库」才能给人开可查系统库
const systemOpen = (d: DatasourceView) => d.config.allowSystemSchemas === 'true'

const splitList = (raw: string | undefined) =>
  (raw ?? '').split(',').map(trimConfigValue).filter(Boolean)
// 数据源配置了允许的库时，可查的库只能在其中选，不能自由输入
const restricted = (d: DatasourceView) => splitList(d.config.allowedSchemas).length > 0
// 有允许名单时，默认库也不能超出名单。按方言的大小写规则去重并保留原始库名。
function readCandidates(d: DatasourceView): string[] {
  const allowed = splitList(d.config.allowedSchemas)
  const candidates = allowed.length ? allowed : [...splitList(d.config.defaultSchema), ...(fetched.value[d.id] ?? [])]
  const seen = new Set<string>()
  return candidates.filter((name) => {
    const key = schemaKey(d, name)
    if (seen.has(key)) return false
    seen.add(key)
    return true
  })
}

// 可改的库必须在可查的库里；可查的库为空时按全部候选
function writeCandidates(d: DatasourceView): string[] {
  const r = rows.value[d.id]
  return r.readSchemas.length ? r.readSchemas : readCandidates(d)
}

async function load(keepDraft = false) {
  const seq = ++loadSeq
  busy.value = false
  fetching.value.clear()
  if (!keepDraft) {
    errorText.value = ''
    conflict.value = false
    loaded.value = false
    loading.value = false
    datasources.value = []
    rows.value = {}
    original.value = {}
    fetched.value = {}
  }
  if (!props.mine && props.subjectId === null) return
  loading.value = true
  try {
    const [list, connectors, set] = await Promise.all([
      listDatasources(),
      listConnectors(),
      props.mine ? getMyPermissions() : getPermissions(props.subjectType, props.subjectId as number),
    ])
    if (seq !== loadSeq) return
    const metadata = Object.fromEntries(connectors.map((c) => [c.type, c]))
    // 只有主体权限未变时，才可在新数据源配置上继续编辑原来的草稿。
    const draft = keepDraft && set.version === version.value ? rows.value : undefined
    const byId = new Map(set.items.map((p) => [p.datasourceId, p]))
    const next: Record<number, RowState> = {}
    const orig: Record<number, Permission> = {}
    for (const d of list) {
      const p = byId.get(d.id)
      const edit = draft?.[d.id]
      const connector = metadata[d.type]
      // 连接器暂不可用时，不能把已存或草稿中的范围悄悄改成全量授权。
      for (const scope of [p, edit]) {
        if (scope && connector?.toolGroup !== SQL_GROUP && (scope.statements.length || scope.writeSchemas.length ||
          scope.allowUnconditional || scope.readSystemSchemas || (scope.readSchemas.length && !connector?.prefixTarget))) {
          errorText.value = `无法显示 ${d.code} 已保存的授权范围，请检查连接器后刷新`
          return
        }
      }
      if (p) {
        orig[d.id] = p
        byId.delete(d.id)
      }
      next[d.id] = edit ?? {
        enabled: !!p,
        statements: p ? [...p.statements] : [],
        readSchemas: p ? [...p.readSchemas] : [],
        writeSchemas: p ? [...p.writeSchemas] : [],
        allowUnconditional: p?.allowUnconditional ?? false,
        readSystemSchemas: p?.readSystemSchemas ?? false,
      }
    }
    // 列表和权限分开读取。若列表缺少刚授权的数据源，整体替换会误删未显示的授权。
    if (byId.size || (draft && datasources.value.some((d) => draft[d.id]?.enabled && !next[d.id]))) {
      errorText.value = '列表缺少已授权的数据源，请刷新后重试'
      return
    }
    if (keepDraft && !draft) {
      try {
        await ElMessageBox.confirm('权限已被他人修改，加载最新权限将丢弃当前草稿，确定继续吗？', '刷新数据权限', {
          type: 'warning', confirmButtonText: '加载最新权限', cancelButtonText: '保留草稿',
        })
      } catch {
        return
      }
      if (seq !== loadSeq) return
    }
    connectorByType.value = metadata
    datasources.value = list
    rows.value = next
    original.value = orig
    fetched.value = {}
    version.value = set.version
    conflict.value = false
    errorText.value = ''
    loaded.value = true
  } catch (e) {
    if (seq !== loadSeq) return
    errorText.value = errorMessage(e)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

// 确认框可能比抽屉和所在页面存活更久。关闭或卸载时立即废弃未完成的确认。
function invalidate() {
  ++loadSeq
  loaded.value = false
}
onScopeDispose(invalidate)
watch(
  () => [props.modelValue, props.subjectType, props.subjectId, props.mine, props.readonly] as const,
  ([open]) => {
    if (open) load()
    else invalidate()
  },
  { immediate: true },
)

function setEnabled(d: DatasourceView, on: boolean) {
  const r = rows.value[d.id]
  r.enabled = on
  // SQL 数据源至少要有一种语句，勾选授权时默认给 SELECT
  if (on && isSql(d) && r.statements.length === 0) r.statements = ['SELECT']
}

function toggleStatement(d: DatasourceView, stmt: string, on: boolean) {
  const r = rows.value[d.id]
  const set = new Set(r.statements)
  if (on) set.add(stmt)
  else set.delete(stmt)
  r.statements = [...READ_STATEMENTS, ...WRITE_STATEMENTS].filter((s) => set.has(s))
  // 后端要求：没有写类语句时可改的库必须为空；没有 UPDATE、DELETE 时不能开不带 WHERE
  if (!hasWrite(r)) r.writeSchemas = []
  if (!hasUpdateOrDelete(r)) r.allowUnconditional = false
}

function setReadSchemas(d: DatasourceView, names: string[]) {
  const r = rows.value[d.id]
  r.readSchemas = names
  // 可改的库是可查的库的子集：收窄后超出的跟着去掉
  if (names.length) {
    const allowed = new Set(names.map((s) => schemaKey(d, s)))
    r.writeSchemas = r.writeSchemas.filter((s) => allowed.has(schemaKey(d, s)))
  }
}

async function readFromDatabase(d: DatasourceView) {
  if (locked.value || fetching.value.has(d.id)) return
  const seq = loadSeq
  fetching.value.add(d.id)
  try {
    const names = await getDatasourceSchemas(d.id)
    if (seq === loadSeq) fetched.value[d.id] = names
  } catch (e) {
    if (seq === loadSeq) notifyError(e)
  } finally {
    if (seq === loadSeq) fetching.value.delete(d.id)
  }
}

// 行内的校验提示；没有问题时为空
function problem(d: DatasourceView): string {
  const r = rows.value[d.id]
  if (r?.enabled && isKeyScoped(d)) {
    const allowed = allowedKeyPrefixes(d)
    const prefixes = r.readSchemas.map(trimConfigValue)
    const validate = prefixRules.value.get(d.type)
    for (const prefix of prefixes) {
      const reason = validate?.(prefix)
      if (reason) return reason
    }
    // 原样保留的已存前缀不拦（数据源后来收窄了范围时，运行时本来就用不了，后端同样放过），只拦这次新填的
    const stored = new Set(original.value[d.id]?.readSchemas ?? [])
    const added = prefixes.filter((p) => !stored.has(p))
    // Redis 的 \xNN 转义要解码后才能比较，交给后端判断。
    const outside = added
      .filter((p) => allowed.length > 0 && !p.includes('\\') && !allowed.some((a) => a.includes('\\') || p.startsWith(a)))
    return outside.length ? `${outside.join('、')} 不在数据源允许访问的 ${prefixField(d).name} 前缀里` : ''
  }
  if (!r?.enabled || !isSql(d)) return ''
  if (r.statements.length === 0) return '请至少选择一种语句'
  if (hasWrite(r) && r.writeSchemas.length === 0) return '请选择可改的库'
  // 冲突后保留的草稿也必须符合数据源当前允许的库范围。
  const allowed = new Set(splitList(d.config.allowedSchemas).map((name) => schemaKey(d, name)))
  if (allowed.size) {
    const outside = [...new Set([...r.readSchemas, ...r.writeSchemas])].filter((name) => !allowed.has(schemaKey(d, name)))
    if (outside.length) return `${outside.join('、')} 不在数据源允许的库里，请重新选择`
  }
  return ''
}

const invalid = computed(() => datasources.value.some((d) => problem(d) !== ''))

// 新语句、扩大可写库范围或放开不带 WHERE，都需要确认。
function newlyWrites(d: DatasourceView): boolean {
  const r = rows.value[d.id]
  if (!r?.enabled || !isSql(d)) return false
  const old = original.value[d.id]
  const oldWrites = new Set((old?.statements ?? []).filter((s) => WRITE_STATEMENTS.includes(s)))
  if (r.statements.some((s) => WRITE_STATEMENTS.includes(s) && !oldWrites.has(s))) return true
  const writable = new Set((old?.writeSchemas ?? []).map((name) => schemaKey(d, name)))
  if (hasWrite(r) && r.writeSchemas.some((name) => !writable.has(schemaKey(d, name)))) return true
  return r.allowUnconditional && !old?.allowUnconditional
}

// 生产库新开写权限时逐个二次确认，任何一个取消就不保存
async function confirmProd(seq: number): Promise<boolean> {
  for (const d of datasources.value.filter((x) => x.env === 'prod' && newlyWrites(x))) {
    try {
      await ElMessageBox.confirm(`将允许 ${props.subjectName ?? ''} 在生产库 ${d.code} 执行写操作，确定吗？`, '生产库写权限', {
        type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消',
      })
      if (seq !== loadSeq) return false
    } catch {
      return false
    }
  }
  return true
}

async function save() {
  if (locked.value || conflict.value || props.subjectId === null || invalid.value) return
  // 确认框和提交都属于当前这次打开的抽屉，不能对切换后的账号或令牌生效。
  const seq = loadSeq
  const items: Permission[] = datasources.value
    .filter((d) => rows.value[d.id].enabled)
    .map((d) => {
      const r = rows.value[d.id]
      if (!isSql(d)) {
        const prefixes = isKeyScoped(d) ? [...r.readSchemas] : []
        return { datasourceId: d.id, statements: [], readSchemas: prefixes, writeSchemas: [], allowUnconditional: false }
      }
      return {
        datasourceId: d.id,
        ...(newlyWrites(d) ? { datasourceVersion: d.version } : {}),
        statements: [...r.statements],
        readSchemas: [...r.readSchemas],
        writeSchemas: [...r.writeSchemas],
        allowUnconditional: r.allowUnconditional,
        // 只有数据源开启了允许查询系统库才提交；数据源后来关了开关时不提交，服务端按不可查保存
        ...(systemOpen(d) ? { readSystemSchemas: r.readSystemSchemas } : {}),
      }
    })
  busy.value = true
  errorText.value = ''
  conflict.value = false
  try {
    if (!(await confirmProd(seq)) || seq !== loadSeq || ro.value) return
    await putPermissions(props.subjectType, props.subjectId, { version: version.value, items })
    // 即使用户已切换授权对象，列表的授权计数也需要刷新。
    emit('saved')
    if (seq === loadSeq) emit('update:modelValue', false)
  } catch (e) {
    if (seq !== loadSeq) return
    // 409 一律显示服务端原话；只有版本冲突才给「刷新」
    conflict.value = conflictKind(e) === 'version'
    errorText.value = errorMessage(e)
  } finally {
    if (seq === loadSeq) busy.value = false
  }
}

const rowStyle = (d: DatasourceView) => ({ '--hub-env-color': envColorVar(d.env) })
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :title="title"
    size="min(720px, 100vw)"
    destroy-on-close
    @close="invalidate"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert v-if="errorText" type="error" :closable="false" show-icon :title="errorText" class="err">
      <el-button v-if="conflict || !loaded" size="small" :disabled="loading" @click="load(conflict && loaded)">刷新</el-button>
    </el-alert>
    <div v-loading="loading" class="perm-list">
      <div
        v-for="d in datasources"
        :key="d.id"
        class="perm-ds"
        :class="{ 'is-prod': d.env === 'prod' }"
        :data-ds="d.id"
        :style="rowStyle(d)"
      >
        <div class="perm-ds__head">
          <el-checkbox
            :model-value="rows[d.id]?.enabled"
            :disabled="locked"
            @change="setEnabled(d, Boolean($event))"
          >授权</el-checkbox>
          <span class="perm-ds__code hub-mono">{{ d.code }}</span>
          <span class="perm-ds__name">{{ d.name }}</span>
          <EnvBadge :env="d.env" />
        </div>
        <div v-if="rows[d.id]?.enabled && !isSql(d) && !isKeyScoped(d) && connectorByType[d.type]?.notice"
          class="perm-ds__body perm-hint">
          {{ connectorByType[d.type]?.notice }}
        </div>
        <div v-if="rows[d.id]?.enabled && isSql(d)" class="perm-ds__body">
          <div class="perm-line">
            <span class="perm-label">读类语句</span>
            <el-checkbox
              v-for="s in READ_STATEMENTS"
              :key="s"
              :model-value="rows[d.id].statements.includes(s)"
              :disabled="locked"
              @change="toggleStatement(d, s, Boolean($event))"
            >{{ s }}</el-checkbox>
          </div>
          <div v-if="canWrite(d)" class="perm-line">
            <span class="perm-label">写类语句</span>
            <el-checkbox
              v-for="s in WRITE_STATEMENTS"
              :key="s"
              :model-value="rows[d.id].statements.includes(s)"
              :disabled="locked"
              @change="toggleStatement(d, s, Boolean($event))"
            >{{ s }}</el-checkbox>
          </div>
          <div class="perm-line">
            <span class="perm-label">可查的库</span>
            <el-select
              :class="`read-schemas-${d.id}`"
              :model-value="rows[d.id].readSchemas"
              multiple
              filterable
              :allow-create="!restricted(d)"
              default-first-option
              clearable
              :disabled="locked"
              placeholder="不选则为数据源允许的全部库"
              :aria-label="`可查的库 ${d.code}`"
              @update:model-value="setReadSchemas(d, $event)"
            >
              <el-option v-for="n in readCandidates(d)" :key="n" :label="n" :value="n" />
            </el-select>
            <el-button v-if="!ro" :disabled="locked" :loading="fetching.has(d.id)" :aria-busy="fetching.has(d.id)"
              :aria-label="`从数据库读取 ${d.code} 的库名`" @click="readFromDatabase(d)">从数据库读取</el-button>
            <span v-if="caseSensitive(d)" class="perm-hint">库名区分大小写</span>
          </div>
          <div v-if="canWrite(d) && hasWrite(rows[d.id])" class="perm-line">
            <span class="perm-label">可改的库</span>
            <el-select
              :class="`write-schemas-${d.id}`"
              :model-value="rows[d.id].writeSchemas"
              multiple
              filterable
              :allow-create="!restricted(d)"
              default-first-option
              clearable
              :disabled="locked"
              placeholder="请选择可改的库"
              :aria-label="`可改的库 ${d.code}`"
              @update:model-value="rows[d.id].writeSchemas = $event"
            >
              <el-option v-for="n in writeCandidates(d)" :key="n" :label="n" :value="n" />
            </el-select>
          </div>
          <div v-if="canWrite(d)" class="perm-line">
            <span class="perm-label">不带 WHERE</span>
            <el-switch
              v-model="rows[d.id].allowUnconditional"
              :disabled="locked || !hasUpdateOrDelete(rows[d.id])"
              :aria-label="`允许不带 WHERE 的 UPDATE、DELETE ${d.code}`"
            />
            <span class="perm-hint">允许不带 WHERE 的 UPDATE、DELETE（需勾选 UPDATE 或 DELETE）</span>
          </div>
          <div v-if="systemOpen(d)" class="perm-line">
            <span class="perm-label">可查系统库</span>
            <el-switch
              v-model="rows[d.id].readSystemSchemas"
              :disabled="locked"
              :aria-label="`可查系统库 ${d.code}`"
            />
            <span class="perm-hint">只读查询 mysql、performance_schema、sys，不受可查的库限制；能看到其他库执行过的 SQL</span>
          </div>
          <p v-if="problem(d)" class="perm-problem">{{ problem(d) }}</p>
        </div>
        <div v-if="rows[d.id]?.enabled && isKeyScoped(d)" class="perm-ds__body">
          <div class="perm-line">
            <span class="perm-label">{{ prefixField(d).label }}</span>
            <el-select
              :class="`key-prefixes-${d.id}`"
              v-model="rows[d.id].readSchemas"
              multiple
              filterable
              allow-create
              default-first-option
              clearable
              :disabled="locked"
              :placeholder="prefixField(d).placeholder"
              :aria-label="`${prefixField(d).label} ${d.code}`"
            >
              <el-option v-for="n in allowedKeyPrefixes(d)" :key="n" :label="n" :value="n" />
            </el-select>
          </div>
          <span v-if="prefixTarget(d) === 'key'" class="perm-hint">区分大小写；可以比数据源的前缀更细，如 cache:product:；设了以后 SCAN 只返回这些前缀下的 key，不能看慢日志</span>
          <span v-else-if="prefixTarget(d) === 'topic'" class="perm-hint">
            主题前缀区分大小写，如 {{ d.type === 'rocketmq' ? 'pay_order_' : 'pay.order.' }}。积压和消息查询仅限授权主题。
            {{ d.config.allowedGroupPrefixes ? '可见消费组前缀为 ' + d.config.allowedGroupPrefixes + '。' : '未限制消费组前缀。' }}
            {{ d.config.allowMessageRead === 'true' ? '已开启消息读取，授权后可查看消息内容。' : '消息读取已关闭。' }}
          </span>
          <span v-else-if="prefixTarget(d) === 'appName'" class="perm-hint">
            执行器、任务和调度日志均按 AppName 前缀授权。区分大小写，如 pay-。
            {{ d.config.allowHandleMessage === 'true' ? '已开启执行结果消息，授权后可查看消息内容。' : '执行结果消息已关闭。' }}
          </span>
          <span v-else-if="prefixTarget(d) === 'dataId'" class="perm-hint">区分大小写，如 order-service。只能看 dataId 以这些前缀开头的配置，服务和实例不受限制</span>
          <p v-if="problem(d)" class="perm-problem">{{ problem(d) }}</p>
        </div>
      </div>
      <p v-if="!loading && datasources.length === 0 && !errorText" class="perm-empty">暂无数据源</p>
    </div>
    <template v-if="!ro" #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="busy" :aria-busy="busy" :disabled="locked || conflict || invalid" @click="save">保存</el-button>
    </template>
  </el-drawer>
</template>

<style scoped>
.err {
  margin-bottom: 12px;
}
.perm-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 60px;
}
.perm-ds {
  padding: 10px 12px;
  border: 1px solid var(--hub-line);
  border-left: 3px solid var(--hub-env-color);
  border-radius: 6px;
  background: var(--hub-surface);
}
.perm-ds.is-prod {
  background: var(--hub-prod-row);
}
.perm-ds__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.perm-ds__head :deep(.el-checkbox) {
  margin-right: 0;
}
.perm-ds__code {
  font-size: 13px;
  color: var(--hub-ink);
}
.perm-ds__name {
  font-size: 12px;
  color: var(--hub-muted);
}
.perm-ds__body {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--hub-line);
}
.perm-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-bottom: 6px;
}
.perm-label {
  flex: 0 0 auto;
  min-width: 76px;
  white-space: nowrap;
  font-size: 13px;
  font-weight: 500;
  color: var(--hub-muted);
}
.perm-line :deep(.el-checkbox) {
  margin-right: 0;
}
.perm-line .el-select {
  flex: 1 1 240px;
  min-width: 0;
}
.perm-hint {
  font-size: 12px;
  color: var(--hub-muted);
  overflow-wrap: anywhere;
}
.perm-problem {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
}
.perm-empty {
  margin: 24px 0;
  text-align: center;
  font-size: 13px;
  color: var(--hub-muted);
}
</style>
