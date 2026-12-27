import { onScopeDispose, shallowRef, watch, type WatchSource } from 'vue'

// 每次打开或切换编辑对象都用新标记。Element Plus 等退出动画结束才更新 v-model，
// 因此在 close 事件就让旧请求失效，即使马上重开同一条记录也不会串到新表单。
export function useDialogSession(open: () => boolean, ...target: WatchSource[]) {
  const session = shallowRef<symbol | null>(null)
  function invalidate() {
    session.value = null
  }
  watch([open, ...target], () => {
    session.value = open() ? Symbol() : null
  }, { immediate: true })
  onScopeDispose(invalidate)
  return { session, invalidate }
}
