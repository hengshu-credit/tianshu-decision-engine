import { responseCodes } from './responseCodes'
import { fieldsSchema } from './fieldSchema'
import { EXAMPLE_CREDENTIALS } from './codeSamples'
import { PLATFORM_CODES } from '../platformResponse'

const runtimePath = '/api/rule/runtime'
export const tokenEndpoint = { id: 'issueProjectToken', title: '认证鉴权', method: 'POST', path: '/api/rule/auth/token' }
export const healthEndpoint = { id: 'checkReadiness', title: '健康检查', method: 'GET', path: '/actuator/health/readiness' }
export const projectEndpoints = [healthEndpoint, tokenEndpoint]
export function tokenExample(doc) {
  const auth = doc.authentications.find(item => item.authType !== 'BEARER_TOKEN')
  const expiresInSeconds = Number(auth?.tokenTtlSeconds ?? 7200)
  return {
    accessToken: EXAMPLE_CREDENTIALS.BEARER_TOKEN, tokenType: 'Bearer', projectCode: doc.project.projectCode,
    expiresInSeconds, graceExpiresInSeconds: expiresInSeconds + Number(auth?.tokenGraceSeconds ?? 600)
  }
}
export const recoveryMode = {
  type: 'string', enum: ['ORIGINAL_ONLY', 'CACHE_THEN_CALL'], default: 'ORIGINAL_ONLY',
  description: '可选，默认 ORIGINAL_ONLY。优先复用原调用和异步回执，原调用失败或确认无结果时才可能重新取数。CACHE_THEN_CALL 先查可用缓存，未命中可重新查询并计费。'
}
export const executionStates = {
  QUEUED: '已受理并排队，等待服务端执行。',
  RUNNING: '执行中，稍后查询同一追踪号。',
  WAITING_EXTERNAL: '正在等待外数。可轮询原任务的接口继续使用原回执。',
  PAUSED_ROUTING: '分流条件异常已暂停。修复后用原实验追踪号恢复。尚未绑定策略的最新版本实验可以采用修复后的路由配置，固定版本仍受原版本约束。',
  FAILED_RETRYABLE: '本次执行失败。核对 errorMessage 和 intermediate，修复依赖后恢复。',
  UNKNOWN_RETRYABLE: '外部操作的结果待核实。先核对原调用的状态和回执，再决定是否恢复。',
  SUCCEEDED: '执行成功，可读取最终结果。业务通过或拒绝由规则输出决定。'
}
export const runtimeOperations = [
  { id: 'getExecutionStatus', title: '查询执行状态', method: 'get', path: runtimePath + '/executions/{traceId}', idName: 'traceId',
    description: '传入原规则或实验的根追踪号。HTTP 200 表示查询成功，执行进度见 data.status，尝试次数见 data.attemptNo。未完成时可查看 data.intermediate。', schema: 'ExecutionStatus', codes: ['000000','300001','300002','300003','300004','300005','501001','301002','400002'] },
  { id: 'getExecutionResult', title: '读取最终结果', method: 'get', path: runtimePath + '/executions/{traceId}/result', idName: 'traceId',
    description: 'HTTP 200 返回原规则结果或完整实验结果。开放接口订单按规则结果结构读取。HTTP 202 表示结果尚未就绪，请继续查状态。', schema: 'ExecutionResult', codes: ['000000','300001','300002','300003','300004','300005','501001','301002','400008','400002'] },
  { id: 'resumeExecution', title: '从断点继续执行', method: 'post', path: runtimePath + '/executions/{traceId}/resume', idName: 'traceId',
    description: '修复异常后用原追踪号恢复。通常留空请求体，由服务端读取原参数。补交时将原业务参数放入 params，开放接口订单使用映射后的规则参数。已完成的订单返回已保存的结果。', schema: 'ExecutionResult' },
  { id: 'getExternalCall', title: '读取一次外数调用的报文', method: 'get', path: runtimePath + '/external-calls/{callId}', idName: 'callId',
    description: '从执行明细取得 callId，读取本项目已记录的报文。originalResponseBody 和 responseBody 的可用性取决于接口的报文保留配置，可检查 originalResponseAvailable、rawResponseAvailable。查询日志不会触发新的供应商调用。', schema: 'ExternalCall', codes: ['000000','300001','300002','300003','300004','300005','501001','301002','400002'] }
]

const str = { type: 'string' }
const integer = { type: 'integer' }
const nullableInteger = { type: ['integer','null'] }
const bool = { type: 'boolean' }
const nullableText = { type: ['string','null'] }
const ref = name => ({ $ref: '#/components/schemas/' + name })
const object = properties => ({ type: 'object', properties })
const list = items => ({ type: 'array', items })
const json = schema => ({ 'application/json': { schema } })

