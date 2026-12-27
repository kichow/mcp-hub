import { ref, watch } from 'vue'
import { ApiError } from '../../api/http'
import type { TokenRow } from '../../api/types'
import { useDialogSession } from '../../composables/useDialogSession'
import { conflictKind, errorMessage } from '../../utils/errors'

// 编辑和关联都以打开时的版本为准。列表在后台刷新时，不能替旧草稿换上新版本。
export function useTokenDialogSession(
  props: { modelValue: boolean; token: TokenRow | null },
  emit: { (event: 'refresh'): void; (event: 'update:modelValue', value: boolean): void },
) {
  const { session, invalidate } = useDialogSession(() => props.modelValue, () => props.token?.id)
  const revision = ref<string>()
  const conflict = ref(false)
  const errorText = ref('')

  watch(session, (mine) => {
    // 用户也可能通过取消、右上角或 Esc 关闭冲突窗口。
    if (conflict.value) emit('refresh')
    conflict.value = false
    errorText.value = ''
    revision.value = mine ? props.token?.revision : undefined
  }, { immediate: true })

  function saveFailed(mine: symbol, error: unknown) {
    // 其他管理员改了关联账号后，失去访问权的成员只会收到 404。保留服务端原话。
    const stale = conflictKind(error) === 'version' || (error instanceof ApiError && error.status === 404)
    if (mine !== session.value) {
      // 原窗口已经关闭，只更新列表，不打断新窗口里的编辑。
      if (stale) emit('refresh')
      return
    }
    conflict.value = !!props.token && stale
    errorText.value = errorMessage(error)
  }

  function refresh() {
    if (!session.value || !conflict.value) return
    conflict.value = false
    emit('refresh')
    emit('update:modelValue', false)
  }

  return { session, invalidate, revision, conflict, errorText, saveFailed, refresh }
}
