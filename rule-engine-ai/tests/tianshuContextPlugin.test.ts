import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const root = join(dirname(fileURLToPath(import.meta.url)), '..', 'plugins', 'dsh-tianshu-context')

test('天枢上下文插件是可默认启用的 DSH Web bundle', async () => {
  const manifest = JSON.parse(await readFile(join(root, 'package.json'), 'utf8')) as {
    name: string
    dsh?: { bundle?: { patch?: string }, client?: { platform?: string, immediately?: boolean } }
  }
  const patch = await readFile(join(root, 'cordis.patch.yml'), 'utf8')
  const client = await readFile(join(root, 'client.js'), 'utf8')
  const host = await readFile(join(root, 'index.js'), 'utf8')

  assert.equal(manifest.name, 'dsh-tianshu-context')
  assert.equal(manifest.dsh?.bundle?.patch, './cordis.patch.yml')
  assert.equal(manifest.dsh?.client?.platform, 'web')
  assert.equal(manifest.dsh?.client?.immediately, true)
  assert.match(patch, /id: dsh-tianshu-context/)
  assert.match(patch, /name: dsh-tianshu-context/)
  assert.match(client, /conversation\.input\.left/)
  assert.match(client, /tianshu-dsh-context/)
  assert.match(client, /insertQuote/)
  assert.match(client, /theme-sync/)
  assert.match(client, /aria-selected='true'/)
  assert.match(client, /选择天枢页面/)
  assert.match(client, /已打开的页签/)
  assert.match(client, /常用页面/)
  assert.match(client, /aria-haspopup.*dialog/)
  assert.match(client, /createPortal\(dialog, document\.body/)
  assert.match(client, /height: '100dvh'/)
  assert.match(client, /begin-pick', sessionId, page\?\.fullPath/)
  assert.match(client, /tianshu-pick/)
  assert.match(client, /tianshu-page/)
  assert.match(client, /tianshu-dsh-send/)
  assert.match(client, /编辑并重发/)
  // 历史问题要在原位置按事件分支，不能改写或提交底部草稿。
  assert.match(client, /workspace\.forkSession\(binding\.sessionId, undefined, \{ atSeq \}\)/)
  assert.match(client, /conversation\.sendSession\(child\.session, edit\.content, ids/)
  assert.match(client, /createPortal\(h\(InlineEditor/)
  assert.doesNotMatch(client.slice(client.indexOf('function historyQuestion'), client.indexOf('function Icon')), /inputActions.*(?:setDraft|submit)/)
  assert.match(client, /conversation\.input\.left/)
  assert.match(client, /conversation\.chat\.user-actions/)
  assert.match(client, /draftStoragePrefix/)
  assert.match(client, /saveComposerDraft\(sessionId\)/)
  assert.match(client, /restoreComposerDraft\(inputActions, sessionId\)/)
  assert.match(client, /recoverSavedResponses\(inputActions, sessionId\)/)
  assert.match(client, /font-variation-settings/)
  assert.match(client, /html\.tianshu-dsh-context body \*/)
  assert.match(client, /dsw-alias-brand-primary/)
  assert.match(client, /postMessage\(\{ channel, type, requestId, sessionId, \.\.\.payload \}, '\*'\)/)
  assert.doesNotMatch(client, /天枢主题|ThemeDialog|themeStorageKey|styleStorageKey/)
  assert.doesNotMatch(host, /connection\.fetch\.register|\/api\/tianshu-sftp/)
  assert.doesNotMatch(client, /SFTP_FILES_ID|SftpFilesBody/)
  assert.match(host, /tianshu_engine_catalog/)
  assert.match(host, /tianshu_engine/)
  assert.match(host, /bridge\('query'/)
})

test('官方预设保留各自的原生工作流，文件和命令走工作区服务', async () => {
  const { adaptPreset, officialPreset } = await import('../packages/tianshu-sftp-filesystem/preset.mjs')
  for (const name of ['standard', 'chat', 'ptc', 'minimal', 'cordis']) {
    const rows = adaptPreset(officialPreset(name).plugins)
    const ids = rows.map((row: {id: string}) => row.id)
    assert.ok(!ids.includes('time-context'), name)
    assert.ok(!rows.some((row: {name: string}) => row.name === '@deepseek-ai/dsh-time-context'), name)
    for (const id of ['tool-bash', 'tool-fs', 'tool-fs-search', 'tool-plugin-manager', 'present']) {
      assert.equal(ids.filter((value: string) => value === id).length, 1)
    }
    assert.equal(rows.find((row: {id: string}) => row.id === 'present').name, '@deepseek-ai/dsh-tool-present')
    assert.ok(!ids.some((value: string) => ['agent-instructions', 'skill-filesystem', 'tool-cordis'].includes(value)))
    if (name === 'standard') assert.ok(ids.includes('planning') && ids.includes('delegation') && ids.includes('tool-schedule'))
    if (name === 'ptc') assert.ok(ids.includes('tool-registry-ptc'))
    if (name === 'chat') assert.equal(rows.find((row: {id: string}) => row.id === 'tool-registry-native').config.allow, undefined)
  }
})

test('时间插件改用别名后仍不注入，其他上下文和用户配置保持不变', async () => {
  const { adaptPreset } = await import('../packages/tianshu-sftp-filesystem/preset.mjs')
  const clock = { id: 'clock', name: '@deepseek-ai/dsh-time-context' }
  const context = { id: 'working-directory-context', name: '@deepseek-ai/dsh-working-directory-context', config: { required: false } }
  const input = structuredClone([clock, context])
  const rows = adaptPreset(input)
  assert.equal(rows.some((row: {id: string}) => row.id === clock.id), false)
  assert.deepEqual(rows.find((row: {id: string}) => row.id === context.id), context)
  assert.deepEqual(input, [clock, context])
})

test('原生工具按会话模式区分只读、预检、单次批准与完全访问', async () => {
  const original = { fetch: globalThis.fetch, ...process.env }
  const calls: string[] = []
  let mode = 'read-only'
  let decision = 'rejected'
  let approvals = 0
  const registered = new Map()
  try {
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'fixture'
    process.env.TIANSHU_AI_NATIVE_ENGINE_URL = 'http://localhost/native-engine'
    globalThis.fetch = async (url, init) => {
      const { tool } = JSON.parse(String(init?.body))
      const action = String(url).split('/').at(-1)!
      calls.push(action)
      assert.equal(new Headers(init?.headers).get('x-tianshu-ai-bridge-token'), 'fixture')
      return Response.json({ success: true, data: { operation: tool, mode: tool === 'inspect_resources' ? 'inspect' : 'draft', executed: action === 'execute' } })
    }
    const { apply } = await import('../plugins/dsh-tianshu-context/index.js?fixture=actions')
    apply({
      on() {},
      tools: { register: (tool: { name: string }) => registered.set(tool.name, tool) },
      sandboxPolicy: { resolve: () => ({ mode }) },
      get: (id: string) => id === 'approval' ? { request: async () => { approvals++; return decision } } : undefined,
    })
    const engine = registered.get('tianshu_engine')
    const run = (execute: boolean, tool = 'prepare_delete') => engine.execute({ tool, arguments: { id: '5' }, execute },
      { agent: { session: {} }, signal: new AbortController().signal, callId: 'call' })
    assert.equal((await run(false)).executed, false)
    await assert.rejects(run(true), /只读/)
    assert.deepEqual(calls, ['query', 'query'])
    assert.equal((await run(false, 'inspect_resources')).executed, true)
    mode = 'workspace-write'
    await assert.rejects(run(true))
    assert.equal(calls.at(-1), 'query')
    decision = 'allowed-once'
    assert.equal((await run(true)).executed, true)
    mode = 'danger-full-access'
    assert.equal((await run(true)).executed, true)
    assert.equal(approvals, 2)
    assert.equal(calls.filter(step => step === 'execute').length, 3)
  } finally {
    globalThis.fetch = original.fetch
    for (const key of ['TIANSHU_AI_NATIVE_SFTP_TOKEN', 'TIANSHU_AI_NATIVE_ENGINE_URL']) {
      if (original[key] === undefined) delete process.env[key]
      else process.env[key] = original[key]
    }
  }
})

test('自动审核仅对不接受采样参数的推理模型移除 temperature，审核拒绝与取消信号原样传递', async () => {
  const { Context } = await import('@deepseek-ai/cordis')
  const { apply } = await import('../plugins/dsh-tianshu-context/index.js')
  const ctx = new Context()
  apply({ on: ctx.on.bind(ctx), tools: { register() {} } })
  const requests: object[] = []
  const denied = { decision: 'deny', reason: 'keep review' }
  const runtime = {
    stream(options: object): unknown {
      return ctx.waterfall(this, 'llm/stream', options, () => {
        requests.push(options)
        return denied
      })
    },
  }
  const review = Object.freeze({ provider: 'openai', model: 'gpt-6.3-astra', purpose: 'auto-review',
    sessionId: 'review', messages: [{ role: 'user', content: '检查操作' }], signal: new AbortController().signal, temperature: 0 })
  assert.equal(runtime.stream(review), denied)
  assert.equal(requests.length, 1)
  assert.equal(Object.hasOwn(requests[0], 'temperature'), false)
  assert.deepEqual({ ...requests[0], temperature: 0 }, review)
  for (const request of [{ ...review, purpose: undefined }, { ...review, model: 'deepseek-flash' }]) {
    assert.equal(runtime.stream(request), denied)
    assert.equal(requests.at(-1), request)
  }
})

test('审核每次只补充当前账户的只读规则事实，保留最后的原始调用，不能用旧查重结果放行', async () => {
  const { Context } = await import('@deepseek-ai/cordis')
  const original = globalThis.fetch
  const keys = ['TIANSHU_AI_NATIVE_SFTP_TOKEN', 'TIANSHU_AI_NATIVE_ENGINE_URL']
  const env = { ...process.env }
  try {
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'review-test'
    process.env.TIANSHU_AI_NATIVE_ENGINE_URL = 'http://localhost/native-engine'
    const ctx = new Context()
    const { apply } = await import('../plugins/dsh-tianshu-context/index.js?fixture=review')
    apply({ on: ctx.on.bind(ctx), tools: { register() {} } })
    let calls = 0
    const target = { projectId: '8', ruleCode: 'TestA', modelType: 'SCORE_ADV', ruleName: '验收' }
    globalThis.fetch = async (url, init) => {
      assert.equal(String(url), 'http://localhost/native-engine/query')
      assert.equal(new Headers(init?.headers).get('x-tianshu-ai-bridge-token'), 'review-test')
      assert.deepEqual(JSON.parse(String(init?.body)), { tool: 'prepare_rule', arguments: target })
      const ruleFacts = { projectId: calls === 2 ? '9' : '8', ruleCode: 'TestA', projectRuleCodeMatches: calls++ }
      return Response.json({ success: true, data: { executed: false, operation: 'prepare_rule', ruleFacts, arguments: { private: 'omitted' } } })
    }
    const runtime = {
      stream(options: object): AsyncIterable<any> {
        return ctx.waterfall(this, 'llm/stream', options, async function* () { yield options })
      },
    }
    const call = { tool: 'prepare_rule', arguments: target, execute: true }
    const text = JSON.stringify({ kind: 'tool-call', role: 'fact', name: 'tianshu_engine', arguments: JSON.stringify(call) })
    const pending = { role: 'user', content: [{ type: 'text', text }] }
    const history = Object.freeze([{ role: 'user', content: [] }, pending])
    const request = Object.freeze({ model: 'gpt-6.3-astra', purpose: 'auto-review', temperature: 0, messages: history })
    for (const count of [0,1]) {
      const [review] = await Array.fromAsync(runtime.stream(request))
      assert.equal(review.messages.length, 3)
      assert.equal(review.messages[0], history[0])
      assert.equal(review.messages.at(-1), pending)
      assert.equal(Object.hasOwn(review, 'temperature'), false)
      assert.deepEqual(JSON.parse(review.messages[1].content[0].text), {
        kind: 'preflight', role: 'fact', source: 'tianshu_engine', operation: 'prepare_rule',
        facts: { projectId: '8', ruleCode: 'TestA', projectRuleCodeMatches: count },
      })
    }
    await assert.rejects(Array.fromAsync(runtime.stream(request)), /证据/)
    await Array.fromAsync(runtime.stream({ ...request, purpose: undefined }))
    assert.equal(calls, 3)
    assert.equal(history.length, 2)
  } finally {
    globalThis.fetch = original
    for (const key of keys) {
      if (env[key] === undefined) delete process.env[key]
      else process.env[key] = env[key]
    }
  }
})

test('浏览器工作区不得改控制台账户、角色或替代联调审批，仍允许正常登录与读取', async () => {
  const { restrictedConsoleWrite } = await import('../src/browser.mjs')
  const root = 'http://localhost:9090'
  for (const route of [
    '/api/rule/console/accounts', '/api/rule/console/accounts/7/permissions', '/api/rule/console/roles/2/status',
    '/api/rule/console/%61ccounts/2/password', '/api/auth/console/profile', '/api/auth/console/password/change',
    '/api/rule/test-runs/submit', '/api/rule/test-runs/execute', '/api/rule/ai/tests/execute',
  ]) {
    assert.equal(restrictedConsoleWrite(root + route, 'PUT'), true, route)
    assert.equal(restrictedConsoleWrite(root + route, 'GET'), false, route)
  }
  assert.equal(restrictedConsoleWrite(root + '/api/auth/console/login', 'POST'), false)
  assert.equal(restrictedConsoleWrite(root + '/api/rule/ai/mcp', 'POST'), false)
})
