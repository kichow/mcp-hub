import { getCurrentScope, onScopeDispose, ref, type Ref } from 'vue'

// 窄屏断点：< 960 侧栏收成图标栏，< 640 表格改成行卡片
const NARROW_BELOW = 960
const COMPACT_BELOW = 640

// 全局共享一份状态，所有组件读到的宽度一致
const narrow = ref(false)
const compact = ref(false)
// 正在使用的调用方个数；从 0 变 1 时挂 resize 监听，回到 0 时解除
let users = 0

function update() {
  const width = window.innerWidth
  narrow.value = width < NARROW_BELOW
  compact.value = width < COMPACT_BELOW
}

// 响应式的视口状态；在组件里调用时按调用方计数，最后一个调用方销毁时解除监听
export function useViewport(): { narrow: Ref<boolean>; compact: Ref<boolean> } {
  update()
  // 不在组件或 effect 作用域里调用时没有销毁时机，只读一次当前宽度，不挂监听
  if (getCurrentScope()) {
    if (users++ === 0) window.addEventListener('resize', update)
    onScopeDispose(() => {
      if (--users === 0) window.removeEventListener('resize', update)
    })
  }
  return { narrow, compact }
}
