import { parseMetadataResponse } from './metadataResponse'
import { isExactNumber } from './exactJson'
import { hasCondition } from './apiExecution'
import { attachBackoff } from './externalBackoff'
import { buildResourcePreview, previewText, resourceFieldLabel } from './resourceVersionPreview'

export const isExternalResource = type => ['EXTERNAL_DATASOURCE', 'EXTERNAL_API'].includes(type)
const areas = {
  connection: '连接信息', authentication: '鉴权与令牌', executionConfig: '执行策略',
  response: '按条件组装响应', steps: '多步调用', conditions: '成功与异常判断', exceptions: '按条件处理异常', retry: '重试与熔断',
  retryRules: '按条件重试', requestRules: '按条件选择请求字段',
  capacity: '连接与限流', cache: '响应缓存', billing: '计费规则', capture: '报文留存',
  requestScript: '请求处理脚本', responseScript: '响应处理脚本', samples: '测试样例', other: '其他配置',
}
// 接口按实际阅读顺序组织，脚本跟随它处理的请求或响应。
export const apiPreviewGroups = [
  { key: 'request', title: '请求配置', sections: ['connection', 'authentication', 'executionConfig', 'requestRules', 'requestScript'] },
  { key: 'workflow', title: '多步调用', sections: ['steps'] },
  { key: 'result', title: '响应与异常', sections: ['conditions', 'response', 'responseScript', 'exceptions'] },
  { key: 'policy', title: '调用策略', sections: ['retryRules', 'retry', 'capacity', 'cache'] },
  { key: 'billing', title: '计费与留存', sections: ['billing', 'capture'] },
  { key: 'more', title: '样例与其他', sections: ['samples', 'other'] },
]
export const billingModes = {
  QUERY: ['查询计费', '按已发出的查询计费，不要求查得数据。本地校验未通过或直接命中缓存时不计费。'],
  HIT: ['查得计费', '仅当下方查得条件满足时计费，未查得不计费。'],
  STEP_RESPONSE: ['步骤响应计费', '指定提交步骤成功且原始响应的收费标志为布尔值 true 时计费一次。缓存、兜底和合并请求不计费，后续轮询不重复计费。'],
  BRANCH: ['条件分支计费', '按顺序使用首个匹配分支的计费结果。全部未命中时不计费。'],
  OFF: ['未配置计费条件', '未设置接口专属计费规则，单价本身不会触发计费。'],
  INVALID: ['计费配置异常', '无法确定计费方式或条件。'],
}

// 与 RuleBillingService.apiBillingMode 和 ExternalApiInvokeService 的判定优先级一致。
export function apiBillingPreview(api, spec) {
  const raw = api.billingCondition
  const config = decodeObject(raw)
  const declared = String(config?.mode || config?.billingMode || '').trim().toUpperCase()
  if (declared === 'STEP_RESPONSE') {
    const steps = Array.isArray(spec?.steps) ? spec.steps : []
    const matches = steps.filter(item => item?.id != null && String(item.id) === String(config.stepId))
    const step = matches.length === 1 && matches[0]
    if (!step || step.type !== 'HTTP' || step.poll || !config.flagPath) return { basis: 'INVALID' }
    return { basis: declared, step: [step.name, step.id].filter(Boolean).join(' · '),
      flag: { path: config.flagPath, operator: '==', value: true } }
  }
  if (spec?.version === 2 && Array.isArray(spec.billingBranches) && spec.billingBranches.length) return { basis: 'BRANCH' }
  if (raw == null || typeof raw === 'string' && !raw.trim()) {
    // 旧配置仍可通过 billingItemCode 按次入账。仅有单价不能据此判断开启了计费。
    if (String(api.billingItemCode || '').trim()) return { basis: 'QUERY' }
    return ['billingCondition','billingItemCode','unitPrice'].some(key => Object.hasOwn(api, key)) ? { basis: 'OFF' } : null
  }
  if (!plain(config)) return { basis: 'INVALID' }
  if (declared === 'QUERY' || !Object.keys(config).length) return { basis: 'QUERY' }
  const condition = config.condition ?? config
  if ((!declared || declared === 'HIT') && hasCondition(condition)) return { basis: 'HIT', condition }
  return { basis: 'INVALID' }
}

