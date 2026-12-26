import test from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { fullOfflinePlan } from '../../package-deployment.mjs'
import { readFileSync } from 'node:fs'

const read = file => readFileSync(new URL(file, import.meta.url), 'utf8')

test('全量镜像计划覆盖断网部署和一次性任务，使用发布版本标签', () => {
  const plan = fullOfflinePlan(read('../../../docs/deployment-selector.html'), 'tianshu-deployment-demo.zip', 'linux/amd64')
  assert.equal(plan.images.length, 12)
  for (const tag of ['tianshu-python-runtime:demo', 'tianshu-credit-example:demo', 'tianshu-ai-server:demo',
    'python:3.12-alpine', 'tianshu-clamav:demo']) assert.ok(plan.images.includes(tag), tag)
  assert.deepEqual(Object.keys(plan).sort(), ['archive', 'images', 'platform', 'ports'])
})

test('运输包只带同版发布件与镜像，逐项验证 SHA256，拒绝混版和损坏输入', () => {
  const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
    ['-B', '-X', 'utf8', fileURLToPath(new URL('./offline_delivery_test.py', import.meta.url))], { encoding: 'utf8' })
  assert.ifError(result.error)
  assert.equal(result.status, 0, result.stdout + result.stderr)
})
