import test from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import { createInterface } from 'node:readline'
import { once } from 'node:events'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { mkdtemp, readdir, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { parse } from 'yaml'
import { skillInput } from '../src/extensions.ts'

const skill = (code: string) => ({
  name: 'SKILL.md',
  mime: 'text/plain',
  content: '---\nname: check-count\ndescription: count files\n---\nCount\n```tianshu-js\n' + code + '\n```',
})
test('Skill 脚本只能处理显式传入的内容，不能使用文件系统或 Node 服务', async () => {
  const output = await skillInput(skill('return [typeof process,typeof require,typeof fetch,input.n+1]'), {
    n: 4,
  })
  assert.deepEqual(output.result, ['undefined', 'undefined', 'undefined', 5])
  await assert.rejects(() => skillInput(skill('while(true){}'), {}))
  await assert.rejects(() => skillInput({ ...skill('return 1'), content: 'bad' }, {}))
})

test('真实 DSH 子进程执行多轮、计划命令与外部技能，MCP 调用结果进入模型请求', { timeout: 60000 }, async () => {
  const nonce = randomUUID()
  let release!: () => void
  const firstText = new Promise<void>((resolve) => { release = resolve })
  const sent: { model: string; reasoning_effort?: string; thinking?: { type: string } }[] = []
  const calls: string[] = [],
    prompts: string[] = [],
    tools: string[] = []
  const server = createServer(async (req, res) => {
    let raw = ''
    for await (const chunk of req) raw += chunk
    if (req.url === '/mcp') {
      if (req.headers.authorization !== 'Bearer mcp-test') {
        res.writeHead(401)
        res.end()
        return
      }
      if (req.method !== 'POST') {
        res.writeHead(405)
        res.end()
        return
      }
      const { method, id, params } = JSON.parse(raw)
      calls.push(method)
      if (method === 'notifications/initialized') {
        res.writeHead(202)
        res.end()
        return
      }
      const result =
        method === 'initialize'
          ? {
              protocolVersion: '2025-11-25',
              capabilities: { tools: {} },
              serverInfo: { name: 'local', version: '1' },
            }
          : method === 'tools/list'
            ? params?.cursor === 'another-page'
              ? {
                  tools: [
                    { name: 'review', annotations: { readOnlyHint: true }, inputSchema: { type: 'object' } },
                  ],
                }
              : { tools: [], nextCursor: 'another-page' }
            : method === 'tools/call' && params.name === 'review' && params.arguments.item === 'sample'
              ? { content: [{ type: 'text', text: nonce }] }
              : { isError: true }
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ jsonrpc: '2.0', id, result }))
      return
    }
    if (req.url !== '/v1/chat/completions' || req.headers.authorization !== 'Bearer test-model') {
      res.writeHead(404)
      res.end()
      return
    }
    const data = JSON.parse(raw)
    sent.push(data)
    prompts.push(JSON.stringify(data.messages))
    tools.push(...(data.tools || []).map((row: any) => row.function.name))
    res.writeHead(200, { 'content-type': 'text/event-stream' })
    for (const [delta, finish_reason] of [
      [{ role: 'assistant', reasoning_content: 'private reasoning' }, null],
      [{ content: 'review' }, null],
      [{ content: 'ed' }, null],
      [{}, 'stop'],
    ]) {
      res.write(
        'data: ' +
          JSON.stringify({
            id: 'c-1',
            object: 'chat.completion.chunk',
            created: 1700000000,
            model: data.model,
            choices: [{ index: 0, delta, finish_reason }],
          }) +
          '\n\n',
      )
      if (sent.length === 1 && typeof delta === 'object' && delta && 'content' in delta && delta.content === 'review') {
        // 首段必须在供应商结束响应之前到达 worker 的输出端。
        const timeout = setTimeout(() => res.destroy(), 6000)
        await firstText
        clearTimeout(timeout)
      }
    }
    res.end('data: [DONE]\n\n')
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const origin = 'http://127.0.0.1:' + (server.address() as { port: number }).port
  const temp = await mkdtemp(join(tmpdir(), 'tianshu-worker-test-'))
  // sdk-minimal 隐藏运行时上下文，直接核对本轮子进程实际加载的补丁。
  async function checkMode(mode: string, policy: string) {
    const [root] = await readdir(temp)
    const config = parse(await readFile(join(temp, root, 'limits.yml'), 'utf8'))
    assert.equal(config.find((p: { id: string }) => p.id === 'sandbox-policy').config.mode, mode)
    const plugins = config.find((p: { insert: unknown }) => p.insert).insert
    assert.equal(plugins.find((p: { id: string }) => p.id === 'approval').config.policy, policy)
    type Plugin = { id: string; config?: Record<string, unknown> }
    const byId = new Map<string, Plugin>((plugins as Plugin[]).map((plugin) => [plugin.id, plugin]))
    assert.equal(byId.get('tool-web')?.config?.search, false)
    assert.equal(byId.get('tool-web')?.config?.fetch, true)
    assert.equal(byId.get('tool-fs-search')?.config?.sampleOverCapGlobResults, false)
    assert.equal(byId.get('tool-todo')?.config?.allowParallelInProgress, false)
  }
  const child = spawn(process.execPath, [fileURLToPath(new URL('../src/worker.ts', import.meta.url))], {
    stdio: ['pipe', 'pipe', 'inherit'],
    windowsHide: true,
    env: { ...process.env, TIANSHU_AI_TEMP: temp },
  })
  const replies = createInterface({ input: child.stdout })[Symbol.asyncIterator]()
  async function run(text: string, extra = {}, reasoningEffort = 'high') {
    child.stdin.write(
      JSON.stringify({
        model: {
          id: 'test',
          model: 'test-model',
          baseUrl: origin + '/v1',
          api: 'openai-completions',
          token: 'test-model',
          thinkingFormat: 'deepseek',
          efforts: ['off', 'low', 'high', 'max'],
          reasoningEffort,
        },
        text,
        attachments: [],
        context: {},
        ...extra,
      }) + '\n',
    )
    const stages: string[] = []
    const deltas: {delta: string, reset: boolean}[] = []
    const traces: Record<string, unknown>[] = []
    for (;;) {
      const line = await replies.next()
      if (line.done) throw Error('DSH worker 在响应前退出')
      const packet = JSON.parse(line.value)
      if (packet.delta) {
        release()
        deltas.push(packet)
        continue
      }
      if (packet.trace && !packet.answer) {
        release()
        traces.push(packet.trace)
        continue
      }
      if (!packet.stage) return { ...packet, stages, deltas, traces }
      stages.push(packet.stage)
    }
  }
  try {
    const response = await run('summarize files', {
      stream: true,
      permissionMode: 'workspace-write',
      skill: 'SKILL.md',
      attachments: [
        skill('return {fileCount:input.files.length}'),
        { name: 'input.txt', mime: 'text/plain', content: 'sample' },
      ],
      tool: { id: 'team', url: origin + '/mcp', tool: 'review', token: 'mcp-test' },
      arguments: { item: 'sample' },
    })
    assert.equal(response.answer, 'reviewed', JSON.stringify(response))
    assert.deepEqual(response.deltas, [{ delta: 'review', reset: true }, { delta: 'ed', reset: false }])
    assert.ok(response.traces.some((event: Record<string, unknown>) => event.type === 'agent/inbox/spliced'))
    assert.deepEqual(response.stages, ['初始化 DSH', '执行 Skill', '调用 MCP', '模型推理'])
    await checkMode('workspace-write', 'ask')
    assert.equal(response.skill, 'check-count')
    assert.equal(response.tool, 'team')
    assert.ok(prompts[0].includes('fileCount') && prompts[0].includes(nonce))
    assert.ok(!prompts[0].includes('mcp-test'))
    assert.match(prompts[0], /file-office:/)
    assert.match(prompts[0], /file-base64:/)
    assert.equal(calls.filter((name) => name === 'tools/list').length, 2)
    assert.equal(calls.filter((name) => name === 'tools/call').length, 1)
    assert.equal((await run('/plan')).finish, 'completed')
    assert.equal((await run('/plan off')).finish, 'completed')
    assert.equal((await run('follow up')).answer, 'reviewed')
    assert.ok(prompts[1].includes('summarize files'))
    assert.equal(sent[0].model, 'test-model')
    assert.equal(sent[0].reasoning_effort, 'high')
    assert.equal(sent[0].thinking?.type, 'enabled')
    for (const effort of ['max', 'off', 'low']) {
      const next = await run('follow up ' + effort, {}, effort)
      assert.equal(next.answer, 'reviewed', JSON.stringify(next))
      assert.equal(sent.at(-1)?.thinking?.type, effort === 'off' ? 'disabled' : 'enabled')
      assert.equal(sent.at(-1)?.reasoning_effort, effort === 'off' ? undefined : effort)
      assert.ok(prompts.at(-1)?.includes('summarize files'))
    }
    assert.equal(calls.filter((name) => name === 'tools/call').length, 1)
    const full = await run('automatic', { permissionMode: 'danger-full-access' })
    assert.equal(full.answer, 'reviewed', JSON.stringify(full))
    await checkMode('danger-full-access', 'never')
    assert.ok(prompts.at(-1)?.includes('summarize files'))
    await run('查看站点', {
      permissionMode: 'workspace-write', workspaceTool: 'browser', browserOrigins: ['https://site.example'],
    })
    assert.match(prompts.at(-1)!, /tianshu-browser/)
    assert.match(prompts.at(-1)!, /site\.example/)
    await run('生成压缩包', { permissionMode: 'workspace-write', workspaceTool: 'terminal' })
    assert.match(prompts.at(-1)!, /tianshu-terminal/)
    await run('自行检查并修正', {
      permissionMode: 'danger-full-access',
      workspaceTool: 'auto',
      browserOrigins: ['https://site.example'],
      terminalAvailable: true,
    })
    assert.match(prompts.at(-1)!, /服务器浏览器和隔离终端/)
    assert.match(prompts.at(-1)!, /tianshu-browser/)
    assert.match(prompts.at(-1)!, /tianshu-terminal/)
    const read = await run('back to read only', { permissionMode: 'read-only' })
    assert.equal(read.answer, 'reviewed', JSON.stringify(read))
    await checkMode('read-only', 'ask')
    assert.equal(calls.filter((name) => name === 'tools/call').length, 1)
    const expectedHarnessTools = [
      'create_goal',
      'update_goal',
      'get_goal',
      'exit_plan_mode',
      'web_fetch',
      'glob',
      'grep',
      'todo_write',
    ]
    assert.ok(expectedHarnessTools.every((tool) => tools.includes(tool)), tools.join(','))
    assert.ok(tools.every((tool) => !['read', 'write', 'edit', 'bash', 'pwsh'].includes(tool)))
    for (const prompt of prompts) assert.doesNotMatch(prompt, /Time sampled while preparing turn \d+, step \d+:/)
    assert.match((await run('/permission danger-full-access')).error, /命令/)
  } finally {
    release()
    child.stdin.end()
    const timer = setTimeout(() => child.kill(), 5000)
    if (child.exitCode === null) await once(child, 'exit')
    clearTimeout(timer)
    server.closeAllConnections()
    server.close()
    await rm(temp, { recursive: true, force: true })
  }
})
