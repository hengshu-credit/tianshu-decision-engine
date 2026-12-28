import { once } from 'node:events'
import { createServer } from 'node:http'
import test from 'node:test'
import assert from 'node:assert/strict'

test('助手原件上传等待长回执，迁移取消时断开在途连接，不重复派单', { timeout: 10000 }, async t => {
  const started = Promise.withResolvers<void>()
  const disconnected = Promise.withResolvers<void>()
  const calls: string[] = []
  const server = createServer(async (req, res) => {
    assert.equal(req.headers['x-tianshu-ai-bridge-token'], 'fixture')
    const chunks = []
    for await (const chunk of req) chunks.push(chunk)
    const { tool } = JSON.parse(Buffer.concat(chunks).toString())
    const execute = req.url === '/native-engine/execute'
    if (execute) {
      calls.push(tool)
      if (tool === 'prepare_import') {
        res.once('close', () => disconnected.resolve())
        started.resolve()
        return
      }
    }
    res.end(JSON.stringify({ success: true, data: { operation: tool, mode: 'draft', executed: execute } }))
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => { server.closeAllConnections(); server.close() })
  const address = server.address()
  assert.ok(address && typeof address === 'object')
  const env = {
    TIANSHU_AI_NATIVE_ENGINE_URL: 'http://127.0.0.1:' + address.port + '/native-engine',
    TIANSHU_AI_NATIVE_SFTP_TOKEN: 'fixture',
  }
  for (const [key, value] of Object.entries(env)) {
    const previous = process.env[key]
    process.env[key] = value
    t.after(() => {
      if (previous === undefined) delete process.env[key]
      else process.env[key] = previous
    })
  }
  const wire = globalThis.fetch
  t.mock.method(globalThis, 'fetch', (input: RequestInfo | URL, init?: RequestInit) => {
    assert.equal(String(input), env.TIANSHU_AI_NATIVE_ENGINE_URL + '/query')
    return wire(input, init)
  })
  const { apply } = await import('../plugins/dsh-tianshu-context/index.js?fixture=native-upload')
  const tools = new Map()
  apply({
    on() {},
    tools: { register: (tool: { name: string }) => tools.set(tool.name, tool) },
    sandboxPolicy: { resolve: () => ({ mode: 'danger-full-access' }) },
    get() {},
  })
  const engine = tools.get('tianshu_engine')
  assert.equal(engine.timeoutMs, 1_800_000)
  const controller = new AbortController()
  const run = (tool: string) => engine.execute({ tool, arguments: {}, execute: true },
    { agent: { session: {} }, signal: controller.signal, callId: 'call' })
  assert.equal((await run('prepare_model_upload')).executed, true)
  const result = run('prepare_import')
  await started.promise
  controller.abort()
  await assert.rejects(result, { name: 'AbortError' })
  await disconnected.promise
  assert.deepEqual(calls, ['prepare_model_upload', 'prepare_import'])
})
