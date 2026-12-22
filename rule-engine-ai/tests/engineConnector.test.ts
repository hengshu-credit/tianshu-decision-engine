import test from 'node:test'
import assert from 'node:assert/strict'
import { Client } from '@modelcontextprotocol/sdk/client/index.js'
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js'

type Registration = { url: string; headers: Record<string, string>; transport: string }

test('内置 MCP 通过官方管理器独占注册，按账户鉴权，停用撤销连接，恢复后旧凭据失效', async () => {
  const original = { fetch: globalThis.fetch, ...process.env }
  const registered = new Map<string, Registration>()
  const tools: string[] = []
  const events = new Map()
  const cleanup: Array<() => void> = []
  const clients: Client[] = []
  let enabled = true
  let mode = 'read-only'
  let decision = 'rejected'
  let executions = 0
  let calls = 0
  const endpoint = 'http://localhost/native-engine'
  const connect = async (entry: Registration) => {
    const client = new Client({ name: 'connector-test', version: '1.0.0' })
    clients.push(client)
    await client.connect(new StreamableHTTPClientTransport(new URL(entry.url), {
      requestInit: { headers: entry.headers },
    }))
    return client
  }
  try {
    process.env.TIANSHU_AI_NATIVE_ENGINE_URL = endpoint
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'account-only'
    globalThis.fetch = async (url, init) => {
      if (!String(url).startsWith(endpoint + '/')) return original.fetch(url, init)
      assert.equal(new Headers(init?.headers).get('x-tianshu-ai-bridge-token'), 'account-only')
      const operation = String(url).split('/').at(-1)
      const { tool } = JSON.parse(String(init?.body))
      if (operation === 'catalog') {
        calls++
        return Response.json({ success: true, data: [{ name: 'prepare_design', description: '设计', _meta: { 'tianshu/mode': 'draft' },
          inputSchema: { required: ['ruleId'], examples: [{ ruleId: '' }] } }] })
      }
      if (operation === 'execute') executions++
      return Response.json({ success: true, data: { operation: tool, mode: 'draft', executed: operation === 'execute' } })
    }
    const { apply } = await import('../plugins/dsh-tianshu-context/index.js?fixture=connector')
    await apply({
      on: (key: string, callback: unknown) => events.set(key, callback),
      effect: (setup: () => () => void) => cleanup.push(setup()),
      sandboxPolicy: { resolve: () => ({ mode }) },
      get: () => ({ request: async () => decision }),
      tools: { register: (def: { name: string }) => tools.push(def.name) },
      mcpManager: { register(name: string, entry: Registration) {
        assert.equal(registered.has(name), false)
        registered.set(name, entry)
        return () => registered.delete(name)
      } },
    }, { engineEnabled: { get: () => enabled } })
    assert.deepEqual(tools, ['tianshu_sftp_list', 'tianshu_sftp_read'])
    const entry = registered.get('tianshu')!
    assert.equal(entry.transport, 'streamable-http')
    assert.equal(new URL(entry.url).hostname, '127.0.0.1')
    assert.ok(!JSON.stringify(entry).includes('account-only'))
    assert.equal((await fetch(entry.url)).status, 403)
    assert.equal((await fetch(entry.url, { headers: { ...entry.headers, origin: 'https://untrusted.example' } })).status, 403)
    const client = await connect(entry)
    assert.equal(client.getServerVersion()?.name, 'tianshu')
    assert.deepEqual((await client.listTools()).tools.map(tool => tool.name), ['engine_catalog', 'engine'])
    assert.ok(calls > 0)
    const catalog = await client.callTool({ name: 'engine_catalog', arguments: { keyword: 'prepare_design' } })
    assert.match(JSON.stringify(catalog.content), /prepare_design/)
    const exec = { name: 'mcp__tianshu__engine', callId: 'call1', signal: new AbortController().signal,
      agent: { session: {} }, arguments: { tool: 'prepare_design', arguments: { ruleId: '9' }, execute: true } }
    const request = async () => {
      const value = await client.callTool({ name: 'engine', arguments: exec.arguments })
      return { isError: false, value, content: value.content }
    }
    const run = () => events.get('tools/execute')(exec, request)
    assert.equal((await request()).value.structuredContent?.executed, false)
    await assert.rejects(run(), /只读/)
    mode = 'workspace-write'
    await assert.rejects(run(), /reject/)
    assert.equal(executions, 0)
    decision = 'allowed-once'
    assert.equal((await run()).value.structuredContent.executed, true)
    assert.equal(executions, 1)
    const sync = events.get('loader/volatile-update')
    await sync()
    assert.equal(registered.get('tianshu'), entry)
    enabled = false
    await sync()
    assert.equal(registered.size, 0)
    await assert.rejects(fetch(entry.url, { headers: entry.headers }))
    enabled = true
    await sync()
    const next = registered.get('tianshu')!
    assert.notEqual(next.headers.Authorization, entry.headers.Authorization)
    assert.equal((await fetch(next.url, { headers: entry.headers })).status, 403)
    assert.equal((await (await connect(next)).listTools()).tools.length, 2)
  } finally {
    for (const dispose of cleanup) dispose()
    await Promise.allSettled(clients.map(client => client.close()))
    globalThis.fetch = original.fetch
    for (const key of ['TIANSHU_AI_NATIVE_SFTP_TOKEN', 'TIANSHU_AI_NATIVE_ENGINE_URL']) {
      if (original[key] === undefined) delete process.env[key]
      else process.env[key] = original[key]
    }
  }
  assert.equal(registered.size, 0)
})
