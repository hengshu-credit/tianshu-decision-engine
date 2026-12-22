import { findNodeAtLocation, parseTree } from 'jsonc-parser'
import request from './request'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { parseExperimentResponse } from '@/utils/experimentResponse'
import { parseMetadataResponse, metadataResponse } from '@/utils/metadataResponse'

/**
 * @typedef {{targetType:'RULE'|'EXPERIMENT', targetId:string|number, projectId?:string|number,
 *   executionSource?:object, versionId?:string|number, mode:'OFFLINE'|'PRODUCTION',
 *   batch:boolean, rows:object[], fileDigest?:string, scenarioId?:string|number,
 *   expectationJson?:string, expectedResponseJson?:string}} TestRunRequest
 */
const base = '/rule/test-runs'

// 先剥离用户输入，避免把业务字段中的 id 当成元数据 ID 转成字符串或丢失数字精度。
function parseRunResponse(text) {
  if (typeof text !== 'string') return text
  const errors = []
  const root = parseTree(text, errors)
  if (root?.type !== 'object' || errors.length) {
    throw new Error('未收到完整的测试响应，请刷新测试记录核对订单状态，避免重复提交')
  }
  const paths = [['data', 'request', 'rows'], ['data', 'rows'], ['data', 'sampleParams'], ['data', 'schema', 'sampleParams'], ['data', 'experimentResult']]
  const results = findNodeAtLocation(root, ['data', 'results'])
  results?.children?.forEach((_, index) => paths.push(['data', 'results', index, 'result']))
  const fields = paths.map(path => ({ path, node: findNodeAtLocation(root, path) }))
    .filter(item => item.node).sort((a, b) => a.node.offset - b.node.offset)
  const parts = []
  let cursor = 0
  for (const { node } of fields) {
    parts.push(text.slice(cursor, node.offset), 'null')
    cursor = node.offset + node.length
  }
  parts.push(text.slice(cursor))
  const response = parseMetadataResponse(parts.join(''))
  for (const { node, path } of fields) {
    const parent = path.slice(0, -1).reduce((obj, key) => obj[key], response)
    const content = text.slice(node.offset, node.offset + node.length)
    parent[path.at(-1)] = path.at(-1) === 'experimentResult'
      ? parseExperimentResponse('{"data":' + content + '}').data : parseExactJson(content)
  }
  return response
}

const runResponse = { transformResponse: [parseRunResponse], timeout: 180000 }

function post(path, data, config, prefix = base) {
  return request({
    ...runResponse, method: 'post', url: prefix + path, headers: { 'Content-Type': 'application/json' },
    data: stringifyExactJson(data), ...config,
  })
}

// 助手联调复用原生测试请求和响应的精度处理，服务端额外校验离线证据。
const assistant = '/rule/ai/tests'
export const replayAssistantTest = data => post('/replay', data, { inlineError: true }, assistant)
export const submitAssistantTest = data => post('/submit', data, { inlineError: true }, assistant)
export const executeAssistantTest = data => post('/execute', data, { inlineError: true }, assistant)

/** @param {TestRunRequest} data */
export const getTestRunSchema = data => post('/schema', data)
export const getExperimentPreviewSchema = experiment => post('/experiment-preview/schema', experiment)
export const executeExperimentPreview = (data, timeout) => post('/experiment-preview/execute', data, { timeout })
/** @param {TestRunRequest} data 已由申请人确认的单笔或整批请求 */
export const submitTestRun = data => post('/submit', data, { params: { confirmed: true } })
/** @param {{request:TestRunRequest, approvalId?:string, confirmed?:boolean, scenarioId?:string|number, expectationJson?:string, expectedResponseJson?:string}} data */
export const executeTestRun = (data, timeout = 180000) => post('/execute', data, { timeout })
// 恢复沿用服务端原审批快照，不能带入当前工作区的参数、版本或行号。
export const resumeTestRun = (id, traceId, attemptNo) => post('/' + id + '/resume', { traceId, confirmed: true, attemptNo }, { inlineError: true })
export const getTestRun = (id, { signal, timeout = runResponse.timeout } = {}) =>
  request({ ...runResponse, signal, timeout, method: 'get', url: base + '/' + id })
export const changeTestRunRow = (id, rowNo, change, timeout = 180000) =>
  post(baseRow(id, rowNo), change, { timeout, inlineError: true })
export const getTestRunTrace = (id, rowNo) =>
  request({ method: 'get', url: base + baseRow(id, rowNo) + '/trace', inlineError: true })
function baseRow(id, rowNo) { return '/' + id + '/rows/' + rowNo }
export const listTestRuns = params => request({ ...metadataResponse, method: 'get', url: base + '/list', params })
export const reviewTestRun = (id, action, comment) => request({
  ...runResponse, method: 'post', url: base + '/' + id + '/review', data: { action, comment },
})
export const cancelTestRun = id => request({ ...runResponse, method: 'post', url: base + '/' + id + '/cancel' })
export const testRunHistory = data => post('/history', data)
export const testRunTemplate = data => post('/template', data, { transformResponse: [], responseType: 'blob' })
export const downloadTestRun = id => request({ method: 'get', url: base + '/' + id + '/download', responseType: 'blob', timeout: 180000 })

export function parseTestRunFile(target, file) {
  const data = new FormData()
  data.append('request', stringifyExactJson(target))
  data.append('file', file)
  return request({ ...runResponse, url: base + '/parse', method: 'post', data })
}
