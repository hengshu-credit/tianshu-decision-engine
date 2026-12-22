import { endpoint, checkedFetch, asJSON } from './http.js'
export const engineService = Object.freeze({ name: '天枢 MCP', auth: 'none' })
export async function discoverTools(config, secret, signal) {
  return (await mcpRequest(config, secret, signal, null, true)).map((t) => t.name)
}
// Streamable HTTP 服务可用 JSON 或 SSE 返回同一次请求的结果。
async function rpcResult(response, id, local) {
  const check = (packet) => {
    if (!packet || packet.jsonrpc !== '2.0' || packet.id !== id) throw Error('MCP 响应与请求不匹配。')
    if (packet.error) {
      if (local && packet.error.message) throw Error(String(packet.error.message).slice(0, 240))
      throw Error('MCP 请求失败，错误码 ' + String(packet.error.code).slice(0, 8))
    }
    if (!packet.result) throw Error('MCP 没有返回结果。')
    return packet.result
  }
  if (!response.headers.get('content-type')?.includes('text/event-stream')) return check(await asJSON(response))
  const reader = response.body.getReader(),
    decoder = new TextDecoder()
  let pending = '',
    length = 0
  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      length += value.length
      if (length > 2097152) throw Error('工具目录响应过大。')
      pending += decoder.decode(value, { stream: true })
      const frames = pending.split(/\r?\n\r?\n/)
      pending = frames.pop()
      for (const frame of frames) {
        const data = frame
          .split(/\r?\n/)
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).trimStart())
          .join('\n')
        if (!data) continue
        let packet
        try {
          packet = JSON.parse(data)
        } catch {
          throw Error('MCP 事件流格式异常。')
        }
        if (packet.id === id) return check(packet)
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
  throw Error('MCP 事件流结束，未收到对应结果。')
}
const versions = ['2025-11-25', '2025-06-18', '2025-03-26']
export async function mcpRequest(config, secret, signal, call, preview = false) {
  // 内置服务只使用本站固定地址与登录会话。外部地址始终省略浏览器凭据。
  const local = config === engineService
  const url = local ? '/api/rule/ai/mcp' : endpoint(config.url)
  const headers = { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream' }
  if (config.auth === 'bearer' || config.auth === 'oauth') {
    if (config.auth === 'oauth' && !secret) throw Error('请先完成 OAuth 授权。')
    if (!secret) throw Error('请填写本次连接使用的 Bearer Token。')
    headers.Authorization = 'Bearer ' + secret
  }
  let seq = 0
  async function rpc(method, params, notify = false) {
    const id = notify ? undefined : ++seq
    const body = JSON.stringify({ jsonrpc: '2.0', id, method, params })
    const res = local
      ? await fetch(url, {
          signal,
          headers,
          body,
          method: 'POST',
          redirect: 'error',
          credentials: 'same-origin',
        })
      : await checkedFetch(url, { signal, headers, body, method: 'POST' })
    if (!res.ok) throw Error('天枢 MCP 请求失败，请检查登录与授权')
    if (notify) {
      await res.body?.cancel()
      return
    }
    const session = res.headers.get('Mcp-Session-Id')
    if (session) headers['Mcp-Session-Id'] = session
    return rpcResult(res, id, local)
  }
  try {
    const hello = await rpc('initialize', {
      protocolVersion: versions[0],
      capabilities: {},
      clientInfo: { name: 'tianshu-assistant', version: '1.0.0' },
    })
    if (!versions.includes(hello.protocolVersion)) throw Error('该服务不支持当前 MCP 协议版本。')
    headers['MCP-Protocol-Version'] = hello.protocolVersion
    await rpc('notifications/initialized', {}, true)
    if (!hello.capabilities?.tools) {
      if (call) throw Error('服务已停止提供工具')
      return []
    }
    // 内置工具由服务端在 tools/call 按登录身份重新鉴权。外部服务仍逐页核验只读声明。
    if (local && call) {
      call.onStart?.()
      const result = await rpc('tools/call', { name: call.name, arguments: call.args })
      const value = result.structuredContent ?? result.content
      if (result.isError || value == null || JSON.stringify(value).length > 62000) throw Error('天枢工具未返回有效回执')
      return value
    }
    let cursor
    const tools = new Map()
    const seen = new Set()
    for (let i = 0; i < 20; i++) {
      const result = await rpc('tools/list', cursor ? { cursor } : {})
      if (!Array.isArray(result.tools)) throw Error('MCP 工具列表格式不正确。')
      for (const tool of result.tools) {
        if (typeof tool?.name !== 'string' || !tool.name || tool.name.length > 256)
          throw Error('工具缺少有效名称。')
        if (local || preview || (tool.annotations?.readOnlyHint === true && tool.annotations.destructiveHint !== true))
          tools.set(tool.name, tool)
      }
      if (!result.nextCursor) {
        if (!call) return [...tools.values()]
        if (!tools.has(call.name)) throw Error('该工具不存在、权限已收回或未声明只读。')
        call.onStart?.()
        const result = await rpc('tools/call', { name: call.name, arguments: call.args })
        if (result.isError) throw Error('MCP 工具执行失败，请核对参数。')
        const value = result.structuredContent ?? result.content
        if (value == null || JSON.stringify(value).length > 62000) throw Error('MCP 结果为空或超过大小限制。')
        return value
      }
      if (seen.has(result.nextCursor)) throw Error('MCP 分页游标重复')
      seen.add(result.nextCursor)
      cursor = result.nextCursor
    }
    throw Error('工具目录超过分页上限。')
  } finally {
    if (!local && headers['Mcp-Session-Id'] && !signal.aborted) {
      // 仅结束本次探测创建的会话，服务可以拒绝客户端清理。
      await fetch(url, {
        headers,
        signal,
        method: 'DELETE',
        redirect: 'error',
        credentials: 'omit',
        referrerPolicy: 'no-referrer',
      }).catch(() => {})
    }
  }
}
