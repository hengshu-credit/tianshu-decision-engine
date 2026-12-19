import test from 'node:test'
import assert from 'node:assert/strict'
import { summarizeHarnessEvent, summarizeHarnessTrace } from '../src/trace.ts'

test('单个 Harness 事件可生成实时安全摘要并保留相对时间', () => {
  const entry = summarizeHarnessEvent({
    type: 'tool/call', seq: 8, time: 2020, data: {
      name: 'browser', arguments: '{"url":"https://example.org","token":"private"}',
    },
  }, 0, 2000)
  assert.equal(entry?.label, '调用工具 · browser')
  assert.equal(entry?.offsetMs, 20)
  assert.equal(entry?.detail, '参数字段 · url、token')
  assert.equal(entry?.status, 'running')
})

test('Harness 轨迹保留生命周期与工具元数据并隐藏敏感值', () => {
  const trace = summarizeHarnessTrace([
    { type: 'turn/start', seq: 1, time: 1000, data: { turn: 1 } },
    { type: 'step/start', seq: 2, time: 1010, data: { turn: 1, step: 1 } },
    {
      type: 'tool/call', seq: 3, time: 1020, data: {
        turn: 1, step: 1, name: 'browser', arguments: '{"url":"https://example.org","token":"secret-value"}',
      },
    },
    { type: 'tool/result', seq: 4, time: 1030, data: { turn: 1, step: 1, isError: true, error: { code: 'TIMEOUT', reason: 'bearer private-token' } } },
    { type: 'turn/end', seq: 5, time: 1040, data: { turn: 1, reason: { kind: 'completed' } } },
  ])
  assert.deepEqual(trace.map((item) => item.type), ['turn/start', 'step/start', 'tool/call', 'tool/result', 'turn/end'])
  assert.equal(trace[2].detail, '参数字段 · url、token')
  assert.equal(trace[3].detail, 'bearer [敏感内容已隐藏]')
  assert.equal(trace[4].status, 'success')
  assert.equal(trace[1].offsetMs, 10)
})

test('Harness 轨迹包含通知中的子任务事件但不重复根会话', () => {
  const trace = summarizeHarnessTrace(
    [{ type: 'turn/start', seq: 1, time: 1000, data: { turn: 1 } }],
    [
      { method: 'session.event', params: { sessionId: 'root', event: { type: 'turn/start', seq: 1, time: 1000, data: { turn: 1 } } } },
      { method: 'session.event', params: { sessionId: 'child', event: { type: 'tool/call', seq: 2, time: 1020, data: { name: 'lookup', arguments: '{}' } } } },
    ],
    'root',
  )
  assert.equal(trace.length, 2)
  assert.equal(trace[1].scope, 'subagent')
  assert.match(trace[1].label, /^子任务 · /)
})
