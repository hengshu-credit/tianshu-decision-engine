import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const json = file => JSON.parse(readFileSync(path.join(root, file), 'utf8'))

test('AI 覆盖层仅替换 server，保留副本、健康检查、原命令和应用挂载', () => {
  const env = { ...process.env, SERVER_REPLICAS: '3', AI_SERVER_IMAGE: 'tianshu-ai-server:check',
    TIANSHU_AI_DEEPSEEK_KEY: 'render-only', TIANSHU_DSH_NATIVE_PORT_BASE: '19600', TIANSHU_DSH_NATIVE_PORT_COUNT: '16' }
  delete env.AI_CONFIG_FILE
  for (const file of ['docker-compose.server.yml', 'docker-compose.yml', 'docker-compose.full.yml']) {
    const render = (...files) => JSON.parse(execFileSync('docker', ['compose', '--env-file', '.env.client.example',
      '--env-file', '.env.server.example', ...[file, ...files].flatMap(name => ['-f', 'docker/' + name]),
      'config', '--format', 'json'], { cwd: root, encoding: 'utf8', env })).services
    const { server: base, ...others } = render()
    const { server, ...rest } = render('compose.ai.yml')
    assert.deepEqual(rest, others)
    assert.equal(server.image, env.AI_SERVER_IMAGE)
    assert.equal(server.pull_policy, 'never')
    assert.equal(server.entrypoint, base.entrypoint)
    assert.equal(server.scale, 3)
    for (const name of ['command', 'healthcheck', 'networks']) assert.deepEqual(server[name], base[name])
    for (const volume of base.volumes) assert.deepEqual(server.volumes.find(item => item.target === volume.target), volume)
    const config = server.volumes.find(item => item.target === server.environment.TIANSHU_AI_CONFIG)
    assert.equal(config.read_only, true)
    assert.equal(path.resolve(config.source), path.resolve(root, 'ai-config/ai.json'))
    assert.equal(config.bind?.create_host_path ?? false, false)
    assert.ok(server.volumes.some(item => item.type === 'volume' && item.source === 'ai-profiles'
      && server.environment.TIANSHU_AI_PROFILE_ROOT.startsWith(item.target + '/')))
    const { keyEnv } = json('docker/ai.config.example.json').models[0]
    assert.equal(server.environment[keyEnv], env.TIANSHU_AI_DEEPSEEK_KEY)
    assert.equal(server.environment.TIANSHU_DSH_NATIVE_PORT_BASE, '19600')
    assert.equal(server.environment.TIANSHU_DSH_NATIVE_PORT_COUNT, '16')
    assert.deepEqual(server.ports, base.ports)
    assert.doesNotMatch(JSON.stringify(rest), /render-only/)
  }
})

test('AI 不允许回落到普通 JRE，模型密钥留空仍可检查服务清单', () => {
  const args = ['compose', '--env-file', '.env.server.example', '-f', 'docker/docker-compose.server.yml',
    '-f', 'docker/compose.ai.yml', 'config', '--services']
  const env = { ...process.env, AI_SERVER_IMAGE: '', TIANSHU_AI_DEEPSEEK_KEY: '' }
  const missing = spawnSync('docker', args, { cwd: root, encoding: 'utf8', env })
  assert.notEqual(missing.status, 0)
  assert.match(missing.stderr, /AI_SERVER_IMAGE/)
  env.AI_SERVER_IMAGE = 'tianshu-ai-server:check'
  const services = execFileSync('docker', args, { cwd: root, encoding: 'utf8', env })
  assert.deepEqual(services.trim().split(/\r?\n/).sort(), ['server', 'web'])
})
