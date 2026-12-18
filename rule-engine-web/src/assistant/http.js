export function isLoopback(host) {
  return ['localhost', '127.0.0.1', '[::1]'].includes(host)
}
export function endpoint(input) {
  let value
  if (!/^https?:\/\//i.test(input.trim())) throw Error('请输入以 https:// 或 http:// 开头的完整地址。')
  try {
    value = new URL(input.trim())
  } catch {
    throw Error('请输入包含协议和主机的完整地址。')
  }
  if (value.username || value.password || value.search || value.hash)
    throw Error('地址中不能包含用户名、密码、查询参数或片段。')
  if (value.protocol !== 'https:' && !(value.protocol === 'http:' && isLoopback(value.hostname)))
    throw Error('远程地址请使用 HTTPS，本机 HTTP 请使用 localhost 或 127.0.0.1。')
  return value
}
export async function checkedFetch(url, options = {}) {
  let res
  try {
    res = await fetch(url, {
      ...options,
      credentials: 'omit',
      redirect: 'error',
      referrerPolicy: 'no-referrer',
      cache: 'no-store',
    })
  } catch (e) {
    if (options.signal?.aborted) throw Error('连接超时或请求已取消。')
    throw Error('无法连接。请检查服务地址、网络、浏览器本地网络权限和服务端的跨域配置。')
  }
  if (!res.ok) {
    if (res.status === 401 || res.status === 403)
      throw Error('访问被拒绝（' + res.status + '），请核对鉴权与允许的来源。')
    throw Error('服务返回 HTTP ' + res.status + '，请检查地址和协议。')
  }
  return res
}
export async function readLimited(response, max = 2 * 1024 * 1024) {
  if (!response.body) throw Error('服务返回空内容。')
  const reader = response.body.getReader(),
    parts = []
  let size = 0
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      size += value.length
      if (size > max) throw Error('响应文件过大。')
      parts.push(value)
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
  return new Blob(parts)
}
export async function asJSON(response) {
  const body = await readLimited(response)
  try {
    return JSON.parse(await body.text())
  } catch {
    throw Error('未收到可识别的 JSON 响应。')
  }
}
