// 脱敏演示记录。在离线评审稿和浏览器测试中使用相同的业务结构。
const origin = 'https://profiles.example.test'
const path = value => ({ kind: 'PATH', protocolPath: true, resolved: true, value })
const ref = (refId, code, label, valueType = 'STRING') => ({
  kind: 'REFERENCE', refType: 'VARIABLE', refId, code, label, valueType, version: 2,
})
const input = { applicantId: 'DEMO-031', creditLimit: 30000 }
const fields = [
  { id: 'customer', location: 'JSON', path: 'customer_id', value: ref(1042, 'applicantId', '申请人编号'), required: true },
  { id: 'limit', location: 'JSON', path: 'limit', value: ref(1033, 'creditLimit', '申请额度', 'INTEGER'), required: false },
]
const source = {
  id: '21', scope: 'PROJECT', projectId: '10', datasourceCode: 'customer_profile', datasourceName: '客户画像服务',
  providerName: '示例数据服务商', protocol: 'HTTPS', baseUrl: origin,
  authType: 'TOKEN_API', tokenCacheSeconds: 3600, _secretConfigured: { '/authConfig': true }, status: 1,
  description: '为新客准入和授信复核提供客户画像数据。',
}
// 鉴权预览接口只返回协议字段和参数来源，不含凭据或样例原文。
const inheritedAuth = {
  datasourceId: source.id, datasourceName: source.datasourceName, datasourceCode: source.datasourceCode,
  source: 'DEPENDENCY', versionNo: 2, revisionNo: 4, baseUrl: source.baseUrl, authType: 'TOKEN_API', configured: true,
  tokenUrl: '/oauth/token', method: 'POST', contentType: 'application/x-www-form-urlencoded', nullPolicy: 'FAIL',
  inputs: [{ path: 'headers.X-Tenant', kind: 'REFERENCE', refType: 'VARIABLE', refId: '1192' },
    { path: 'body.grant_type', kind: 'LITERAL' }, { path: 'body.client_id', kind: 'LITERAL' },
    { path: 'body.client_secret', kind: 'LITERAL' }],
  tokenPath: 'body.access_token', expiresInPath: 'body.expires_in', tokenPlacement: 'HEADER',
  tokenHeaderName: 'Authorization', tokenPrefix: 'Bearer ', tokenCacheSeconds: source.tokenCacheSeconds,
  hasScript: false, hasSample: true,
}
const eq = (field, value) => ({ type: 'condition', path: field, operator: '==', value })
const group = (...children) => ({ type: 'group', operator: 'AND', children })
const literal = value => ({ kind: 'LITERAL', valueType: 'STRING', value })
const lookup = { mode: 'HIT', condition: group(eq('response.httpStatus', 200), eq('response.body.code', 'OK'),
  { type: 'condition', path: 'response.body.data.score', operator: 'not_null' }) }
