import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

test('多主机清单、网关、摘流及私有配置隔离', () => {
  const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
    ['-B', '-X', 'utf8', fileURLToPath(new URL('./cluster_test.py', import.meta.url))], { encoding: 'utf8' })
  assert.ifError(result.error)
  assert.equal(result.status, 0, result.stdout + result.stderr)
})
