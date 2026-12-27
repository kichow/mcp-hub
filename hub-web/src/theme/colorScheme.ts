// 系统深色模式的媒体查询；index.html 里首屏前执行的内联脚本用的是同一个查询
export const DARK_QUERY = '(prefers-color-scheme: dark)'

// 深浅色跟随系统：系统为深色时给 <html> 加 dark 类，Element Plus 的深色变量和 theme.css 的深色令牌随之生效。
// 首屏的 dark 类已由 index.html 的内联脚本设好，这里再按同样的规则校正一次，并负责之后的切换
export function initColorScheme(win: Window = window): () => void {
  const root = win.document.documentElement
  if (typeof win.matchMedia !== 'function') return () => {}
  const query = win.matchMedia(DARK_QUERY)
  const apply = (dark: boolean) => root.classList.toggle('dark', dark)
  const onChange = (e: { matches: boolean }) => apply(e.matches)
  apply(query.matches)
  query.addEventListener('change', onChange)
  // 返回解除监听的函数
  return () => query.removeEventListener('change', onChange)
}
