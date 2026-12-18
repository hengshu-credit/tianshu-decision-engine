import test from 'node:test'
import assert from 'node:assert/strict'
import { compare, intent, logs, rate, valid } from './policy.mjs'

test('相同样本的变更明细与通过率对账', () => {
  const s = compare(450, 500)
  assert.equal(new Set(logs.map((r) => r.id)).size, 1280)
  assert.deepEqual(s.before, [1036, 220, 24])
  assert.deepEqual(s.after, [1000, 256, 24])
  assert.equal(s.changed.length, 36)
  assert(s.changed.every((r) => r.score >= 450 && r.score < 500))
  assert.equal(rate(s.after[0]), '78.13%')
  assert.equal(compare(500, 450).delta, 36)
  assert.equal(compare(500, 500).changed.length, 0)
})

test('阈值、空值和非法输入', () => {
  assert.equal(logs.find((r) => r.score == null).outcomes[500], '人工复核')
  assert.deepEqual(
    [499, 500, 501, null].map((score) => [score, logs.find((r) => r.score === score).outcomes[500]]),
    [
      [499, '拒绝'],
      [500, '通过'],
      [501, '通过'],
      [null, '人工复核'],
    ],
  )
  for (const v of ['', null, NaN, 299, 851, 502.3]) assert.equal(valid(v), false)
  assert.throws(() => compare(450, 851), RangeError)
  assert.throws(() => compare(450, 515), RangeError)
})

test('区分导航、分析、试算、报告和无效输入', () => {
  assert.equal(intent('打开执行日志', 'Agent', 450).target, '/log')
  assert.equal(intent('查看 TS2612170001 的日志', 'Ask', 450).kind, 'log')
  assert.equal(intent('阈值从450调到515分', 'Agent', 450).threshold, 515)
  assert.equal(intent('拒绝阈值调到0', 'Agent', 450).kind, 'invalid')
  assert.equal(intent('边界测试', 'Ask', 450).kind, 'test')
  assert.equal(intent('生成评审报告', 'Ask', 450).kind, 'report')
  assert.equal(intent('无法识别的消息', 'Agent', 450).kind, 'help')
})

test('原生设计器定位使用修订和稳定连线 ID，位置移动后仍选中原连线', async () => {
  const { locationFor, sample } = await import('./engine/context.mjs')
  const snapshot = {
    definitionId: sample.definitionId,
    id: sample.revisionId,
    lockVersion: 0,
    modelJson: JSON.stringify({ edges: [{ id: 'other' }, { id: sample.edgeId }] }),
  }
  const target = locationFor('condition', sample, snapshot)
  assert.equal(target.name, 'DecisionFlow')
  assert.equal(target.params.id, sample.definitionId)
  assert.equal(target.query.sourceId, sample.revisionId)
  assert.equal(target.query.validationLockVersion, '0')
  assert.equal(target.query.validationPath, '$.edges[1]')
  assert.equal(locationFor('model', sample).params.id, sample.modelId)
  assert.equal(locationFor('log', sample).query.traceId, sample.traceId)
  assert.throws(() => locationFor('condition', sample, { ...snapshot, lockVersion: 1 }), /修订已变化/)
  assert.throws(() => locationFor('condition', sample, { ...snapshot, id: 'other' }), /修订已变化/)
  assert.throws(() => locationFor('condition', sample, { ...snapshot, modelJson: '{}' }), /连线已变化/)
  assert.throws(
    () =>
      locationFor('condition', sample, {
        ...snapshot,
        modelJson: JSON.stringify({ edges: [{ id: sample.edgeId }, { id: sample.edgeId }] }),
      }),
    /连线已变化/,
  )
})