export function apiResponseHeaders(mapping, status) {
  const headers = { 'X-Trace-Id': { description: '响应包含追踪号时返回', schema: str } }
  if (mapping?.enabled) {
    headers['X-Rule-Standard-Code'] = { description: '映射前的标准结果码', schema: str }
    headers['X-Rule-Code-Mapping-Version'] = { description: '本次使用的结果码映射版本', schema: str }
  }
  if (Number(status) === 429) headers['Retry-After'] = { description: '若返回，等待的秒数', schema: integer }
  return headers
}

export const runtimeSchemas = {
  RuleResult: object({ traceId: str, revisionId: nullableInteger, artifactDigest: nullableText, result: {}, traces: list({}),
    success: bool, executeTimeMs: integer, errorMessage: nullableText, attemptNo: integer, resumed: bool, reusedCount: integer, reexecutedCount: integer, executionStatus: nullableText, retryAfterMs: nullableInteger }),
  ExperimentGroup: object({ traceId: nullableText, groupCode: str, groupName: str, groupType: str, ruleId: nullableInteger, ruleCode: nullableText, ruleVersion: nullableInteger, revisionId: nullableInteger, matched: bool, skipped: bool, success: bool, result: {}, traces: list({}), routeReason: nullableText, errorMessage: nullableText, executeTimeMs: integer }),
  ExperimentResult: object({ experimentTraceId: str, experimentCode: str, experimentName: str, requestKey: str, versionId: nullableInteger, version: nullableInteger, success: bool, errorMessage: nullableText, productionGroup: { anyOf: [ref('ExperimentGroup'), { type: 'null' }] }, testGroups: list(ref('ExperimentGroup')), tags: list(str), executeTimeMs: integer }),
  ExecutionResult: { anyOf: [ref('RuleResult'), ref('ExperimentResult')] },
  ExecutionStatus: object({ traceId: str, status: { type: 'string', description: Object.keys(executionStates).join(' / ') }, pollingDisposition: str, attemptNo: integer, revisionId: nullableInteger, artifactDigest: nullableText, intermediate: { type: ['object','null'] }, errorMessage: nullableText, expireTime: nullableText, result: { anyOf: [ref('RuleResult'), { type: 'null' }] } }),
  ExternalCall: object({ callId: str, traceId: str, rootTraceId: str, requestBody: {}, responseBody: {}, originalRequestBody: {}, originalResponseBody: {}, rawRequestAvailable: bool, rawResponseAvailable: bool, originalRequestAvailable: bool, originalResponseAvailable: bool }),
  ProjectToken: object({ accessToken: str, tokenType: str, tokenCode: str, projectCode: str, authCode: str, authType: str, issuedAt: str, expiresAt: str, graceExpiresAt: str, expiresInSeconds: integer, graceExpiresInSeconds: integer })
}

export function runtimeResponses(mapping, schema, codes, successData) {
  const responses = {}
  for (const item of responseCodes(mapping)) {
    if (codes && !codes.includes(item.systemCode)) continue
    const success = item.systemCode === '000000'
    const response = responses[item.httpStatus] ||= {
      description: '', headers: apiResponseHeaders(mapping, item.httpStatus), content: json(object({
        code: { type: 'string', enum: [], pattern: mapping?.enabled ? '^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$' : '^[0-9]{6}$', example: item.code },
        message: { ...str, example: item.message }, detail: nullableText, traceId: nullableText,
        success: { type: 'boolean', example: success }, data: success ? (typeof schema === 'string' ? ref(schema) : schema) : {}
      }))
    }
    const media = response.content['application/json']
    media.example ||= { success, code: item.code, message: item.message, traceId: 'trace-example', data: success ? successData : null }
    const values = media.schema.properties.code.enum
    if (!values.includes(item.code)) values.push(item.code)
    response.description += (response.description ? '。' : '') + item.code + ' ' + item.message
  }
  return responses
}

export function experimentPath(code) { return runtimePath + '/experiment/execute/' + encodeURIComponent(code) }
export function executionFailures(mapping) {
  const rows = responseCodes(mapping)
  const sample = (status, summary, detail, description) => {
    const row = rows.find(item => item.systemCode === status.code)
    return { summary, description, value: { success: false, code: row.code, message: row.message, detail, traceId: 'trace-example', data: null } }
  }
  return {
    timeout: sample(PLATFORM_CODES.REQUEST_TIMEOUT, '接口超时', '请求超过服务端处理时限',
      '收到超时响应后，先按根追踪号查询执行状态。客户端等待超时时，服务端可能仍在处理。'),
    interrupted: sample(PLATFORM_CODES.EXECUTION_UNKNOWN, '接口中断', '订单已受理，执行中断后暂时无法确认结果',
      '这是服务端能够返回结果未知时的响应。网络断开时可能没有 HTTP 响应，请查询原订单，避免重复提交。')
  }
}

