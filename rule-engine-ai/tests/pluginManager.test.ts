import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { spawn } from 'node:child_process'
import { createInterface } from 'node:readline'
import { once } from 'node:events'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parse } from 'yaml'
import { startHarness, type Model } from '../src/harness.ts'
import { createPluginControl } from '../src/pluginControl.ts'

type WorkerPluginPacket = {
  pluginManagerResult?: {
    entries?: { rows?: { entryId?: string; enabled?: boolean }[] }[]
  }
  error?: string
}

async function controlCallFromWorker(
  child: { stdin: { write(data: string): boolean } },
  lines: AsyncIterator<string>,
  request: Record<string, unknown>,
) {
  child.stdin.write(JSON.stringify(request) + '\n')
  for (;;) {
    const line = await lines.next()
    if (line.done) throw new Error('worker 在插件管理回执前退出')
    const packet = JSON.parse(line.value) as WorkerPluginPacket
    if (packet.error) throw new Error(packet.error)
    if (packet.pluginManagerResult) return packet
  }
}

test('原生 plugin_manager 插件已挂载并进入模型工具清单', { timeout: 60000 }, async () => {
  const requests: Record<string, unknown>[] = []
  const server = createServer(async (req, res) => {
    let raw = ''
    for await (const chunk of req) raw += chunk
    if (req.url !== '/v1/chat/completions') {
      res.writeHead(404)
      res.end()
      return
    }
    const body = JSON.parse(raw) as Record<string, unknown>
    requests.push(body)
    res.writeHead(200, { 'content-type': 'text/event-stream' })
    const model = body.model
    for (const [content, finishReason] of [['已读取', null], ['', 'stop']]) {
      res.write(
        'data: ' +
          JSON.stringify({
            id: 'plugin-manager-test',
            object: 'chat.completion.chunk',
            created: 1700000000,
            model,
            choices: [{ index: 0, delta: content ? { content } : {}, finish_reason: finishReason }],
          }) +
          '\n\n',
      )
    }
    res.end('data: [DONE]\n\n')
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const origin = 'http://127.0.0.1:' + (server.address() as { port: number }).port + '/v1'
  const root = await mkdtemp(join(tmpdir(), 'tianshu-plugin-manager-test-'))
  const model: Model = {
    id: 'plugin-manager-test',
    model: 'plugin-manager-model',
    baseUrl: origin,
    api: 'openai-completions',
    token: 'test-token',
  }
  let harness: Awaited<ReturnType<typeof startHarness>> | undefined
  try {
    harness = await startHarness(model, root, 'workspace-write')
    const result = await harness.session('plugin-manager-session').run('列出当前插件')
    assert.equal(result.finalResponse, '已读取')
    const requestTools = (requests[0].tools as { function: { name: string } }[]).map((tool) => tool.function.name)
    assert.ok(requestTools.includes('plugin_manager'), requestTools.join(','))

    const patch = parse(await readFile(join(root, 'limits.yml'), 'utf8')) as { insert?: { id: string; name?: string }[] }[]
    const inserted = patch.find((row) => row.insert)?.insert ?? []
    assert.equal(inserted.find((row) => row.id === 'plugin-manager')?.name, '@deepseek-ai/dsh-plugin-manager')
    assert.equal(inserted.find((row) => row.id === 'tool-plugin-manager')?.name, '@deepseek-ai/dsh-plugin-manager/tools')
  } finally {
    await harness?.close()
    server.closeAllConnections()
    server.close()
    await rm(root, { recursive: true, force: true })
  }
})

test('plugin_manager 复用原生 profile 清单操作', { timeout: 60000 }, async () => {
  const requests: Record<string, unknown>[] = []
  let requestCount = 0
  const server = createServer(async (req, res) => {
    let raw = ''
    for await (const chunk of req) raw += chunk
    if (req.url !== '/v1/chat/completions') {
      res.writeHead(404)
      res.end()
      return
    }
    const body = JSON.parse(raw) as Record<string, unknown>
    requests.push(body)
    requestCount++
    const delta = requestCount === 1
      ? {
          tool_calls: [{
            index: 0,
            id: 'plugin-manager-list',
            type: 'function',
            function: { name: 'plugin_manager', arguments: '{"action":"list_plugins","offset":0,"limit":10}' },
          }],
        }
      : { content: '已完成' }
    const finishReason = requestCount === 1 ? 'tool_calls' : null
    res.writeHead(200, { 'content-type': 'text/event-stream' })
    for (const frame of [
      { delta, finish_reason: finishReason },
      { delta: {}, finish_reason: 'stop' },
    ]) {
      res.write(
        'data: ' +
          JSON.stringify({
            id: 'plugin-manager-call-test',
            object: 'chat.completion.chunk',
            created: 1700000000,
            model: body.model,
            choices: [{ index: 0, ...frame }],
          }) +
          '\n\n',
      )
    }
    res.end('data: [DONE]\n\n')
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const root = await mkdtemp(join(tmpdir(), 'tianshu-plugin-manager-call-test-'))
  let harness: Awaited<ReturnType<typeof startHarness>> | undefined
  try {
    harness = await startHarness({
      id: 'plugin-manager-call-test',
      model: 'plugin-manager-call-model',
      baseUrl: 'http://127.0.0.1:' + (server.address() as { port: number }).port + '/v1',
      api: 'openai-completions',
      token: 'test-token',
    }, root, 'danger-full-access')
    const result = await harness.session('plugin-manager-call-session').run('列出当前插件')
    assert.equal(result.finalResponse, '已完成')
    assert.equal(requests.length, 2)
    assert.match(JSON.stringify(requests[1].messages), /plugin-manager-list/)
    assert.match(JSON.stringify(requests[1].messages), /plugin_manager/)
  } finally {
    await harness?.close()
    server.closeAllConnections()
    server.close()
    await rm(root, { recursive: true, force: true })
  }
})

test('控制台桥接命令可在 worker 内调用原生 profile manager', { timeout: 60000 }, async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-plugin-manager-worker-test-'))
  const child = spawn(process.execPath, [fileURLToPath(new URL('../src/worker.ts', import.meta.url))], {
    stdio: ['pipe', 'pipe', 'inherit'],
    windowsHide: true,
    env: { ...process.env, TIANSHU_AI_TEMP: root, TIANSHU_AI_PROFILE_HOME: join(root, 'profile') },
  })
  const lines = createInterface({ input: child.stdout })[Symbol.asyncIterator]()
  try {
    const result = await controlCallFromWorker(child, lines, {
    model: {
      id: 'plugin-manager-worker-test',
      model: 'plugin-manager-worker-model',
      baseUrl: 'http://127.0.0.1:1/v1',
      api: 'openai-completions',
      token: 'test-token',
    },
    permissionMode: 'danger-full-access',
    pluginManager: { action: 'list_plugins', offset: 0, limit: 5 },
    })
    assert.ok(Array.isArray(result?.pluginManagerResult?.entries))
    const bundles = await controlCallFromWorker(child, lines, {
      model: {
        id: 'plugin-manager-worker-test',
        model: 'plugin-manager-worker-model',
        baseUrl: 'http://127.0.0.1:1/v1',
        api: 'openai-completions',
        token: 'test-token',
      },
      permissionMode: 'danger-full-access',
      pluginManager: { action: 'list_bundles', offset: 0, limit: 100 },
    })
    const row = bundles.pluginManagerResult?.entries
      ?.flatMap((bundle) => bundle.rows || [])
      .find((item) => item.entryId)
    assert.equal(typeof row?.enabled, 'boolean')
  } finally {
    child.stdin.end()
    const timer = setTimeout(() => child.kill(), 5000)
    if (child.exitCode === null) await once(child, 'exit')
    clearTimeout(timer)
    await rm(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
  }
})

test('插件 profile 在 HMR 或重启后保持原生管理结果', { timeout: 60000 }, async () => {
  const root = await mkdtemp(join(tmpdir(), 'tianshu-plugin-manager-restart-test-'))
  const profileHome = join(root, 'profile')
  const control = await createPluginControl()
  const model: Model = {
    id: 'plugin-manager-restart-test',
    model: 'plugin-manager-restart-model',
    baseUrl: 'http://127.0.0.1:1/v1',
    api: 'openai-completions',
    token: 'test-token',
  }
  let harness: Awaited<ReturnType<typeof startHarness>> | undefined
  try {
    harness = await startHarness(model, root, 'danger-full-access', profileHome, control)
    const changed = await control.call({ action: 'set_plugin', target: 'include:session-title', enabled: false }) as {
      application?: string
    }
    assert.ok(['applied', 'restart-required'].includes(changed.application || ''), JSON.stringify(changed))
    await harness.close()
    harness = await startHarness(model, root, 'danger-full-access', profileHome, control)
    const listing = await control.call({ action: 'list_plugins', offset: 0, limit: 100 }) as {
      entries?: { entryId?: string; enabled?: boolean }[]
    }
    const row = listing.entries?.find((entry) => entry.entryId === 'include:session-title')
    assert.equal(row?.enabled, false)
  } finally {
    await harness?.close()
    await control.close()
    await rm(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
  }
})
