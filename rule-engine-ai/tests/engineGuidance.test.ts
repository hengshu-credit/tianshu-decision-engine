import test from 'node:test'
import assert from 'node:assert/strict'
import { Context } from '@deepseek-ai/cordis'
import { SessionId } from '@deepseek-ai/dsh-session'
import SessionData from '@deepseek-ai/dsh-session-data-persisted'
import SessionStore from '@deepseek-ai/dsh-session-store'
import SessionProjections from '@deepseek-ai/dsh-session-projection'
import SystemPrompt from '@deepseek-ai/dsh-system-prompt'
import Tools from '@deepseek-ai/dsh-tools'
import * as NativeTools from '@deepseek-ai/dsh-tool-registry-native'
import SandboxPolicy from '@deepseek-ai/dsh-sandbox-policy'
import McpManager from '@deepseek-ai/dsh-mcp-manager'

test('Harness 组装天枢引导与真实 MCP 声明，同一会话仅写入一次引导', async (t) => {
  // 只替代业务目录。官方管理器经回环连接真实插件，不加载账户配置、持久化服务或模型。
  const fixture = {
    TIANSHU_AI_NATIVE_SFTP_TOKEN: 'guidance-test',
    TIANSHU_AI_NATIVE_SFTP_URL: 'http://fixture.invalid/native-sftp',
    TIANSHU_AI_NATIVE_ENGINE_URL: 'http://fixture.invalid/native-engine',
  }
  for (const [key, value] of Object.entries(fixture)) {
    const previous = process.env[key]
    process.env[key] = value
    t.after(() => {
      if (previous === undefined) delete process.env[key]
      else process.env[key] = previous
    })
  }
  const wire = globalThis.fetch
  t.mock.method(globalThis, 'fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(input instanceof Request ? input.url : input)
    if (url.href === fixture.TIANSHU_AI_NATIVE_ENGINE_URL + '/catalog') {
      assert.equal(new Headers(init?.headers).get('x-tianshu-ai-bridge-token'), fixture.TIANSHU_AI_NATIVE_SFTP_TOKEN)
      return Response.json({ success: true, data: [] })
    }
    assert.match(url.href, /^http:\/\/127\.0\.0\.1:\d+\/mcp$/)
    return wire(input, init)
  })

  const ctx = new Context()
  try {
    for (const service of [SessionData, SessionStore, SessionProjections, SystemPrompt, Tools, NativeTools, SandboxPolicy, McpManager]) {
      await ctx.plugin(service).await()
    }
    const entry = new URL('../plugins/dsh-tianshu-context/index.js?fixture=guidance', import.meta.url)
    const plugin = ctx.plugin(await import(entry.href))
    await plugin.await()
    await t.waitFor(() => assert.ok(ctx.get('tools')?.get('mcp__tianshu__engine')), { timeout: 5000 })
    const prompt = ctx.get('systemPrompt')!
    const sessions = ctx.get('sessions')!
    const data = await ctx.get('sessionData')!.create(SessionId('guidance'))
    const session = sessions.prepare(data, { mode: 'create' })
    const detach = sessions.enter(session)
    try {
      sessions.announce(session)
      const first = await prompt.assemble({ session })
      const engine = first.tools.find(tool => tool.name === 'mcp__tianshu__engine')
      assert.ok(engine && first.tools.some(tool => tool.name === 'mcp__tianshu__engine_catalog'))
      assert.match(engine.description, /inspect_navigation.*skill_guide/)
      assert.match(engine.description, /execution_find.*execution_trace/)
      const fields = engine.parameters.properties as Record<string, { description: string }>
      assert.match(fields.arguments.description, /offlineRunId.*UUID/)
      const guidance = first.sections.filter(section => section.name === 'tianshu:engine')
      assert.equal(guidance.length, 1)
      assert.match(guidance[0].text, /演示只读.*demoUrl/)
      const updates = first.systemUpdates(false)
      const written = updates.flatMap(({ message }) => message.source.sections)
      assert.equal(written.filter(section => section?.name === 'tianshu:engine').length, 1)
      for (const { message, intent } of updates) {
        session.append('system/message', { turn: 1, step: 1, message }, intent)
      }
      assert.deepEqual((await prompt.assemble({ session })).systemUpdates(false), [])
    } finally {
      detach()
    }
    await plugin.dispose()
    assert.ok(!(await prompt.assemble()).sections.some(section => section.name === 'tianshu:engine'))
    assert.deepEqual(ctx.get('mcpManager')!.list(), [])
  } finally {
    await ctx.fiber.dispose()
  }
})
