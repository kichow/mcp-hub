// 复制文本：安全上下文用异步剪贴板接口，其余（如纯 HTTP 部署）退回隐藏文本框加 execCommand
export async function copyText(text: string): Promise<boolean> {
  if (window.isSecureContext && navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 被拒绝时继续走兜底方案
    }
  }
  return fallbackCopy(text)
}

function fallbackCopy(text: string): boolean {
  if (typeof document.execCommand !== 'function') return false
  const area = document.createElement('textarea')
  area.value = text
  area.readOnly = true
  area.style.position = 'fixed'
  area.style.top = '-1000px'
  area.style.left = '-1000px'
  area.style.opacity = '0'
  document.body.appendChild(area)
  try {
    area.select()
    return document.execCommand('copy')
  } catch {
    return false
  } finally {
    // 无论成败都立即移除，避免令牌原文留在页面里
    area.remove()
  }
}

export const COPY_OK = '已复制'
export const COPY_FAIL = '复制失败，请手动选择复制'