function branchNote(area, strategy) {
  if (area === 'requestRules') return '按顺序选择首个匹配分支的请求字段。未命中时使用接口默认字段。'
  if (area === 'response') return '按顺序匹配，首个命中分支决定输出。未命中时保留原响应体。'
  if (area === 'exceptions') {
    if (strategy === 'RETURN_DEFAULT') return '接口优先返回默认值，以下异常分支不生效。'
    if (strategy === 'WAIT') return '接口采用异常等待，以下异常分支不生效。'
    return '调用失败进入异常处理时，首个匹配分支提供兜底值。未命中时保留失败结果。'
  }
  if (area === 'retryRules') return '首个匹配分支覆盖对应的重试参数。未命中时沿用接口重试策略。'
  return ''
}

const fields = {
  connection: 'datasourceName datasourceCode providerName scope projectId projectName protocol baseUrl apiName apiCode datasourceId requestMode requestMethod endpointUrl contentType requestObjectId responseObjectId status description',
  authentication: 'authType authMode tokenCacheSeconds tokenRefreshAheadSeconds tokenRefreshOnUnauthorized tokenFailureCondition tokenLogEnabled',
  executionConfig: 'queryConfig requestMapping bodyTemplate inputValidationConfig',
  response: 'responseMapping',
  steps: 'asyncResultMode asyncTimeoutMs asyncPollConfig asyncCallbackUrl asyncResultPath',
  conditions: 'successCondition exceptionCondition exceptionStrategy fallbackValue',
  retry: 'retryCount retryIntervalMs retryOnTimeout retryNonIdempotent retryOnConnectionError retryBackoffMultiplier retryMaxIntervalMs retryStatusCodes retryCondition circuitBreakerEnabled circuitFailureRate circuitMinCalls circuitWindowSize circuitOpenSeconds circuitHalfOpenCalls',
  capacity: 'timeoutMs connectTimeoutMs readTimeoutMs maxConnections maxConnectionsPerRoute connectionRequestTimeoutMs idleConnectionTimeoutSeconds connectionTtlSeconds qpsLimit burstCapacity maxConcurrent concurrentWaitTimeoutMs',
  cache: 'responseCacheSeconds cacheKeyConfig responseCacheMaxSize responseCacheMaxBytes responseCacheRedisEnabled staleCacheSeconds',
  billing: 'billingItemCode unitPrice', capture: 'payloadCaptureConfig',
  requestScript: 'requestScript', responseScript: 'responseScript', samples: 'testSampleParams',
}
const labels = {
  providerName: '服务提供方', baseUrl: '基础地址', authType: '数据源鉴权', authMode: '接口鉴权',
  authConfig: '数据源鉴权配置', authApiConfig: '接口鉴权配置', headerConfig: '请求头配置', signatureSecret: '回调签名密钥',
  tokenCacheSeconds: '令牌缓存（秒）', tokenRefreshAheadSeconds: '提前刷新（秒）', tokenRefreshOnUnauthorized: '未授权后刷新',
  tokenLogEnabled: '记录令牌日志', tokenFailureCondition: '令牌失效条件', tokenUrl: '令牌地址', method: '请求方法',
  tokenPath: '令牌提取路径', expiresInPath: '有效期路径', tokenHeaderName: '令牌头名称', tokenPlacement: '令牌写入位置',
  responseCacheSeconds: '缓存时间（秒）', responseCacheMaxSize: '最大缓存条数', responseCacheMaxBytes: '最大缓存字节数',
  cacheKeyConfig: '缓存键', responseCacheRedisEnabled: 'Redis 缓存', staleCacheSeconds: '过期缓存宽限（秒）',
  successCondition: '成功条件', exceptionCondition: '异常条件', retryCondition: '重试条件', retryIntervalMs: '重试间隔（毫秒）',
  retryNonIdempotent: '允许非幂等重试', retryOnTimeout: '超时重试', retryOnConnectionError: '连接异常重试',
  retryMaxIntervalMs: '最大间隔（毫秒）', retryStatusCodes: '重试状态码', circuitBreakerEnabled: '启用熔断',
  circuitFailureRate: '熔断失败率（%）', circuitMinCalls: '最小调用数', circuitWindowSize: '统计窗口',
  circuitOpenSeconds: '熔断时间（秒）', circuitHalfOpenCalls: '半开试探次数', maxConnections: '最大连接数',
  maxConnectionsPerRoute: '单路由连接数', connectionRequestTimeoutMs: '连接池等待（毫秒）', connectTimeoutMs: '连接超时（毫秒）',
  readTimeoutMs: '读取超时（毫秒）', idleConnectionTimeoutSeconds: '空闲连接超时（秒）', connectionTtlSeconds: '连接有效期（秒）',
  qpsLimit: '每秒请求上限', burstCapacity: '突发容量', maxConcurrent: '最大并发', concurrentWaitTimeoutMs: '并发等待（毫秒）',
  asyncTimeoutMs: '异步总预算（毫秒）', asyncResultMode: '异步结果方式', asyncPollConfig: '轮询配置',
  asyncCallbackConfig: '回调配置', asyncCallbackUrl: '回调地址', asyncResultPath: '异步结果路径',
  payloadCaptureConfig: '报文留存策略', nullPolicy: '空值处理', testSampleParams: '样例参数', requestSample: '请求样例',
  responseSample: '响应样例', samples: '具名样例', exceptionBranches: '异常分支', billingBranches: '计费分支',
  retryBranches: '重试分支', responseBranches: '响应分支', requestBranches: '请求分支', steps: '步骤',
  when: '执行条件', condition: '匹配条件', successConditionTree: '成功条件', exceptionConditionTree: '异常条件',
  retryConditionTree: '重试条件', version: '链路版本', poll: '轮询策略', callback: '回调设置',
  outputPath: '输出路径', sample: '响应样例', bill: '计费', mode: '组装方式', value: '取值', required: '必填',
  until: '轮询完成条件', failure: '轮询失败条件', maxAttempts: '最多尝试次数', intervalMs: '间隔（毫秒）',
  failureMode: '失败处理', statusPath: '状态路径', successValue: '成功值', failureValue: '失败值',
  providerIdempotency: '供应商支持幂等请求', flagPath: '收费标志字段', stepId: '步骤 ID', url: '地址',
  requestFields: '请求字段', outputFields: '输出字段', failureCondition: '失败条件',
  signatureHeader: '签名请求头', authApiConfigId: '鉴权 API ID', apiConfigId: '关联 API ID',
  backoffMultiplier: '轮询退避倍数', maxIntervalMs: '最大轮询间隔（毫秒）', retryBackoffMultiplier: '重试退避倍数',
  defaultValue: '默认值', validationRuleIds: '校验规则 ID', overridable: '允许覆盖', path: '目标路径', location: '写入位置',
}
const categories = {
  requestBranches: 'requestRules', responseBranches: 'response', exceptionBranches: 'exceptions',
  retryBranches: 'retryRules', billingBranches: 'billing', steps: 'steps',
}
const toggles = new Set(['retryNonIdempotent', 'retryOnTimeout', 'retryOnConnectionError', 'tokenLogEnabled',
  'tokenRefreshOnUnauthorized', 'circuitBreakerEnabled', 'responseCacheRedisEnabled'])
