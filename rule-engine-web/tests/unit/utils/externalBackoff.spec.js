import { backoffPlan } from '@/utils/externalBackoff'
import { buildExternalPreview } from '@/utils/externalPreview'

const root = { requestMethod: 'GET', retryCount: 4, retryIntervalMs: 300, retryBackoffMultiplier: 2, retryMaxIntervalMs: 1000 }

test('重试逐次四舍五入，随机延迟不超过间隔的五分之一或 100 ms，最终受上限约束', () => {
  expect(backoffPlan(root).waits).toEqual([
    { min: 300, max: 360 }, { min: 600, max: 700 }, { min: 1000, max: 1000 }, { min: 1000, max: 1000 },
  ])
  const fractional = backoffPlan({ ...root, retryIntervalMs: 5, retryBackoffMultiplier: 1.5 })
  expect(fractional.waits[1]).toEqual({ min: 8, max: 9 })
  expect(backoffPlan({ ...root, retryMaxIntervalMs: 0 }).waits[0]).toEqual({ min: 0, max: 0 })
  expect(backoffPlan({ ...root, retryMaxIntervalMs: 320 }).waits[0]).toEqual({ min: 300, max: 320 })
})

test('轮询只在两次查询之间等待，截断小数，无随机增量，持续等待仅预览前六段', () => {
  const config = { maxAttempts: 4, intervalMs: 5, backoffMultiplier: 1.5, maxIntervalMs: 10 }
  expect(backoffPlan(config, 'poll').waits).toEqual([{ min: 5, max: 5 }, { min: 7, max: 7 }, { min: 10, max: 10 }])
  expect(backoffPlan({ maxAttempts: 1 }, 'poll').waits).toEqual([])
  const repeat = backoffPlan({ maxAttempts: 0 }, 'poll')
  expect(repeat.waits).toHaveLength(6)
  expect(repeat.more).toBe(true)
  expect(repeat.waits[5]).toEqual({ min: 1000, max: 1000 })
  const preview = buildExternalPreview({ executionConfig: { version: 2, steps: [
    { id: 'poll', type: 'HTTP', poll: { until: { path: 'body.ready', value: true } } },
  ] } }, 'EXTERNAL_API')
  const item = preview.sections.find(s => s.key === 'steps').externalRows.find(r => r.field === 'until')
  expect(item.defaultPoll).toMatchObject({ count: 20, multiplier: 1, interval: 1000, limit: 60000 })
})

test('分支和独立步骤沿用接口兜底，关联 API 参数未知时不借用父接口', () => {
  const branch = backoffPlan({ retryCount: 2, retryIntervalMs: 500 }, 'branch', root)
  expect(branch.waits).toEqual([{ min: 500, max: 600 }, { min: 1000, max: 1000 }])
  expect(branch.origin.inherited).toEqual(['倍数','上限'])
  const linked = backoffPlan({ apiConfigId: '9', retryCount: 2 }, 'step', root)
  expect(linked.reason).toContain('关联 API')
  expect(linked.waits).toEqual([])
  const async = { ...root, requestMode: 'ASYNC' }
  expect(backoffPlan(async).waits).toEqual([])
  expect(backoffPlan({}, 'step', async).waits).toEqual(backoffPlan(root).waits)
})

test('未启用重试、方法不允许重试时没有虚构的等待时间', () => {
  expect(backoffPlan({ ...root, retryCount: 0 }).waits).toEqual([])
  const post = { ...root, requestMethod: 'POST' }
  expect(backoffPlan(post).reason).toContain('非幂等')
  expect(backoffPlan({ ...post, retryNonIdempotent: 1 }).waits).toHaveLength(4)
})
