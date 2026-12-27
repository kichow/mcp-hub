import type {
  ConnectorView, DatasourceRequest, DatasourceView, EnvCode, FieldSpec, GuardOverrides, MaskRule,
} from '../../api/types'
import { trimConfigValue } from '../../utils/datasource'

export type GuardForm = {
  defaultRows: number | null
  maxRows: number | null
  timeoutSeconds: number | null
  precheck: 'OFF' | 'WARN' | 'REJECT' | null
  fullScanThreshold: number | null
  maxAffectedRows: number | null
  masking: boolean | null
  // 仅编辑既有配置时保留 API 设过的开关，不能从新建时的其他连接器继承。
  fixedMasking?: boolean
  extraMaskRules: (MaskRule & { draft?: boolean })[]
}

export type DatasourceForm = {
  code: string
  name: string
  type: string
  env: EnvCode | ''
  remark: string
  values: Record<string, string | boolean>
  clearSecrets: string[]
  guard: GuardForm
}

const emptyGuard = (): GuardForm => ({
  defaultRows: null,
  maxRows: null,
  timeoutSeconds: null,
  precheck: null,
  fullScanThreshold: null,
  maxAffectedRows: null,
  masking: null,
  extraMaskRules: [],
})

// 新建表单：非密文字段填默认值，布尔字段按默认值取真假
export function emptyForm(connector: ConnectorView): DatasourceForm {
  const values: Record<string, string | boolean> = {}
  for (const f of connector.fields) {
    if (f.type === 'BOOLEAN') values[f.key] = f.defaultValue === 'true'
    else values[f.key] = f.secret ? '' : (f.defaultValue ?? '')
  }
  return { code: '', name: '', type: connector.type, env: '', remark: '', values, clearSecrets: [], guard: emptyGuard() }
}

// 编辑表单：密文字段一律为空
export function formFromView(view: DatasourceView, connector: ConnectorView): DatasourceForm {
  const form = emptyForm(connector)
  form.code = view.code
  form.name = view.name
  form.type = view.type
  form.env = view.env
  form.remark = view.remark ?? ''
  for (const f of connector.fields) {
    if (f.secret) continue
    const raw = view.config[f.key]
    // 接口创建的数据源可能省略库名、时区等默认项。编辑时仍显示连接器声明的有效值。
    if (raw !== undefined) form.values[f.key] = f.type === 'BOOLEAN' ? raw === 'true' : raw
  }
  const g = view.guard
  if (g) {
    form.guard = {
      defaultRows: g.defaultRows ?? null,
      maxRows: g.maxRows ?? null,
      timeoutSeconds: g.timeoutSeconds ?? null,
      precheck: g.precheck ?? null,
      fullScanThreshold: g.fullScanThreshold ?? null,
      maxAffectedRows: g.maxAffectedRows ?? null,
      masking: g.masking ?? null,
      extraMaskRules: (g.extraMaskRules ?? []).map((r) => ({ ...r })),
    }
    if (!connector.guardOverrideKeys.includes('masking') && connector.guardOverrideKeys.includes('extraMaskRules')
        && g.masking != null) {
      form.guard.fixedMasking = g.masking
    }
  }
  return form
}

const text = (v: string | boolean | undefined) => trimConfigValue(String(v ?? ''))

// 只提交当前连接器生效的护栏，全部为空时返回 null。
function buildGuard(g: GuardForm, keys: string[]): GuardOverrides | null {
  const out: Record<string, unknown> = {}
  const scalars = ['defaultRows', 'maxRows', 'timeoutSeconds', 'precheck', 'fullScanThreshold', 'maxAffectedRows',
    'masking'] as const
  for (const k of scalars) {
    if (keys.includes(k) && g[k] !== null && g[k] !== undefined) out[k] = g[k]
  }
  if (keys.includes('extraMaskRules')) {
    if (g.fixedMasking !== undefined) out.masking = g.fixedMasking
    // 正则中的空格有语义。仅忽略尚未填写的新行，已保存的规则原样回传。
    const rules = g.extraMaskRules
      .filter((r) => !r.draft || r.columnPattern !== '')
      .map(({ columnPattern, strategy }) => ({ columnPattern, strategy }))
    if (rules.length) out.extraMaskRules = rules
  }
  return Object.keys(out).length ? (out as unknown as GuardOverrides) : null
}

export function buildRequest(form: DatasourceForm, connector: ConnectorView): DatasourceRequest {
  const config: Record<string, string> = {}
  const secrets: Record<string, string> = {}
  const clearSecrets: string[] = []
  for (const f of connector.fields) {
    const v = form.values[f.key]
    if (f.type === 'BOOLEAN' && !f.secret) {
      config[f.key] = v === true || v === 'true' ? 'true' : 'false'
      continue
    }
    // 密文原样发送（密码可能带首尾空格），仅空串视为未填
    if (f.secret) {
      if (!f.required && form.clearSecrets.includes(f.key)) {
        clearSecrets.push(f.key)
        continue
      }
      const raw = String(v ?? '')
      if (raw !== '') secrets[f.key] = raw
      continue
    }
    const s = text(v)
    if (s !== '') config[f.key] = s
  }
  return {
    code: form.code.trim(),
    name: form.name.trim(),
    type: form.type,
    env: form.env as EnvCode,
    remark: form.remark.trim() || null,
    config,
    secrets,
    ...(clearSecrets.length ? { clearSecrets } : {}),
    guard: buildGuard(form.guard, connector.guardOverrideKeys),
  }
}

// 字段的有效值：未填时按字段默认值补齐，布尔字段缺省为 false，与服务端比较连接地址的口径一致
function effective(field: FieldSpec, raw: string | undefined): string {
  if (raw !== undefined && raw !== '') return raw
  return field.defaultValue ?? (field.type === 'BOOLEAN' ? 'false' : '')
}

// 编辑时是否改了连接地址或账号（连接器声明为 endpoint 的字段）；新建时恒为 false
export function endpointChanged(form: DatasourceForm, view: DatasourceView | null, connector: ConnectorView): boolean {
  if (!view) return false
  const config = buildRequest(form, connector).config
  return connector.fields
    .filter((f) => f.endpoint && !f.secret)
    .some((f) => effective(f, view.config[f.key]) !== effective(f, config[f.key]))
}

export function canClearSecret(field: FieldSpec, view: DatasourceView | null): boolean {
  return field.secret && !field.required && view !== null && !view.needsSecretReentry && view.secretsSet[field.key] === true
}

// 改动连接信息后，已保存的凭据必须重新填写或明确清除。无法解密时仍需全部重新填写。
export function secretRequired(
  field: FieldSpec, view: DatasourceView | null, endpointDirty = false, clearing = false,
): boolean {
  if (!view) return field.required
  if (view.needsSecretReentry) return true
  if (clearing && canClearSecret(field, view)) return false
  return endpointDirty && view.secretsSet[field.key] === true
}