const authModes = { INHERIT: '继承数据源', API: '继承接口', NONE: '无鉴权', TOKEN_API: 'Token 接口',
  OAUTH2: 'OAuth2', API_KEY: 'API Key', BEARER: 'Bearer', BASIC: 'Basic', CUSTOM: '自定义' }
const options = {
  authType: authModes, authMode: authModes, requestMode: { SYNC: '同步调用', ASYNC: '异步调用' },
  tokenPlacement: { HEADER: '写入请求头', SCRIPT_ONLY: '仅供请求脚本使用' },
  asyncResultMode: { POLL: '轮询', CALLBACK: '回调' }, type: { HTTP: 'HTTP 请求', CALLBACK: '等待回调' },
  mode: { FIELDS: '按字段组装', VALUE: '整体取值', QUERY: '查询计费', HIT: '查得计费', STEP_RESPONSE: '按步骤响应计费' },
  failureMode: { CONTINUE: '继续等待', TERMINATE: '结束本次调用' },
  exceptionStrategy: { FAIL_FAST: '快速失败', RETRY: '异常重试', WAIT: '异常等待', BREAK: '结束规则',
    SKIP: '跳过并继续', RETURN_DEFAULT: '返回默认值', IGNORE: '忽略异常', USE_CACHE: '使用缓存' },
  nullPolicy: { OMIT: '忽略空值', FAIL: '遇空报错', DEFAULT: '继承默认策略', EMPTY: '发送空字符串' },
}
const label = key => Object.hasOwn(labels, key) ? labels[key] : resourceFieldLabel(key)
const plain = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const ignored = new Set(['id', 'createTime', 'createBy', 'updateTime', 'updateBy', 'lockVersion', 'currentVersion',
  'businessVersion', 'publishedVersion', 'billingSuppressed', 'executionCallId'])
