import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { parse } from 'yaml'
import { startHarness, type Model } from '../src/harness.ts'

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