export function addExecutionFailures(responses, mapping) {
  const media = responses[504].content['application/json']
  delete media.example
  media.examples = executionFailures(mapping)
}
export const experimentParameters = {
  externalRecoveryMode: recoveryMode,
  requestKey: { type: 'string', description: '每笔进件唯一。相同请求重试沿用原值及原请求内容。省略时再次提交会创建独立执行。' },
  clientAppName: { type: 'string', description: '调用方应用名' },
  requestTime: { type: 'string', description: '可选的本地日期时间，例如 2026-01-15T09:30:00。重试沿用原值。' },
  versionMode: { type: 'string', enum: ['LATEST','FIXED'], description: '省略时使用当前版本' },
  versionId: { type: 'integer', format: 'int64', description: 'FIXED 时必须提供本实验的版本记录 ID' }
}
export function addRuntimePaths(paths, doc, security) {
  const traceId = 'trace-example'
  const runtimeExamples = {
    ExecutionStatus: { traceId, status: 'SUCCEEDED', pollingDisposition: 'SUCCEEDED', attemptNo: 1 },
    ExecutionResult: { traceId, success: true, attemptNo: 1, result: {}, traces: [], executeTimeMs: 12 },
    ExternalCall: { traceId, rootTraceId: traceId, callId: 'call-example', requestBody: {}, responseBody: {}, rawRequestAvailable: true, rawResponseAvailable: true }
  }
  for (const experiment of doc.experiments) {
    const params = fieldsSchema(experiment.requestFields, 'params')
    const body = json({ ...object({ ...experimentParameters, params }), allOf: [{
      if: { required: ['versionMode'], properties: { versionMode: { const: 'FIXED' } } }, then: { required: ['versionId'] }
    }] })
    body['application/json'].example = experiment.exampleBody
    paths[experimentPath(experiment.experimentCode)] = { post: {
      operationId: 'experiment_' + experiment.experimentCode, summary: experiment.experimentName || experiment.experimentCode,
      description: [experiment.description, '生产组决策位于 data.productionGroup.result。', experiment.routingMode === 'CONDITION' && '分流条件异常策略 ' + experiment.routingErrorPolicy + '。', !experiment.inputFieldsAvailable && '当前输入字段快照不可用。'].filter(Boolean).join('\n'),
      tags: ['分流实验'], security: security.alternatives, requestBody: { required: false, content: body },
      responses: runtimeResponses(doc.codeMapping, 'ExperimentResult', null, {
        experimentTraceId: traceId, experimentCode: experiment.experimentCode, success: true, executeTimeMs: 12,
        productionGroup: { success: true, result: {} }
      })
    } }
    addExecutionFailures(paths[experimentPath(experiment.experimentCode)].post.responses, doc.codeMapping)
  }
  for (const item of runtimeOperations) {
    const operation = { operationId: item.id, summary: item.title, description: item.description, tags: ['执行与恢复'], security: security.alternatives,
      parameters: [{ in: 'path', name: item.idName, required: true, schema: str, example: item.idName === 'callId' ? 'call-example' : traceId }],
      responses: runtimeResponses(doc.codeMapping, item.schema, item.codes, runtimeExamples[item.schema]) }
    if (item.id === 'resumeExecution') {
      operation.requestBody = { required: false, description: '默认留空，补交的 params 必须与原订单一致。', content: {
        'application/json': {
          schema: object({ externalRecoveryMode: recoveryMode, params: { type: 'object', description: '原订单业务参数' } }),
          example: { externalRecoveryMode: recoveryMode.default }
        }
      } }
    }
    paths[item.path] = { [item.method]: operation }
  }
  if (security.base.length) paths[tokenEndpoint.path] = { post: {
    operationId: tokenEndpoint.id, summary: '项目基础凭据换取临时令牌', tags: [tokenEndpoint.title],
    description: '使用启用的项目基础凭据，无需 Body。后续以 Authorization: Bearer <accessToken> 调用项目接口。有效期取决于凭据配置。',
    security: security.base, responses: runtimeResponses(doc.codeMapping, 'ProjectToken', ['000000','300001','300002','400002'], tokenExample(doc))
  } }
  const healthStatus = status => ({ 'application/json': { schema: object({ status: str }), example: { status } } })
  paths[healthEndpoint.path] = { get: {
    operationId: healthEndpoint.id, summary: '检查决策服务是否就绪', tags: [healthEndpoint.title], security: [],
    description: '使用允许访问健康探针的内网服务地址，无需项目凭据。HTTP 200 且 status 为 UP 表示服务已就绪。',
    responses: {
      '200': { description: '服务就绪', content: healthStatus('UP') },
      '503': { description: '服务暂未就绪', content: healthStatus('DOWN') }
    }
  } }
}