const protectedKeys = new Set(['authConfig', 'authApiConfig', 'headerConfig', 'asyncCallbackConfig', 'signatureSecret'])
const conditionKeys = new Set(['condition', 'when', 'successCondition', 'exceptionCondition', 'retryCondition',
  'tokenFailureCondition', 'successConditionTree', 'exceptionConditionTree', 'retryConditionTree', 'failureCondition', 'until', 'failure'])
const scripts = { requestScript: 'request', responseScript: 'response', tokenResponseScript: 'tokenResponse' }

export function externalText(key, value) {
  if (toggles.has(key) && [0, 1].includes(value)) return value ? '是' : '否'
  if (typeof value === 'string' && Object.hasOwn(options, key) && Object.hasOwn(options[key], value)) return options[key][value]
  if (value && typeof value === 'object') return JSON.stringify(value, null, 2)
  return previewText(key, value)
}

export function decodeObject(value) {
  if (typeof value !== 'string' || !/^\s*[[{]/.test(value)) return value
  try { return parseMetadataResponse(value) } catch { return value }
}

const sensitive = key => typeof key === 'string' && (protectedKeys.has(key) || key === '__apiAuthIdentity' ||
  /(?:^|[.\s/_-])(?:authorization|cookies?|set-cookie|access[_-]?token|refresh[_-]?token|token|password|passphrase|api[_-]?key|secret|client[_-]?secret|signature|private[_-]?key)$/i.test(key))
export function maskExternal(value) {
  if (isExactNumber(value)) return value
  if (Array.isArray(value)) return value.map(maskExternal)
  if (!plain(value)) return value
  return Object.fromEntries(Object.entries(value).map(([key, child]) => [key,
    sensitive(key) || (['value', 'defaultValue'].includes(key) && (value.sensitive === true || sensitive(value.path)))
      ? '••••••' : maskExternal(child)]))
}

export function publicUrl(value) {
  if (typeof value !== 'string') return value
  return value.replace(/(\/\/)[^/?#\s]*@/, '$1••••••@').replace(/([?&])([^&=#]+)=([^&#]*)/g, (part, prefix, key) => {
    let name
    try { name = decodeURIComponent(key) } catch { return prefix + key + '=••••••' }
    return sensitive(name) || /key|secret|token|sign|password|credential|auth/i.test(name) ? prefix + key + '=••••••' : part
  })
}
// 编辑预览只保留业务字段和公开协议，凭据与未脱敏原文不进入抽屉状态。
export function externalFormSnapshot(form) {
  const safe = maskExternal({ ...form, executionConfig: decodeObject(form.executionConfig) })
  for (const key of ['baseUrl','endpointUrl','asyncCallbackUrl']) {
    if (safe[key]) safe[key] = publicUrl(safe[key])
  }
  const flags = { ...form._secretConfigured }
  for (const key of protectedKeys) {
    delete safe[key]
    const raw = decodeObject(form[key])
    if (!raw || plain(raw) && !Object.keys(raw).length) continue
    flags['/' + key] = true
    if (plain(raw) && ['authConfig', 'authApiConfig'].includes(key)) {
      const protocol = {}
      for (const field of ['method','contentType','tokenPath','expiresInPath','tokenPlacement','tokenHeaderName','location','name']) {
        if (typeof raw[field] === 'string') protocol[field] = raw[field]
      }
      if (typeof raw.tokenUrl === 'string') protocol.tokenUrl = publicUrl(raw.tokenUrl)
      safe[key] = protocol
    }
  }
  if (Object.keys(flags).length) safe._secretConfigured = flags
  return safe
}

function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical)
  if (plain(value)) return Object.fromEntries(Object.keys(value).sort().map(k => [k, canonical(value[k])]))
  return value
}
const signature = value => JSON.stringify(canonical(value))

