import { createServer } from 'node:http'
import { randomUUID } from 'node:crypto'
import { once } from 'node:events'
import { Server } from '@modelcontextprotocol/sdk/server/index.js'
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js'
import { CallToolRequestSchema, ListToolsRequestSchema } from '@modelcontextprotocol/sdk/types.js'

const name = 'tianshu'
export const engineName = 'mcp__tianshu__engine'

function response(data) {
  return {
    content: [{ type: 'text', text: JSON.stringify(data) }],
    ...(Array.isArray(data) ? {} : { structuredContent: data }),
  }
}

// 每次启用独占一个回环地址和一次性进程凭据。管理器只拿到该凭据，无法取得天枢桥接令牌。
// MCP 侧只提供查询和预检。实际业务写入留在持有真实会话、审批和取消信号的工具执行层。
export async function openConnector({ catalog, engine, list, query }) {
  const secret = 'Bearer ' + randomUUID()
  const tools = [catalog, engine].map(({ name, description, parameters }) => ({
    name: name.replace(/^tianshu_/, ''), description, inputSchema: parameters,
  }))
  const stop = new AbortController()
  // 无状态 HTTP 请求共享本次启用的账户目录，停用后新连接会使用独立的缓存键。
  const catalogScope = {}
  const http = createServer(async (req, res) => {
    if (req.headers.authorization !== secret || req.headers.origin || req.headers.host !== address) {
      res.writeHead(403).end()
      return
    }
    if (req.method !== 'POST' || req.url !== '/mcp') {
      res.writeHead(405, { Allow: 'POST' }).end()
      return
    }
    const server = new Server({ name, version: '1.0.0' }, { capabilities: { tools: {} } })
    const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined, enableJsonResponse: true })
    const closed = new AbortController()
    const signal = AbortSignal.any([stop.signal, closed.signal])
    res.once('close', () => {
      closed.abort()
      void server.close().catch(() => {})
    })
    server.setRequestHandler(ListToolsRequestSchema, async () => {
      // 官方 probe 和首次同步均验证当前账户确实能读取业务目录。
      await list({ signal, catalogScope }, true)
      return { tools }
    })
    server.setRequestHandler(CallToolRequestSchema, async ({ params }) => {
      const args = params.arguments ?? {}
      if (params.name === 'engine_catalog') return response(await catalog.execute(args, { signal, catalogScope }))
      if (params.name !== 'engine') throw Error('未知的天枢工具')
      return response(await query(args, signal))
    })
    try {
      await server.connect(transport)
      await transport.handleRequest(req, res)
    } catch {
      if (!res.headersSent) res.writeHead(500)
      res.end()
    }
  })
  http.listen(0, '127.0.0.1')
  await once(http, 'listening')
  const address = '127.0.0.1:' + http.address().port
  return {
    entry: { transport: 'streamable-http', url: 'http://' + address + '/mcp',
      headers: { Authorization: secret }, toolCallTimeoutMs: engine.timeoutMs },
    signal: stop.signal,
    close() {
      stop.abort()
      http.close()
      http.closeAllConnections()
    },
  }
}

export function mountConnector(ctx, enabled, gateway) {
  let current
  function stop() {
    const previous = current
    current = undefined
    previous?.connector.close()
    previous?.remove()
  }
  let generation = 0
  async function sync() {
    if (enabled.get() === Boolean(current)) return
    const ticket = ++generation
    if (!enabled.get()) return stop()
    const connector = await openConnector(gateway)
    if (ticket !== generation || !enabled.get()) return connector.close()
    try {
      const remove = ctx.mcpManager.register(name, connector.entry)
      current = { connector, remove }
    } catch (error) {
      connector.close()
      throw error
    }
  }
  ctx.effect(() => () => { generation++; stop() }, 'tianshu: release MCP connector')
  ctx.on('loader/volatile-update', sync)
  ctx.on('tools/execute', async (exec, next) => {
    const owner = current
    if (exec.name !== engineName || !owner) return next()
    const result = await next()
    if (result.isError) return result
    const preflight = result.value?.structuredContent
    if (!preflight || preflight.executed !== false || preflight.operation !== exec.arguments?.tool) return result
    const signal = AbortSignal.any([exec.signal, owner.connector.signal])
    signal.throwIfAborted()
    const completed = await gateway.complete(exec.arguments, { ...exec, signal }, preflight)
    const value = response(completed)
    return { ...result, value, content: value.content }
  })
  return sync()
}
