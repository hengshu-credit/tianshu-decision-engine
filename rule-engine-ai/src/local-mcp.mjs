/**
 * 只在用户电脑运行。命令或上游地址由启动者在本机指定，浏览器无法修改。
 * 只向指定控制台来源开放只读工具。无需将本机端口暴露给服务器。
 */
import { createServer } from 'node:http'
import { randomBytes, timingSafeEqual } from 'node:crypto'
import { Client } from '@modelcontextprotocol/sdk/client/index.js'
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js'
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js'

const [site, mode, target, ...args] = process.argv.slice(2)
if (!site || !target || !['--stdio', '--http'].includes(mode))
  throw Error('用法：node src/local-mcp.mjs 控制台来源 --stdio 程序 [参数...] 或 --http 本机地址')
const local = (url) => ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname)
const origin = new URL(site)
if (origin.origin !== site || !(origin.protocol === 'https:' || (origin.protocol === 'http:' && local(origin))))
  throw Error('请指定一个完整的控制台来源，使用 HTTPS 或本机 HTTP，不带路径')
const port = Number(process.env.TIANSHU_BRIDGE_PORT || 18762)
if (!Number.isInteger(port) || port < 1024 || port > 65535) throw Error('端口范围为 1024 至 65535')
const secret = process.env.TIANSHU_BRIDGE_TOKEN || randomBytes(24).toString('hex')
if (secret.length < 24) throw Error('本机桥接令牌至少 24 字符')
const expected = Buffer.from('Bearer ' + secret)
const client = new Client({ name: 'tianshu-local', version: '1.0.0' })
let transport
if (mode === '--stdio') {
  transport = new StdioClientTransport({ command: target, args, stderr: 'inherit' })
} else {
  const url = new URL(target)
  if (
    !local(url) ||
    !['http:', 'https:'].includes(url.protocol) ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  )
    throw Error('上游须为无凭据的本机 MCP 地址')
  transport = new StreamableHTTPClientTransport(url, {
    requestInit: {
      redirect: 'error',
      headers: process.env.TIANSHU_LOCAL_MCP_TOKEN
        ? { Authorization: 'Bearer ' + process.env.TIANSHU_LOCAL_MCP_TOKEN }
        : {},
    },
    fetch: (input, init) => fetch(input, { ...init, redirect: 'error', signal: AbortSignal.timeout(20000) }),
  })
}
await client.connect(transport)
async function list() {
  let cursor
  const tools = []
  for (let page = 0; page < 20; page++) {
    const result = await client.listTools(cursor ? { cursor } : undefined)
    tools.push(
      ...result.tools.filter(
        (t) => t.annotations?.readOnlyHint === true && t.annotations.destructiveHint !== true,
      ),
    )
    if (!result.nextCursor) return tools
    cursor = result.nextCursor
  }
  throw Error('工具目录过大')
}
const server = createServer(async (req, res) => {
  function end(status, body = '') {
    res.writeHead(status)
    res.end(body)
  }
  if (req.url !== '/mcp' || req.headers.host !== '127.0.0.1:' + port || req.headers.origin !== site)
    return end(403)
  res.setHeader('Access-Control-Allow-Origin', site)
  res.setHeader('Access-Control-Allow-Methods', 'POST, OPTIONS')
  res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type, MCP-Protocol-Version')
  res.setHeader('Access-Control-Allow-Private-Network', 'true')
  res.setHeader('Cache-Control', 'no-store')
  if (req.method === 'OPTIONS') return end(204)
  if (req.method !== 'POST') return end(405)
  const received = Buffer.from(req.headers.authorization || '')
  if (received.length !== expected.length || !timingSafeEqual(expected, received)) return end(401)
  if (!req.headers['content-type']?.startsWith('application/json')) return end(415)
  let id = null
  res.setHeader('Content-Type', 'application/json')
  try {
    const parts = []
    let size = 0
    for await (const chunk of req) {
      if ((size += chunk.length) > 131072) return end(413)
      parts.push(chunk)
    }
    const packet = JSON.parse(Buffer.concat(parts).toString())
    if (packet.jsonrpc !== '2.0') return end(400)
    id = packet.id
    let result
    if (packet.method === 'notifications/initialized') return end(202)
    if (packet.method === 'initialize')
      result = {
        protocolVersion: '2025-11-25',
        capabilities: { tools: {} },
        serverInfo: { name: 'tianshu-local', version: '1.0.0' },
      }
    else if (packet.method === 'tools/list') result = { tools: await list() }
    else if (packet.method === 'tools/call') {
      const { name, arguments: parameters } = packet.params
      if (!(await list()).some((t) => t.name === name)) throw Error('工具未授权')
      result = await client.callTool({ name, arguments: parameters })
    } else if (packet.method === 'ping') result = {}
    else throw Error('不支持此方法')
    const response = JSON.stringify({ jsonrpc: '2.0', id, result })
    if (Buffer.byteLength(response) > 2097152) throw Error('响应过大')
    end(200, response)
  } catch {
    end(200, JSON.stringify({ jsonrpc: '2.0', id, error: { code: -32602, message: '工具不可用或参数错误' } }))
  }
})
server.listen(port, '127.0.0.1', () => {
  console.log('本机地址 http://127.0.0.1:' + port + '/mcp，允许来源 ' + site)
  if (!process.env.TIANSHU_BRIDGE_TOKEN) console.log('本次 Bearer Token（仅供本机输入） ' + secret)
})
async function close() {
  server.close()
  server.closeAllConnections()
  if (transport.sessionId) await transport.terminateSession().catch(() => {})
  await client.close()
}
process.once('SIGINT', close)
process.once('SIGTERM', close)
