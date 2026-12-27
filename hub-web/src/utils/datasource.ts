// 与服务端 String.trim() 一致。全角空格和不换行空格都可能是库名或前缀的一部分。
export function trimConfigValue(value: string): string {
  let start = 0
  let end = value.length
  while (start < end && value.charCodeAt(start) <= 0x20) start++
  while (end > start && value.charCodeAt(end - 1) <= 0x20) end--
  return value.slice(start, end)
}
