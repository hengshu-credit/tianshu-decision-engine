import request from '@/api/request'
import {
  getTestRunSchema, submitTestRun, executeTestRun, listTestRuns, getTestRun,
  reviewTestRun, cancelTestRun, testRunTemplate, parseTestRunFile, testRunHistory, downloadTestRun,
} from '@/api/testRuns'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'

vi.mock('@/api/request', () => ({ default: vi.fn() }))

const order = '{"accountId":9007199254740993,"amount":1.23000000000001,"paid":false,"missing":null}'
const job = { targetType: 'RULE', targetId: '9007199254740999', projectId: 8, mode: 'PRODUCTION',
  executionSource: { sourceType: 'LATEST' }, batch: true, fileDigest: 'f1', rows: [parseExactJson(order)] }
const last = () => request.mock.lastCall[0]

test('生产申请与执行独立确认，单笔、批量和模板保留请求中的数字原文', () => {
  getTestRunSchema({ ...job, rows: [] })
  expect(last()).toMatchObject({ url: '/rule/test-runs/schema', method: 'post' })
  submitTestRun(job)
  expect(last()).toMatchObject({ url: '/rule/test-runs/submit', method: 'post', params: { confirmed: true }, data: stringifyExactJson(job) })
  const body = { request: job, approvalId: '10001', confirmed: true }
  executeTestRun(body, 123456)
  expect(last()).toMatchObject({ url: '/rule/test-runs/execute', method: 'post', timeout: 123456, data: stringifyExactJson(body) })
  testRunTemplate(job)
  expect(last()).toMatchObject({ url: '/rule/test-runs/template', responseType: 'blob', data: stringifyExactJson(job) })
  downloadTestRun('10001')
  expect(last()).toMatchObject({ url: '/rule/test-runs/10001/download', responseType: 'blob' })
})

test('上传仅携带目标和文件，历史、文件和已批准的请求行保留 0、false、null 及精确数字', () => {
  const file = new File(['xlsx'], 'orders.xlsx')
  parseTestRunFile({ ...job, rows: [] }, file)
  expect(last().url).toBe('/rule/test-runs/parse')
  expect(last().data.get('file')).toBe(file)
  expect(JSON.parse(last().data.get('request')).rows).toEqual([])
  const rows = '{"data":{"rows":[' + order + ']}}'
  expect(stringifyExactJson(last().transformResponse[0](rows).data.rows[0])).toBe(order)
  testRunHistory({ request: job, limit: 12 })
  expect(last().url).toBe('/rule/test-runs/history')
  expect(stringifyExactJson(last().transformResponse[0](rows).data.rows[0])).toBe(order)
  getTestRun('10001')
  const raw = '{"data":{"request":{"targetId":9007199254740999,"rows":[' + order + ']}}}'
  const saved = last().transformResponse[0](raw).data.request
  expect(saved.targetId).toBe('9007199254740999')
  expect(stringifyExactJson(saved.rows[0])).toBe(order)
})

test('结果明细和原始输入的同名长整数、负数与小数保持各自类型', () => {
  getTestRun('report')
  const raw = '{"data":{"request":{"rows":[' + order + ']},"results":[{"result":{"id":-9007199254740993,"money":0.1234567890123456789123}}]}}'
  const saved = last().transformResponse[0](raw).data
  expect(stringifyExactJson(saved.request.rows[0])).toBe(order)
  expect(stringifyExactJson(saved.results[0].result)).toBe('{"id":-9007199254740993,"money":0.1234567890123456789123}')
})

test('新通道的分流生产组和测试组结果分别保留大数和零值原文', () => {
  executeTestRun({ request: { ...job, targetType: 'EXPERIMENT', batch: false }, approvalId: 'OK', confirmed: true })
  const raw = '{"data":{"experimentResult":{"productionGroup":{"result":' + order + '},"testGroups":[{"result":false},{"result":0}]}}}'
  const result = last().transformResponse[0](raw).data.experimentResult
  expect(result.productionGroup.resultJson).toBe(order)
  expect(result.testGroups.map(group => group.resultJson)).toEqual(['false','0'])
  expect(Object.keys(result)).not.toContain('__rawExperimentJson')
})

test('审批列表、审批操作和取消运行分开提交', () => {
  listTestRuns({ pageNum: 2, pageSize: 20, review: true })
  expect(last()).toMatchObject({ url: '/rule/test-runs/list', params: { review: true, pageNum: 2, pageSize: 20 } })
  reviewTestRun('10001', 'REJECT', '核对来源')
  expect(last()).toMatchObject({ url: '/rule/test-runs/10001/review', method: 'post', data: { action: 'REJECT', comment: '核对来源' } })
  cancelTestRun('10001')
  expect(last()).toMatchObject({ url: '/rule/test-runs/10001/cancel', method: 'post' })
})
