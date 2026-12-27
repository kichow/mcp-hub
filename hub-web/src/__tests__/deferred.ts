// 由测试控制请求的返回顺序，不依赖网络或定时器。
export function deferred<T = void>() {
  let resolve!: (result: T) => void
  let reject!: (error: unknown) => void
  const promise = new Promise<T>((ok, fail) => {
    resolve = ok
    reject = fail
  })
  return { promise, resolve, reject }
}
