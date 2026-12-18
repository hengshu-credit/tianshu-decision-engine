import test from 'node:test'
import assert from 'node:assert/strict'
import {
  availableModels,
  initialProviders,
  modelsURL,
  validateConnection,
  endpoint,
  modelId,
} from './connections.mjs'

test('按协议生成模型列表 URL 并保留原始路径', () => {
  assert.equal(modelsURL({ url: 'https://example.org/vendor/v1/' }), 'https://example.org/vendor/v1/models')
  assert.equal(modelsURL({ url: 'http://localhost:11434/api', type: 'ollama' }), 'http://localhost:11434/api/tags')
  assert.equal(modelsURL({ url: 'http://127.0.0.1:11434', type: 'ollama' }), 'http://127.0.0.1:11434/api/tags')
  assert.throws(() => modelsURL({ url: 'https://example.org/v1/chat/completions' }), /基础地址/)
  for (const value of [
    'file:///test',
    'https://a:b@example.org',
    'https://example.org/?key=bad',
    'http://remote.example/mcp',
    'bad',
    'https://example.org/#key',
  ])
    assert.throws(() => endpoint(value))
})

test('相同模型名称通过连接身份区分，禁用不会混用', () => {
  const rows = initialProviders().slice(0, 2)
  for (const row of rows) row.selected = ['team/Same-Model:v1']
  const [first, second] = availableModels(rows)
  assert.notEqual(first.key, second.key)
  assert.equal(first.name, 'team/Same-Model:v1')
  rows[0].enabled = false
  assert.deepEqual(availableModels(rows), [second])
  assert.throws(() => modelId('  '))
  assert.throws(() => validateConnection({ ...rows[0], selected: [] }, rows, false), /至少选择/)
})

test('连接名称与地址防重，设置不序列化密钥', () => {
  const form = {
    id: 'one',
    name: 'A',
    type: 'http',
    enabled: true,
    url: 'http://localhost:9100/mcp',
    timeout: 10,
    auth: 'bearer',
    tools: [],
    secret: 'test-only',
  }
  const clean = validateConnection(form, [], true)
  assert.ok(!('secret' in clean))
  assert.throws(() => validateConnection({ ...form, name: 'B', id: 'two' }, [clean], true), /已经添加/)
  assert.throws(
    () => validateConnection({ ...form, url: 'https://example.org/mcp', id: 'two' }, [clean], true),
    /同名/,
  )
  assert.throws(() => validateConnection({ ...form, timeout: 0 }, [], true), /超时/)
  const local = validateConnection(
    { ...form, type: 'stdio', command: 'node', args: 'D:/example path/run.mjs\n--mode=test' },
    [],
    true,
  )
  assert.deepEqual(local.args, ['D:/example path/run.mjs', '--mode=test'])
  assert.equal(local.enabled, false)
  assert.ok(!('url' in local))
})
