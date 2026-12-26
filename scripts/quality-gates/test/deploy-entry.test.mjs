import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

test('自动部署入口：双 Compose、制品校验、原配置和副本保留、迁移与失败恢复', () => {
  const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
    ['-B', fileURLToPath(new URL('./deploy_entry_test.py', import.meta.url))], { encoding: 'utf8' })
  assert.ifError(result.error)
  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('部署报告区分成功、降级、失败，按副本展示并保护现场配置', () => {
  const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
    ['-B', '-X', 'utf8', fileURLToPath(new URL('./deployment_report_test.py', import.meta.url))], { encoding: 'utf8' })
  assert.ifError(result.error)
  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('ES 自动授权范围、外部凭据复核和暂不可用状态', () => {
  const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
    ['-B', fileURLToPath(new URL('./es_authorization_test.py', import.meta.url))], { encoding: 'utf8' })
  assert.ifError(result.error)
  assert.equal(result.status, 0, result.stdout + result.stderr)
})