const exceptionBranches = [
  { id: 'timeout', name: '查询超时', condition: group(eq('success', false),
    { type: 'condition', path: 'errorMessage', operator: 'contains', value: '超时' }), value: literal('稍后重试') },
  { id: 'other', name: '其他失败', condition: eq('success', false), value: literal('转人工复核') },
]
const api = {
  id: '22', datasourceId: '21', apiCode: 'profile_score', apiName: '客户信用评分查询',
  requestMethod: 'POST', endpointUrl: '/v2/profile/score', contentType: 'application/json', requestMode: 'SYNC',
  authMode: 'INHERIT', tokenRefreshAheadSeconds: 60, timeoutMs: 3000,
  responseCacheSeconds: 600, cacheKeyConfig: { components: [{ path: 'applicantId' }] },
  exceptionStrategy: 'RETRY', retryCount: 3, retryIntervalMs: 300, retryBackoffMultiplier: 2, retryMaxIntervalMs: 1000, retryNonIdempotent: 1,
  successCondition: group(eq('httpStatus', 200), { type: 'condition', path: 'body.code', operator: 'in', values: ['OK', 'CACHED', 'NO_DATA'] }),
  exceptionCondition: group(eq('body.code', 'ERROR')),
  retryCondition: eq('body.code', 'BUSY'),
  billingCondition: lookup, unitPrice: '0.10', billingItemCode: 'PROFILE_QUERY', status: 1,
  responseScript: 'if (httpStatus == 200) {\n    return body;\n}\nreturn null;',
}
const body = { customer_id: 'DEMO-031', limit: 30000 }
const auth = {
  authType: 'TOKEN_API', method: 'POST', datasourceCode: 'customer_profile', success: true,
  tokenUrl: origin + '/oauth/token', tokenPath: 'body.access_token', expiresInPath: 'body.expires_in',
  expiresInSeconds: 3600, response: { httpStatus: 200 },
}
const preview = {
  networkCalled: false, method: 'POST', url: origin + '/v2/profile/score',
  headers: { 'Content-Type': 'application/json', Authorization: '••••••' }, body,
}
const result = { creditScore: 712, overdueCount: 0 }
const response = { httpStatus: 200, body: { code: 'OK', data: { score: 712, overdue: 0 } } }
const status = { httpStatus: 200, requestIssued: true, attemptCount: 1, retryCount: 0, billed: true, circuitOpen: false }
const steps = [
  { type: 'REQUEST_INPUT', label: '规则请求入参', status: 'SUCCESS', input },
  { type: 'AUTHENTICATION', label: '外数鉴权', status: 'SUCCESS', output: { authType: 'TOKEN_API', token: '••••••' } },
  { type: 'API_REQUEST', label: '组装请求', status: 'SUCCESS', output: { method: 'POST', url: preview.url, body } },
  { type: 'EXTERNAL_REQUEST', label: '发起外部请求', status: 'SENT', attemptNo: 1, input: { method: 'POST', url: preview.url } },
  { type: 'EXTERNAL_RESPONSE', label: '外部响应', status: 'SUCCESS', durationMs: 76, output: response },
  { type: 'RESPONSE_MAPPING', label: '组装响应', status: 'SUCCESS', input: response.body, output: result },
  { type: 'EXTERNAL_ASSIGNMENT', label: '写入信用分', status: 'SUCCESS', refType: 'VARIABLE', refId: 1024,
    refCode: 'creditScore', refLabel: '信用分', valueType: 'INTEGER', version: 2, targetPath: 'creditScore', resultPath: 'body.creditScore', value: 712 },
]
function spec(old) {
  return { version: 2, nullPolicy: 'OMIT', requestFields: old ? [fields[0], { id: 'legacy', location: 'JSON', path: 'channel',
    value: { kind: 'LITERAL', value: 'WEB', valueType: 'STRING' } }] : fields, responseBranches: [
    { id: 'normal', name: '正常返回', sample: response.body, condition: { type: 'group', operator: 'AND', children: [
      { path: 'response.httpStatus', operator: '==', value: 200 },
      { type: 'group', operator: 'OR', children: [{ path: 'response.body.code', operator: '==', value: 'OK' },
        { path: 'response.body.code', operator: '==', value: 'CACHED' }] },
    ] }, mode: 'FIELDS', outputFields: [
      { id: 'score', path: 'creditScore', value: path(old ? 'response.body.score' : 'response.body.data.score') },
      { id: 'overdue', path: 'overdueCount', value: path('response.body.data.overdue') },
    ] },
    { id: 'none', name: '未查得记录', mode: 'VALUE', outputPath: 'reason', sample: { code: 'NO_DATA', message: '未查得记录' },
      condition: eq('response.body.code', 'NO_DATA'), value: path('response.body.message') },
  ], exceptionBranches,
  retryBranches: [{ id: 'busy', name: '服务繁忙', condition: eq('body.code', 'BUSY'), retryCount: 2,
    retryIntervalMs: 500, retryBackoffMultiplier: 2, retryNonIdempotent: 1 }] }
}
const submitResult = { code: 'OK', taskId: 'SAMPLE-001', billable: true }
const reportBody = { taskId: submitResult.taskId }
const reportResult = { state: 'DONE', score: 712, overdue: 0 }
const asyncConfig = {
  ...api, id: '23', apiName: '客户画像异步查询', apiCode: 'profile_report', requestMode: 'ASYNC', endpointUrl: '/reports',
  cacheKeyConfig: { components: [{ path: 'applicantId' }, { path: 'creditLimit' }] },
  successCondition: eq('body.state', 'DONE'), exceptionCondition: eq('body.state', 'FAILED'), retryCondition: '',
  billingItemCode: 'PROFILE_REPORT', billingCondition: { mode: 'STEP_RESPONSE', stepId: 'submit', flagPath: 'response.body.billable' },
  executionConfig: { version: 2, nullPolicy: 'OMIT', exceptionBranches, steps: [
    { id: 'submit', name: '提交报告任务', type: 'HTTP', requestMethod: 'POST', endpointUrl: '/reports',
      authMode: 'INHERIT', contentType: 'application/json', requestFields: fields, requestSample: body, responseSample: submitResult,
      successConditionTree: group(eq('body.code', 'OK'), { path: 'body.taskId', operator: 'not_empty' }),
      exceptionConditionTree: eq('body.code', 'REJECTED'), retryConditionTree: eq('body.code', 'BUSY'),
      retryCount: 3, retryIntervalMs: 500, retryBackoffMultiplier: 2, retryMaxIntervalMs: 2000, retryNonIdempotent: 1,
      responseBranches: [{ id: 'accepted', name: '任务已受理', condition: eq('response.body.code', 'OK'), mode: 'FIELDS',
        outputFields: [{ id: 'task-code', path: 'taskId', value: path('response.body.taskId') }] }] },
    { id: 'report', name: '查询报告', type: 'HTTP', requestMethod: 'POST', endpointUrl: '/reports/result',
      authMode: 'INHERIT', contentType: 'application/json', when: { path: 'steps.submit.body.taskId', operator: 'exists' },
      requestFields: [{ id: 'task', location: 'JSON', path: 'taskId', required: true, value: path('steps.submit.body.taskId') }],
      requestSample: reportBody, responseSample: reportResult, successConditionTree: eq('httpStatus', 200),
      exceptionConditionTree: eq('body.state', 'INVALID'), retryConditionTree: eq('httpStatus', 503),
      retryCount: 3, retryIntervalMs: 300, retryBackoffMultiplier: 2, retryNonIdempotent: 1,
      responseBranches: [
        { id: 'ready', name: '报告已生成', condition: eq('response.body.state','DONE'), mode: 'FIELDS', outputFields: [
          { id: 'state', path: 'state', value: path('response.body.state') },
          { id: 'score', path: 'creditScore', value: path('response.body.score') },
          { id: 'overdue', path: 'overdueCount', value: path('response.body.overdue') },
        ] },
        { id: 'pending', name: '等待生成', condition: eq('response.body.state','PENDING'), mode: 'VALUE', value: path('response.body') },
      ],
      poll: { maxAttempts: 5, intervalMs: 1000, backoffMultiplier: 2, maxIntervalMs: 5000,
        until: eq('body.state', 'DONE'), failure: eq('body.state', 'FAILED'), failureMode: 'TERMINATE' } },
  ] },
}
const asyncPreview = { networkCalled: false, steps: {
  submit: { type: 'HTTP', sampleOnly: true, networkCalled: false, request: { ...preview, url: origin + '/reports' } },
  report: { type: 'HTTP', sampleOnly: true, networkCalled: false, request: {
    method: 'POST', url: origin + '/reports/result', body: reportBody, contentType: 'application/json', networkCalled: false } },
} }
const oldAsync = JSON.parse(JSON.stringify(asyncConfig))
oldAsync.executionConfig.steps[1].poll.maxAttempts = 3
oldAsync.executionConfig.steps[1].poll.backoffMultiplier = 1
oldAsync.executionConfig.steps[0].successConditionTree = eq('body.code', 'OK')
oldAsync.executionConfig.steps[1].responseBranches[0].outputFields[1].value = path('response.body.oldScore')
oldAsync.executionConfig.exceptionBranches[0].value = literal('人工排查')
oldAsync.billingCondition = { mode: 'QUERY' }
oldAsync.cacheKeyConfig = api.cacheKeyConfig
const log = {
  id: '301', moduleType: 'DATASOURCE', actionType: 'API_INVOKE', targetRefId: '22', targetName: api.apiName, targetCode: api.apiCode,
  requestMethod: 'POST', requestUrl: preview.url, providerRequest: 1, cacheStatus: 'MISS', costTimeMs: 84, responseStatus: 200,
  createTime: '2026-12-14 14:08:15', traceId: 'DEMO-API-031', rootTraceId: 'DEMO-RULE-031', callId: 'DEMO-CALL-031', success: 1,
}
const authLog = { id: '302', moduleType: 'DATASOURCE', actionType: 'AUTH_TEST', targetRefId: '21', targetName: source.datasourceName,
  targetCode: source.datasourceCode, requestMethod: 'POST', requestUrl: auth.tokenUrl, success: 1, responseStatus: 200,
  responseBody: JSON.stringify(auth), createTime: '2026-12-14 14:03:01', costTimeMs: 22, traceId: 'DEMO-AUTH-03' }
