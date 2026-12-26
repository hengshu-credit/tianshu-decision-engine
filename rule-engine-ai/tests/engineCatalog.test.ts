import test from 'node:test'
import assert from 'node:assert/strict'

test('天枢目录按会话合并并发查询，精确查询保留完整参数，业务调用每次重新校验', async (t) => {
  const original = { fetch: globalThis.fetch, ...process.env }
  const registered = new Map()
  const calls: string[] = []
  const requests: object[] = []
  const rows = ['prepare_import', 'transfer_plan', 'prepare_resume_import', ...Array.from({ length: 14 }, (_, i) => 'extra_' + i)]
    .map(name => ({ name, description: '迁移操作', _meta: { 'tianshu/mode': name === 'prepare_import' ? 'import' : 'read' },
      inputSchema: { required: ['id'], examples: [{ id: 'fixture' }], properties: {
        id: { type: 'string', description: 'id' },
        delivery: { type: 'string', description: 'delivery', enum: ['DRAFT', 'SUBMIT', 'PUBLISH'] },
      } } }))
  try {
    process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN = 'fixture'
    process.env.TIANSHU_AI_NATIVE_ENGINE_URL = 'http://localhost/native-engine'
    globalThis.fetch = async (url, init) => {
      const action = String(url).split('/').at(-1)!
      calls.push(action)
      const input = JSON.parse(String(init?.body))
      if (action === 'catalog') return Response.json({ success: true, data: rows })
      requests.push(input.arguments)
      return Response.json({ success: true, data: { operation: input.tool, executed: action === 'execute',
        mode: 'inspect', arguments: { resourceType: 'RULE' } } })
    }
    const { apply } = await import('../plugins/dsh-tianshu-context/index.js?fixture=catalog')
    apply({ on() {}, tools: { register: (tool: { name: string }) => registered.set(tool.name, tool) } })
    const catalog = registered.get('tianshu_engine_catalog')
    const engine = registered.get('tianshu_engine')
    const exec = { agent: { session: {} }, signal: new AbortController().signal }
    let now = Date.now()
    t.mock.method(Date, 'now', () => now)
    const [all, exact, broad] = await Promise.all([
      catalog.execute({}, exec),
      catalog.execute({ keyword: 'prepare_import，transfer_plan' }, exec),
      catalog.execute({ keyword: '迁移' }, exec),
    ])
    assert.deepEqual(calls, ['catalog'])
    assert.equal(all.length, 2)
    assert.ok(JSON.stringify(all).length < JSON.stringify(rows).length / 3)
    assert.deepEqual(exact.map((r: { tool: string }) => r.tool), ['prepare_import','transfer_plan'])
    assert.deepEqual(exact[0].example, { id: 'fixture' })
    assert.deepEqual(exact[0].properties, {
      id: { type: 'string' },
      delivery: { type: 'string', enum: ['DRAFT', 'SUBMIT', 'PUBLISH'] },
    })
    assert.equal(broad.length, rows.length)
    assert.ok(!('example' in broad[0]))
    assert.ok(!('properties' in broad[0]))
    const mixed = await catalog.execute({ keyword: '迁移、prepare_import' }, exec)
    assert.deepEqual(mixed.filter((row: { properties?: object }) => row.properties), [exact[0]])
    await catalog.execute({ refresh: true }, exec)
    await catalog.execute({}, { ...exec, agent: { session: {} } })
    assert.deepEqual(calls, ['catalog','catalog','catalog'])
    const lookup = { tool: 'inspect_resources', arguments: { resourceType: 'rule' } }
    await engine.execute(lookup, exec)
    await engine.execute(lookup, exec)
    assert.deepEqual(calls.slice(3), ['query','execute','query','execute'])
    assert.deepEqual(requests, [lookup.arguments, { resourceType: 'RULE' }, lookup.arguments, { resourceType: 'RULE' }])
    now += 44_999
    await catalog.execute({}, exec)
    assert.equal(calls.length, 7)
    now += 1
    await catalog.execute({}, exec)
    assert.deepEqual(calls.slice(7), ['catalog'], '目录声明 45 秒后失效')
  } finally {
    globalThis.fetch = original.fetch
    for (const key of ['TIANSHU_AI_NATIVE_SFTP_TOKEN', 'TIANSHU_AI_NATIVE_ENGINE_URL']) {
      if (original[key] === undefined) delete process.env[key]
      else process.env[key] = original[key]
    }
  }
})
