import { completedBatch, prepareTest, testEvidence } from '@/assistant/engineTestRuns'
import { getTestRun, submitAssistantTest } from '@/api/testRuns'
import { parseExactJson } from '@/utils/exactJson'

vi.mock('@/api/testRuns', () => ({ getTestRun: vi.fn(), submitAssistantTest: vi.fn() }))

const running = { id: '1144905e-aab1-437b-99f3-0f1d7ea557d3', status: 'RUNNING', mode: 'OFFLINE', batch: true }
const done = { ...running, status: 'COMPLETED', rowCount: 1, summary: { success: 1 },
  request: { rows: [parseExactJson('{"amount":20000.00,"result":"0","trace_id":"local"}')] },
  results: [{ success: true, result: parseExactJson('{"limit":20000.00,"code":"0","price":1.20,"scale":2e3,"precise":0.123456789012345678}') }] }

beforeEach(() => {
  getTestRun.mockReset()
  submitAssistantTest.mockReset()
})

test('短批次按原 UUID 带回逐笔结果。等值小数和指数保持数值，编码与高精度值不丢失', async () => {
  getTestRun.mockResolvedValueOnce({ data: done })
  const result = await completedBatch(running, new AbortController().signal, () => {})
  expect(getTestRun).toHaveBeenCalledOnce()
  expect(getTestRun.mock.calls[0][0]).toBe(running.id)
  expect(testEvidence(result).orders[0]).toMatchObject({ rowNo: 1, success: true,
    result: { limit: 20000, code: '0', price: 1.2, scale: 2000, precise: '0.123456789012345678' } })
})

test('批次查询超时、身份不符或结果属于其他模式时保留原始运行回执', async () => {
  getTestRun.mockRejectedValueOnce(Error('timeout'))
    .mockResolvedValueOnce({ data: { ...done, id: 'other' } })
    .mockResolvedValueOnce({ data: { ...done, mode: 'PRODUCTION' } })
  for (let i = 0; i < 3; i++) {
    expect(await completedBatch(running, new AbortController().signal, () => {})).toBe(running)
  }
  expect(getTestRun).toHaveBeenCalledTimes(3)
  expect(submitAssistantTest).not.toHaveBeenCalled()
})

test('申请生产测试时只选择离线原行，不发送原始值的显示副本', async () => {
  getTestRun.mockResolvedValueOnce({ data: done })
  const plan = await prepareTest('production', { offlineRunId: running.id, rowNo: 1 })
  const guard = vi.fn()
  await plan.commit(guard)
  expect(guard).toHaveBeenCalledOnce()
  expect(submitAssistantTest).toHaveBeenCalledOnce()
  const command = JSON.parse(JSON.stringify(submitAssistantTest.mock.calls[0][0]))
  expect(command).toEqual({ offlineRunId: running.id, rowNo: 1, approvalId: null, confirmed: true })
})