const samples = {
  EXTERNAL_DATASOURCE: {
    label: '外数数据源', name: source.datasourceName,
    before: { ...source, baseUrl: 'https://legacy.example.test', authType: 'API_KEY', tokenCacheSeconds: 0 },
    after: source, auth, authLog,
  },
  EXTERNAL_API: {
    label: '外数 API', name: api.apiName, inheritedAuth,
    before: { ...api, endpointUrl: '/v1/profile/score', timeoutMs: 2000, retryCount: 1, retryBackoffMultiplier: 1, responseCacheSeconds: 0, cacheKeyConfig: null,
      billingCondition: { mode: 'QUERY' }, executionConfig: JSON.stringify(spec(true)), responseScript: 'if (httpStatus == 200) {\n    return body;\n}\nreturn {};'},
    after: { ...api, executionConfig: spec(false) }, oldAsync, asyncConfig, preview, asyncPreview,
    response: { networkCalled: false, responseBranchId: 'normal', response, body: result },
    noData: { networkCalled: false, responseBranchId: 'none', response: { httpStatus: 200, body: { code: 'NO_DATA', message: '未查得记录' } }, body: { reason: '未查得记录' } },
    stepResponses: [
      { networkCalled: false, responseBranchId: 'accepted', response: { httpStatus: 200, body: submitResult }, body: reportBody },
      { networkCalled: false, responseBranchId: 'ready', response: { httpStatus: 200, body: reportResult }, body: { state: 'DONE', ...result } },
    ],
    invoke: { success: true, status, costTimeMs: 84, body: result, traceSteps: steps }, log,
    history: [
      { label: '完整调用', data: log, steps },
      { label: '缓存命中', data: { ...log, traceId: 'DEMO-CACHE-01', callId: 'DEMO-CACHE', costTimeMs: 0,
        providerRequest: 0, cacheStatus: 'HIT', responseStatus: null },
        steps: [steps[0], { type: 'CACHE_RESULT', label: '缓存返回外数结果', input: { cacheStatus: 'HIT' }, output: result, status: 'SUCCESS' }, steps[6]] },
      { label: '请求失败', data: { ...log, traceId: 'DEMO-FAILED', callId: 'DEMO-FAILED', success: 0, responseStatus: 503 },
        steps: [...steps.slice(0, 4), { type: 'EXTERNAL_RESPONSE', label: '服务不可用', status: 'FAILED', output: { httpStatus: 503 } }] },
      { label: '缺少阶段记录', data: { ...log, traceId: 'DEMO-OLD', callId: 'DEMO-OLD', providerRequest: null, cacheStatus: null }, steps: [] },
    ],
  },
}
module.exports = { samples }