// 对应 ExternalApiInvokeService.buildResponseCacheKey。只展示组成路径，不读取请求值或生成摘要。
function cacheKeyPreview(raw) {
  if (raw == null || (typeof raw === 'string' && !raw.trim())) return { mode: 'all' }
  const components = decodeObject(raw)?.components
  if (!Array.isArray(components) || !components.length) return { mode: 'invalid' }
  const paths = components.map(item => {
    const candidates = plain(item) ? [item.path, item.sourcePath] : [item]
    return candidates.find(path => typeof path === 'string' && path.trim())?.trim()
  })
  if (paths.some(path => !path)) return { mode: 'invalid', position: paths.indexOf(undefined) + 1 }
  return { mode: 'fields', paths }
}

// 与通用版本区段约定一致。业务字段、分支和步骤只按所属层级与保存的 ID 配对。
export function compareExternalRows(left = [], right = []) {
  const a = new Map(left.map(r => [r.key, r]))
  const b = new Map(right.map(r => [r.key, r]))
  return [...new Set([...b.keys(), ...a.keys()])].map(key => {
    const l = a.get(key), r = b.get(key)
    return { key, left: l, right: r, status: !l ? 'added' : !r ? 'removed' : l.signature === r.signature ? 'same' : 'changed' }
  })
}

// 单版由接口摘要和分支标题承担已有信息。比较仍使用完整的两份快照。
export function simpleApiSections(rows) {
  const sections = rows.map(simpleApiSection).filter(Boolean)
  const settings = sections.find(row => row.key === 'executionConfig' && !row.right.externalRows.length)
  if (!settings) return sections
  const steps = sections.find(row => row.key === 'steps')
  if (steps) {
    steps.hint = settings.hint
    return sections.filter(row => row !== settings)
  }
  const original = rows.find(row => row.key === 'executionConfig')
  settings.right = { ...original.right, title: '请求设置' }
  settings.hint = ''
  return sections
}

function simpleApiSection(row) {
  if (row.key === 'steps') return { ...row }
  const hints = []
  const entries = row.right.externalRows.filter(item => {
    if (row.key === 'connection' && ['apiName','apiCode','datasourceId','datasourceName','datasourceCode','requestMode',
      'requestMethod','endpointUrl','contentType','status'].includes(item.field)) return false
    if (row.key === 'authentication' && ['authMode','tokenRefreshAheadSeconds'].includes(item.field)) return false
    if (item.context && ['sortOrder', 'name'].includes(item.field)) return false
    if (['samples','sample','requestSample','responseSample'].includes(item.field) && Array.isArray(item.value) && !item.value.length) return false
    if ((item.value == null || item.value === '') && !['value','defaultValue'].includes(item.field)
      && !(item.field === 'fallbackValue' && row.right.externalRows.some(field => field.value === 'RETURN_DEFAULT'))) return false
    if (!item.context && row.key === 'executionConfig' && ['version','nullPolicy'].includes(item.field)) {
      hints.push(item.field === 'version' ? '链路 V' + item.value : externalText(item.field, item.value))
      return false
    }
    return true
  })
  if (!entries.length && !hints.length) return null
  return { ...row, hint: hints.join(' · '), right: { ...row.right, externalRows: entries } }
}

