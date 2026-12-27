// 飞书扫码登录：动态加载二维码 SDK，并在收到扫码消息后整页跳转

export const FEISHU_QR_SDK =
  'https://lf-package-cn.feishucdn.com/obj/feishu-static/lark/passport/qrcode/LarkSSOSDKWebQRCode-1.0.3.js'

interface QrLoginHandle {
  matchOrigin: (origin: string) => boolean
  matchData: (data: unknown) => boolean
}
type QrLoginFn = (opts: { id: string; goto: string; width: string; height: string }) => QrLoginHandle

// 同一页面只插入一次脚本；失败后清空，允许下次重试
let pending: Promise<void> | null = null

export function loadQrSdk(timeoutMs = 8000): Promise<void> {
  if (pending) return pending
  const p = new Promise<void>((resolve, reject) => {
    const script = document.createElement('script')
    let timer: ReturnType<typeof setTimeout>
    const fail = (message: string) => {
      clearTimeout(timer)
      script.remove()
      pending = null
      reject(new Error(message))
    }
    script.src = FEISHU_QR_SDK
    script.async = true
    script.onload = () => {
      clearTimeout(timer)
      resolve()
    }
    script.onerror = () => fail('飞书二维码 SDK 加载失败')
    timer = setTimeout(() => fail('飞书二维码 SDK 加载超时'), timeoutMs)
    document.head.appendChild(script)
  })
  pending = p
  return p
}

// 飞书旧版二维码页面的内容要 320×320 才不出滚动条（2026-12-11 实测）；页面上再整体缩放到约 240×240 显示
const QR_SIZE = '320'

// 在容器里渲染二维码；扫码确认后飞书通过 message 事件带回 tmp_code，拼到 goto 上整页跳转。返回移除监听的函数
export function renderQr(containerId: string, goto: string): () => void {
  const qrLogin = (window as unknown as { QRLogin: QrLoginFn }).QRLogin
  const handle = qrLogin({ id: containerId, goto, width: QR_SIZE, height: QR_SIZE })
  // SDK 插入的 iframe 去掉边框，免得缩放后四周多出一圈线
  const frame = document.getElementById(containerId)?.querySelector('iframe')
  if (frame) frame.style.border = '0'
  const onMessage = (e: MessageEvent) => {
    // 来源和数据都要通过 SDK 的校验，才算是飞书发来的扫码消息
    if (!handle.matchOrigin(e.origin) || !handle.matchData(e.data)) return
    window.location.href = `${goto}&tmp_code=${encodeURIComponent(e.data.tmp_code)}`
  }
  window.addEventListener('message', onMessage)
  return () => window.removeEventListener('message', onMessage)
}