export function buildExternalPreview(snapshot, type) {
  let value
  try { value = parseMetadataResponse(snapshot) } catch { return { sections: [], warning: '版本快照格式异常，无法生成业务预览。' } }
  if (!plain(value)) return { sections: [], warning: '版本快照格式异常，无法生成业务预览。' }
  if (!Object.keys(value).length) return { sections: [], warning: '' }
  const groups = new Map()
  const warnings = new Set()
  const secretFlags = value._secretConfigured || {}
  const taken = new Set([...ignored, '_secretConfigured', 'executionConfig'])
  const add = (area, path, name, key, raw, context = '', kind = '') => {
    if (!groups.has(area)) groups.set(area, [])
    let data = raw
    if (/Url$/.test(key) || key === 'url') data = publicUrl(raw)
    const script = Object.hasOwn(scripts, key) && typeof raw === 'string'
    if (conditionKeys.has(key) || /Config$|Mapping$|Condition$|Sample$/.test(key)
      || ['bodyTemplate','sample','fallbackValue','testSampleParams'].includes(key)) data = decodeObject(data)
    if (sensitive(key)) data = '••••••'
    else data = maskExternal(data)
    const row = { key: JSON.stringify(path), path, label: name, field: key, context, value: data,
      kind: kind || (script ? 'script' : conditionKeys.has(key) && plain(data) ? 'condition' : 'value'),
      stage: script ? scripts[key] : undefined }
    row.signature = signature([data, name])
    groups.get(area).push(row)
  }
  for (const [area, keys] of Object.entries(fields)) {
    for (const key of keys.split(' ')) {
      taken.add(key)
      if (key === 'cacheKeyConfig' && type === 'EXTERNAL_API') {
        if (!Object.hasOwn(value, key) && value.responseCacheSeconds == null) continue
        const cacheKey = cacheKeyPreview(value[key])
        if (cacheKey.mode === 'invalid') warnings.add('无法确定响应缓存键，请核对原始配置。')
        add(area, [key], label(key), key, cacheKey, '', 'cacheKey')
        continue
      }
      if (!Object.hasOwn(value, key)) continue
      add(area, [key], key === 'unitPrice' && type === 'EXTERNAL_API' ? '单价（元/次）' : label(key), key, value[key])
    }
  }
  const spec = decodeObject(value.executionConfig)
  const billing = type === 'EXTERNAL_API' ? apiBillingPreview(value, spec) : null
  if (type === 'EXTERNAL_API') {
    taken.add('billingCondition')
    if (billing) {
      add('billing', ['billingCondition','mode'], '计费方式', 'billingBasis', billing.basis, '', 'billing')
      if (billing.condition) add('billing', ['billingCondition','condition'], '查得条件', 'condition', billing.condition)
      if (billing.basis === 'STEP_RESPONSE') {
        add('billing', ['billingCondition','stepId'], '计费步骤', 'stepId', billing.step)
        add('billing', ['billingCondition','flagPath'], '收费条件', 'condition', billing.flag)
      }
      if (billing.basis === 'INVALID') warnings.add('计费条件无法识别，请核对原始配置。')
    }
  }
  for (const key of protectedKeys) {
    taken.add(key)
    const config = decodeObject(value[key])
    if (!Object.hasOwn(value, key) && !Object.hasOwn(secretFlags, '/' + key)) continue
    const state = secretFlags['/' + key]
    const configured = state === true ? '已配置（值受保护）' : state === false ? '未配置'
      : value[key] == null || value[key] === '' ? '未配置' : '已隐藏（仅显示公开配置）'
    add('authentication', ['credential',key], label(key), 'credentialState', configured)
    // 治理版本通常仅保留状态。旧快照如提供了公开的令牌路径，只取白名单内的字段。
    if (plain(config) && ['authConfig','authApiConfig'].includes(key) && (value.authMode || value.authType) === 'API_KEY') {
      if (config.name) add('authentication', [key,'name'], 'Key 名称', 'name', config.name)
      if (config.location) add('authentication', [key,'location'], '放置位置', 'location', config.location === 'QUERY' ? 'Query 参数' : '请求头')
    }
    if (plain(config) && ['authConfig','authApiConfig'].includes(key) && ['TOKEN_API','OAUTH2'].includes(value.authMode || value.authType)) {
      for (const k of ['tokenUrl','method','contentType','tokenPath','expiresInPath','tokenPlacement','tokenHeaderName','tokenResponseScript']) {
        if (Object.hasOwn(config, k)) add('authentication', [key,k], label(k), k, config[k], '令牌请求')
      }
    }
  }
  for (const [path, state] of Object.entries(secretFlags)) {
    if (protectedKeys.has(path.slice(1))) continue
    const stepSecret = path.match(/^\/executionConfig\/steps\/(\d+)\/(authApiConfig|callback\/signatureSecret)$/)
    if (stepSecret && spec?.steps?.[Number(stepSecret[1])]?.id) continue
    add('authentication', ['secret',path], path, 'credentialState', state ? '已配置（值受保护）' : '未配置')
  }
  for (const [key, raw] of Object.entries(value)) {
    if (!taken.has(key)) add('other', [key], label(key), key, raw)
  }

  function forItems(items, path, visit) {
    const ids = new Set()
    for (const [index, item] of items.entries()) {
      const id = item?.id == null ? '' : String(item.id)
      if (!id || ids.has(id) || !plain(item)) {
        warnings.add('有字段或步骤缺失唯一 ID，无法逐项对齐，已保留对应配置。')
        add('other', [...path, 'unpaired',index], label(path.at(-1)) + ' · 第 ' + (index + 1) + ' 项', 'unpaired', item)
        continue
      }
      ids.add(id)
      visit(item, [...path, id], index)
    }
  }

  function visitExecution(data, parent = [], within = '', scope = '') {
    // 同一分支内优先显示条件和字段，样例靠后。分支及映射数组保留真实顺序。
    const rank = key => ['sample','responseSample','requestSample','samples','poll','callback'].includes(key) ? 3
      : ['requestFields','outputFields','responseBranches','requestBranches','steps'].includes(key) ? 2
        : ['when','condition','name','type'].includes(key) ? 0 : 1
    for (const [key, raw] of Object.entries(data).sort(([a],[b]) => rank(a) - rank(b))) {
      if (key === 'id' && parent.length) continue
      const category = parent.at(-2)
      // 编辑器对多类分支共用初始结构，忽略其它类型预填的占位项。
      if (category?.endsWith('Branches')) {
        if (key.startsWith('retry') && category !== 'retryBranches') continue
        if (key === 'bill' && category !== 'billingBranches') continue
        if (['mode','outputPath','outputFields'].includes(key) && category !== 'responseBranches') continue
        if (key === 'value' && category !== 'exceptionBranches' && !(category === 'responseBranches' && data.mode === 'VALUE')) continue
        if (key === 'requestFields' && category !== 'requestBranches') continue
        if (data.mode === 'VALUE' && key === 'outputFields' || data.mode === 'FIELDS' && key === 'outputPath') continue
      }
      if (category === 'steps' && data.type === 'HTTP' && key === 'callback') continue
      if (key === 'billingBranches' && billing?.basis === 'STEP_RESPONSE') continue
      const path = [...parent, key]
      if (['poll', 'callback'].includes(key) && plain(raw) && Object.keys(raw).length) {
        visitExecution(raw, path, [within, label(key)].filter(Boolean).join(' / '), scope || 'steps')
      } else if (['requestFields', 'outputFields'].includes(key) && Array.isArray(raw)) {
        const output = key === 'outputFields'
        forItems(raw, path, (field, id) => {
          const name = [output ? '输出' : field.location, field.path].filter(Boolean).join(' · ')
          add(scope || (output ? 'response' : 'executionConfig'), id, name, key, field, within, 'mapping')
        })
      } else if (Object.hasOwn(categories, key) && Array.isArray(raw)) {
        forItems(raw, path, (item, id, index) => {
          const area = scope || categories[key]
          const name = label(key) + ' ' + (index + 1)
          const context = [within, name, item.name || item.id].filter(Boolean).join(' / ')
          add(area, [...id,'@order'], label(key) + '顺序', 'sortOrder', index + 1, context)
          if (key !== 'steps' && !Object.hasOwn(item, 'condition')) {
            add(area, [...id, 'condition'], '匹配条件', 'condition', '无条件匹配')
          }
          visitExecution(item, id, context, area)
          if (key === 'steps') {
            const field = item.type === 'CALLBACK' ? 'callback/signatureSecret' : 'authApiConfig'
            const configured = secretFlags['/executionConfig/steps/' + index + '/' + field]
            if (configured != null) {
              add(area, [...id, '@credential'], label(field.split('/').at(-1)), 'credentialState',
                configured ? '已配置（值受保护）' : '未配置', context)
            }
          }
          if (key === 'billingBranches' && !Object.hasOwn(item, 'bill')) {
            add(area, [...id,'bill'], '计费结果', 'bill', '不计费')
          }
        })
      } else {
        const area = scope || (['samples','requestSample','responseSample'].includes(key) ? 'samples' : 'executionConfig')
        if (key === 'bill') add(area, path, '计费结果', key, [true,1,'true','1'].includes(raw) ? '计费' : '不计费', within)
        else if (key === 'condition' && !hasCondition(raw) && (raw == null || Array.isArray(raw.children) && !raw.children.length)) {
          add(area, path, '匹配条件', key, '无条件匹配', within)
        } else {
          const caption = key === 'value' && category === 'exceptionBranches' ? '异常兜底值'
            : key === 'value' && category === 'responseBranches' ? '整体取值' : label(key)
          add(area, path, caption, key, raw, within)
        }
      }
    }
  }

  if (plain(spec) && spec.version === 2) {
    visitExecution(spec)
  } else if (value.executionConfig != null && value.executionConfig !== '') {
    if (!plain(spec)) warnings.add('执行策略无法解析，无法确认字段与分支差异。')
    else {
      // 旧版自由结构不强制转换成 V2，继续使用原配置树。
      const legacy = buildResourcePreview({ executionConfig: maskExternal(spec) }, type).sections[0]
      if (legacy) add('executionConfig', ['legacy'], '历史配置', 'legacy', legacy.nodes[0], '', 'legacy')
    }
  }
  if (type === 'EXTERNAL_API') {
    const indexById = list => new Map((Array.isArray(list) ? list : []).filter(item => item?.id != null).map(item => [String(item.id), item]))
    const steps = indexById(spec?.steps)
    const branches = indexById(spec?.retryBranches)
    for (const area of ['retry','retryRules','steps']) {
      if (groups.has(area)) attachBackoff(groups.get(area), value, steps, branches)
    }
  }
  const sectionOrder = type === 'EXTERNAL_API' ? apiPreviewGroups.flatMap(group => group.sections) : Object.keys(areas)
  const sections = sectionOrder.flatMap(key => {
    const title = key === 'executionConfig' && spec?.version === 2 ? '请求字段' : areas[key]
    const rows = groups.get(key)
    if (!rows?.length) return []
    if (key === 'billing') rows.sort((a,b) => Number(b.kind === 'billing') - Number(a.kind === 'billing'))
    const note = key !== 'response' || rows.some(row => row.path[0] === 'responseBranches') ? branchNote(key, value.exceptionStrategy) : ''
    return [{ key, title, note, externalRows: rows, signature: signature(rows.map(r => [r.key,r.signature]).sort()) }]
  })
  return { sections, warning: [...warnings].join(' '),
    protected: Object.keys(secretFlags).length > 0 || [...protectedKeys].some(key => value[key] != null && value[key] !== ''),
    identity: {
      code: type === 'EXTERNAL_API' ? value.apiCode : value.datasourceCode,
      name: type === 'EXTERNAL_API' ? value.apiName : value.datasourceName,
      method: value.requestMethod || value.protocol, url: publicUrl(value.endpointUrl || value.baseUrl),
      auth: externalText(value.authMode != null ? 'authMode' : 'authType', value.authMode ?? value.authType),
      datasourceId: value.datasourceId, datasourceName: value.datasourceName, datasourceCode: value.datasourceCode,
      requestMode: value.requestMode, contentType: value.contentType, status: value.status,
      billingMode: billing?.basis, unitPrice: value.unitPrice,
      billingStep: billing?.basis === 'STEP_RESPONSE' ? decodeObject(value.billingCondition).stepId : undefined,
      billingFlagPath: billing?.flag?.path,
      authMode: type === 'EXTERNAL_API' ? value.authMode || 'INHERIT' : value.authType,
      tokenCacheSeconds: value.tokenCacheSeconds, tokenRefreshAheadSeconds: value.tokenRefreshAheadSeconds,
    },
  }
}
