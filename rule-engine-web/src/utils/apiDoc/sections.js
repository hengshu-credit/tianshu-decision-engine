import { PLATFORM_CODES, PLATFORM_RESPONSE_CODES } from '../platformResponse'
import { escapeAttribute, escapeHtml } from './escape'
import { buildExampleBody } from './model'
import { EXAMPLE_CREDENTIALS, generateCodeSamples } from './codeSamples'
import { renderFieldTable, renderRequiredCell } from './fieldTree'
import { executionFailures, executionStates, experimentParameters, experimentPath, healthEndpoint, recoveryMode, runtimeOperations, tokenEndpoint, tokenExample } from './runtimeContract'
import { responseCodes } from './responseCodes'

function prettyJson(value) {
  if (typeof value === 'string') {
    try {
      return JSON.stringify(JSON.parse(value), null, 2)
    } catch (e) {
      return value
    }
  }
  return JSON.stringify(value, null, 2)
}

function authLabel(type) {
  return {
    LEGACY_TOKEN: '项目兼容令牌',
    BASIC: '账号密码（Basic）',
    API_KEY: 'API Key',
    HMAC_SHA256: 'HMAC-SHA256',
    BEARER_TOKEN: '临时 Bearer Token'
  }[type] || type || '鉴权'
}

function duration(seconds) {
  const value = Number(seconds)
  if (!Number.isFinite(value)) return '以项目配置为准'
  if (value % 3600 === 0) return `${value / 3600} 小时（${value} 秒）`
  if (value % 60 === 0) return `${value / 60} 分钟（${value} 秒）`
  return `${value} 秒`
}

function authInstructions(auth) {
  const type = auth.authType
  if (type === 'LEGACY_TOKEN') {
    return `<p>在业务请求头中传递项目兼容令牌：</p><pre><code>X-Rule-Token: ${escapeHtml(EXAMPLE_CREDENTIALS.LEGACY_TOKEN)}</code></pre>`
  }
  if (type === 'BASIC') {
    return `<p>使用 HTTP Basic 传递账号密码，可直接调用业务接口，也可调用 <code>POST /api/rule/auth/token</code> 换取临时 Token：</p><pre><code>Authorization: Basic BASE64(${escapeHtml(EXAMPLE_CREDENTIALS.BASIC_USERNAME)}:${escapeHtml(EXAMPLE_CREDENTIALS.BASIC_PASSWORD)})</code></pre><p>换取后使用：</p><pre><code>Authorization: Bearer ${escapeHtml(EXAMPLE_CREDENTIALS.BEARER_TOKEN)}</code></pre>`
  }
  if (type === 'API_KEY') {
    const name = auth.parameterName || 'X-Rule-Api-Key'
    const transfer = auth.placement === 'QUERY'
      ? `${escapeHtml(name)}=${escapeHtml(EXAMPLE_CREDENTIALS.API_KEY)}`
      : `${escapeHtml(name)}: ${escapeHtml(EXAMPLE_CREDENTIALS.API_KEY)}`
    return `<p>在已配置的 ${auth.placement === 'QUERY' ? 'Query 参数' : '请求头'}中传递：</p><pre><code>${transfer}</code></pre>`
  }
  if (type === 'HMAC_SHA256') {
    return `<p>请求必须同时传递 Access Key、Unix 秒级时间戳、随机 Nonce 和十六进制小写签名：</p><pre><code>X-Rule-Access-Key: ${escapeHtml(EXAMPLE_CREDENTIALS.ACCESS_KEY)}
X-Rule-Timestamp: &lt;UNIX_SECONDS&gt;
X-Rule-Nonce: &lt;UNIQUE_NONCE&gt;
X-Rule-Signature: &lt;LOWERCASE_HEX_HMAC&gt;</code></pre><p>使用 <code>${escapeHtml(EXAMPLE_CREDENTIALS.HMAC_SECRET)}</code> 对以下规范串按 UTF-8 执行 HMAC-SHA256：</p><pre><code>METHOD
REQUEST_URI
RAW_QUERY
SHA256_HEX(BODY)
TIMESTAMP
NONCE</code></pre><p>RAW_QUERY 必须使用请求实际发送的原始查询串；BODY 哈希必须基于实际发送的 UTF-8 字节。</p>`
  }
  return `<p>使用 Bearer Token：</p><pre><code>Authorization: Bearer ${escapeHtml(EXAMPLE_CREDENTIALS.BEARER_TOKEN)}</code></pre>`
}

function renderAuthTabs(authentications, prefix) {
  const tabs = authentications.map((auth, index) => `<button class="tab${index === 0 ? ' active' : ''}" type="button" data-tab-target="${prefix}-${index}">${escapeHtml(auth.authName || authLabel(auth.authType))}</button>`).join('')
  const panels = authentications.map((auth, index) => `<div id="${prefix}-${index}" class="tab-panel${index === 0 ? ' active' : ''}">
    <h3>${escapeHtml(authLabel(auth.authType))}</h3>
    ${authInstructions(auth)}
    <p class="muted">临时 Token 有效期：${escapeHtml(duration(auth.tokenTtlSeconds))}；冗余有效时间：${escapeHtml(duration(auth.tokenGraceSeconds))}。</p>
  </div>`).join('')
  return `<div class="tabs" data-tabs="${prefix}">${tabs}</div>${panels}`
}

export function renderAuthentication(doc) {
  const authentications = Array.isArray(doc && doc.authentications) ? doc.authentications : []
  const content = authentications.length
    ? renderAuthTabs(authentications, 'auth')
    : '<div class="empty">当前项目未启用可导出的鉴权方式，请联系平台管理员获取接入方式。</div>'
  return `<section id="authentication" hidden>
    <h2>认证鉴权</h2>
    <p>选择项目已启用的鉴权方式，按下方示例配置请求。</p>
    <div class="notice">文档中的凭据仅为示例。请使用平台单独提供的账号、密码、Token 或密钥。</div>
    ${content}
    <p><a href="#issueProjectToken">查看认证鉴权接口并换取临时令牌</a></p>
  </section>`
}

export function renderResponseContract(mapping) {
  const rows = PLATFORM_RESPONSE_CODES.map(item => {
    const override = mapping?.enabled ? mapping.mappings?.[item.code] : null
    return '<tr><td><code>' + escapeHtml(override?.code || item.code) + '</code></td><td>' + escapeHtml(override?.message || item.message) + '</td><td>' + item.httpStatus + '</td></tr>'
  }).join('')
  return '<section id="response-contract" hidden><h2>通用响应约定与码表</h2>' +
    '<p class="lead">通过 success 判断接口是否成功；code 与 message 按导出时的系统映射配置返回，多个系统码可以共用一个对外 code。未配置映射时，成功码为字符串 000000。detail 是本次请求的具体原因，HTTP 状态码保留标准语义。业务通过、拒绝或复核由 data 中的业务字段决定。</p>' +
    '<p>执行结果通过 traceId 关联，revisionId 和 artifactDigest 标识实际制品。等待外数或结果未知时先查询状态，避免重复执行。日/月限额编码为预留。</p>' +
    '<div class="table-wrap"><table><thead><tr><th>平台结果码</th><th>固定描述</th><th>HTTP 状态</th></tr></thead><tbody>' + rows + '</tbody></table></div></section>'
}

function platformScenarios(rule) {
  const request = prettyJson(rule.exampleBody || { clientAppName: 'api-doc-example', params: buildExampleBody(rule.requestFields || []).params || {} })
  return [{
    kind: 'PLATFORM',
    title: '200 / 执行成功',
    requestJson: request,
    responseJson: prettyJson({ code: PLATFORM_CODES.SUCCESS.code, message: PLATFORM_CODES.SUCCESS.message, data: { traceId: 'trace-example', revisionId: 12, artifactDigest: 'sha256-example', result: buildExampleBody(rule.responseFields || []).data?.result || {}, traces: [], success: true, errorMessage: null, executeTimeMs: 12 } })
  }, {
    kind: 'PLATFORM',
    title: '422 / 规则执行失败',
    requestJson: request,
    responseJson: prettyJson({ code: PLATFORM_CODES.RESULT_ERROR.code, message: PLATFORM_CODES.RESULT_ERROR.message, detail: '规则执行失败示例', data: { traceId: 'trace-example', result: null, traces: [], success: false, errorMessage: '规则执行失败示例', executeTimeMs: 8 } })
  }, {
    kind: 'PLATFORM',
    title: '401 / 鉴权失败',
    requestJson: request,
    responseJson: prettyJson({ code: PLATFORM_CODES.TOKEN_INVALID.code, message: PLATFORM_CODES.TOKEN_INVALID.message, data: null })
  }, {
    kind: 'PLATFORM',
    title: '404 / 规则不存在',
    requestJson: request,
    responseJson: prettyJson({ code: PLATFORM_CODES.RULE_NOT_FOUND.code, message: PLATFORM_CODES.RULE_NOT_FOUND.message, data: null })
  }]
}

export function buildEndpointScenarios(rule) {
  const currentRule = rule || {}
  const business = (Array.isArray(currentRule.scenarios) ? currentRule.scenarios : []).map(item => {
    const titleParts = [item.outerCode == null ? 200 : item.outerCode, item.scenarioName]
    if (item.businessCode) titleParts.push(item.businessCode)
    return {
      kind: 'BUSINESS',
      title: titleParts.join(' / '),
      description: item.description || '',
      requestJson: item.requestJson,
      responseJson: item.responseJson,
      businessCodePath: item.businessCodePath || ''
    }
  })
  const generated = platformScenarios(currentRule).map(item => {
    const body = JSON.parse(item.responseJson)
    const standardCode = body.code
    const override = currentRule.codeMapping?.enabled ? currentRule.codeMapping.mappings?.[standardCode] : null
    body.success = standardCode === PLATFORM_CODES.SUCCESS.code
    if (override) { body.code = override.code || body.code; body.message = override.message || body.message }
    return { ...item, responseJson: prettyJson(body) }
  })
  return [...generated, ...failureScenarios(executionFailures(currentRule.codeMapping), generated[0].requestJson), ...business]
}

function failureScenarios(examples, requestJson) {
  return Object.values(examples).map(({ summary, description, value }) => ({
    kind: 'RECOVERY', title: '504 / ' + summary, description, requestJson, responseJson: prettyJson(value)
  }))
}

export const guideIcon = '<svg class="guide-icon" aria-hidden="true" viewBox="0 0 24 24"><path d="M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14"/></svg>'

function renderEndpointHeading(kind, title) {
  return `<div class="endpoint-intro"><span>${escapeHtml(kind)}</span>
    <a href="#overview">${guideIcon}查看接入说明</a>
  </div><h2>${escapeHtml(title)}</h2>`
}

function renderEndpointBar(method, path, entry) {
  return `<div class="endpoint-head"><span class="method${method === 'GET' ? ' get' : ''}">${escapeHtml(method)}</span><code class="path">${escapeHtml(path)}</code>
    <button type="button" class="button primary runner-toggle" aria-controls="online-runner" data-debug-entry="${escapeAttribute(entry)}">调试</button>
  </div>`
}

export function renderProjectEndpoints(doc) {
  const base = doc.authentications.filter(auth => auth.authType !== 'BEARER_TOKEN')
  const success = responseCodes(doc.codeMapping).find(row => row.systemCode === PLATFORM_CODES.SUCCESS.code)
  const example = { success: true, code: success.code, message: success.message, data: tokenExample(doc) }
  return `<section id="${tokenEndpoint.id}" class="panel endpoint-panel" data-endpoint-value="${tokenEndpoint.id}">
    ${renderEndpointHeading('项目接入 / 临时令牌', tokenEndpoint.title)}
    ${renderEndpointBar(tokenEndpoint.method, tokenEndpoint.path, tokenEndpoint.id)}
    <p class="lead">使用一种已启用的项目基础凭据换取临时令牌。请求体留空，不能使用临时 Bearer Token 再次换取令牌。</p>
    ${base.length ? renderAuthTabs(base, 'token-auth') : '<div class="notice">当前项目没有可用的基础凭据。请联系管理员配置后重新导出。</div>'}
    <h3>成功响应示例</h3><pre><code>${escapeHtml(prettyJson(example))}</code></pre>
    <p>读取 <code>data.accessToken</code>，后续请求发送 <code>Authorization: Bearer &lt;accessToken&gt;</code>。开放接口还需同一配置的 <code>X-Auth-Code</code>。</p>
    <p>有效期与宽限期以实际响应的 <code>expiresAt</code> 和 <code>graceExpiresAt</code> 为准。令牌仅供业务服务使用，请勿分享含令牌的响应。</p>
    ${base.length ? '<h3>代码示例</h3>' + renderCodeTabs({ ruleCode: tokenEndpoint.id }, base, tokenEndpoint) : ''}
  </section>
  <section id="${healthEndpoint.id}" class="panel endpoint-panel" data-endpoint-value="${healthEndpoint.id}">
    ${renderEndpointHeading('服务状态 / 就绪探针', healthEndpoint.title)}
    ${renderEndpointBar(healthEndpoint.method, healthEndpoint.path, healthEndpoint.id)}
    <p class="lead">检查服务是否已准备好接收请求。检查范围包括应用就绪状态、MySQL、Redis、ONNX 和规则预热。</p>
    <div class="notice">默认部署仅在内网提供此探针。请填写可访问探针的服务地址，浏览器直连还需要目标服务允许跨域。无需项目凭据和请求体。</div>
    <h3>请求示例</h3><pre><code>curl -i http://127.0.0.1:8080${healthEndpoint.path}</code></pre>
    <h3>就绪响应</h3><pre><code>${escapeHtml(prettyJson({ status: 'UP' }))}</code></pre>
    <div class="table-wrap"><table><thead><tr><th>响应</th><th>处理方式</th></tr></thead><tbody>
      <tr><td>HTTP 200 · UP</td><td>服务已就绪，可以调用业务接口。</td></tr>
      <tr><td>HTTP 503</td><td>服务暂未就绪，请检查依赖服务和预热进度。</td></tr>
      <tr><td>网页或 404</td><td>核对内网地址与网关转发路径。</td></tr>
    </tbody></table></div>
  </section>`
}

function renderScenarioTabs(rule, scenarios = buildEndpointScenarios(rule)) {
  const tabs = scenarios.map((item, index) => `<button class="tab${index === 0 ? ' active' : ''}" type="button" data-tab-target="scenario-${escapeAttribute(rule.ruleCode)}-${index}">${escapeHtml(item.title)}</button>`).join('')
  const panels = scenarios.map((item, index) => `<div id="scenario-${escapeAttribute(rule.ruleCode)}-${index}" class="tab-panel${index === 0 ? ' active' : ''}">${item.description ? `<p>${escapeHtml(item.description)}</p>` : ''}${item.businessCodePath ? `<p class="muted">业务 code 路径：<code>${escapeHtml(item.businessCodePath)}</code></p>` : ''}<h3>输入样例</h3><pre><code>${escapeHtml(prettyJson(item.requestJson))}</code></pre><h3>输出样例</h3><pre><code>${escapeHtml(prettyJson(item.responseJson))}</code></pre></div>`).join('')
  return `<h3>请求与响应样例</h3><p class="muted">平台样例用于说明响应结构，不代表实际调用结果；业务样例以项目保存的配置为准。</p><div class="tabs" data-tabs="scenarios-${escapeAttribute(rule.ruleCode)}">${tabs}</div>${panels}`
}

function renderCodeTabs(rule, authentications, endpoint) {
  const auths = authentications.length ? authentications : [{ authName: '兼容令牌示例', authType: 'LEGACY_TOKEN' }]
  return auths.map((auth, authIndex) => {
    const samples = generateCodeSamples(endpoint, auth)
    const entries = Object.entries(samples)
    const sampleId = `${rule.ruleCode}-${endpoint.path.includes('/openapi/') ? 'open' : 'sync'}`
    const labels = { shell: 'Shell', java: 'Java', python: 'Python', javascript: 'JavaScript', go: 'Go' }
    const tabs = entries.map(([language], index) => `<button class="tab${index === 0 ? ' active' : ''}" type="button" data-tab-target="code-${escapeAttribute(sampleId)}-${authIndex}-${language}">${labels[language]}</button>`).join('')
    const panels = entries.map(([language, code], index) => `<div id="code-${escapeAttribute(sampleId)}-${authIndex}-${language}" class="tab-panel${index === 0 ? ' active' : ''}"><pre><code>${escapeHtml(code)}</code></pre></div>`).join('')
    return `<h3>${escapeHtml(auth.authName || authLabel(auth.authType))}</h3><div class="tabs" data-tabs="code-${escapeAttribute(sampleId)}-${authIndex}">${tabs}</div>${panels}`
  }).join('')
}

export function renderRuleEndpoint(rule, authentications, active = false) {
  const path = '/api/rule/sync/execute/' + encodeURIComponent(rule.ruleCode)
  const normalFields = [
    { path: 'clientAppName', type: 'STRING', required: false, label: '调用方应用名', exampleValue: 'api-doc-example' },
    { path: 'traceEnabled', type: 'BOOLEAN', required: false, label: '是否采集表达式追踪，默认 true，false 不关闭服务端基础日志与审计', exampleValue: false },
    { path: 'externalRecoveryMode', type: 'STRING', required: false, label: recoveryMode.description, exampleValue: recoveryMode.default },
    { path: 'params', type: 'OBJECT', required: true, label: '规则入参，无入参时传空对象 {}', exampleValue: {} },
    ...(rule.requestFields || [])
  ]
  const body = prettyJson(rule.exampleBody || { clientAppName: 'api-doc-example', params: buildExampleBody(rule.requestFields || []).params || {} })
  const successMapping = rule.codeMapping?.enabled ? rule.codeMapping.mappings?.[PLATFORM_CODES.SUCCESS.code] : null
  const responseFields = [{ path: 'code', type: 'STRING', required: true, label: '对外结果码，使用 success 判断是否成功', exampleValue: successMapping?.code || PLATFORM_CODES.SUCCESS.code }, { path: 'message', type: 'STRING', required: true, label: '对外结果描述', exampleValue: successMapping?.message || PLATFORM_CODES.SUCCESS.message }, { path: 'success', type: 'BOOLEAN', required: true, label: '接口执行是否成功', exampleValue: true }, { path: 'data.success', type: 'BOOLEAN', required: true, label: '规则执行状态', exampleValue: true }, { path: 'data.revisionId', type: 'INTEGER', required: false, label: '实际执行修订 ID', exampleValue: 12 }, { path: 'data.artifactDigest', type: 'STRING', required: false, label: '实际执行制品摘要', exampleValue: 'sha256-example' }, { path: 'data.errorMessage', type: 'STRING', required: false, label: '规则执行失败原因', exampleValue: null }, ...(rule.responseFields || [])]
  const endpoint = { method: 'POST', path, baseUrl: 'https://api.example.com', body }
  responseFields.splice(3, 0,
    { path: 'detail', type: 'STRING', label: '本次请求的具体原因，成功时可为空', exampleValue: null },
    { path: 'traceId', type: 'STRING', label: '请求追踪标识，用于关联日志', exampleValue: 'trace-example' },
    { path: 'data', type: 'OBJECT', label: '规则执行数据；鉴权或请求失败时可为空' },
    { path: 'data.traceId', type: 'STRING', label: '规则执行追踪标识', exampleValue: 'trace-example' },
    { path: 'data.result', type: 'JSON', label: '由已发布规则决定，可为对象、数组或单值', exampleValue: {} },
    { path: 'data.executeTimeMs', type: 'LONG', label: '规则执行耗时（毫秒）', exampleValue: 12 },
    { path: 'data.resumed', type: 'BOOLEAN', label: '本次是否从断点恢复', exampleValue: false },
    { path: 'data.attemptNo', type: 'INTEGER', label: '执行尝试序号', exampleValue: 1 },
    { path: 'data.reusedCount', type: 'INTEGER', label: '复用的执行步骤数', exampleValue: 0 },
    { path: 'data.reexecutedCount', type: 'INTEGER', label: '重新执行的步骤数', exampleValue: 0 },
    { path: 'data.traces', type: 'ARRAY', label: '表达式追踪明细，由 traceEnabled 控制', exampleValue: [] }
  )
  const schemaNotice = rule.schemaTrust === 'UNVERIFIED'
    ? `<div class="notice warning">字段契约未通过已发布制品校验：${escapeHtml((rule.schemaDiagnostics || []).join('；') || '请重新发布后再使用此文档。')}</div>`
    : ''
  return `<section id="endpoint-${escapeAttribute(rule.ruleCode)}" class="panel endpoint-panel${active ? ' active' : ''}" data-endpoint-id="${escapeAttribute(rule.ruleCode)}" data-endpoint-value="${escapeAttribute(rule.id || rule.ruleCode)}">
    ${renderEndpointHeading('规则接口 / 同步执行', rule.ruleName || rule.ruleCode)}
    ${renderEndpointBar('POST', path, 'sync')}
    <div class="endpoint-meta">${rule.publishedVersion != null ? `<span class="badge">发布版本 ${escapeHtml(rule.publishedVersion)}</span>` : ''}${rule.publishedRevisionId != null ? `<span class="badge">修订 ${escapeHtml(rule.publishedRevisionId)}</span>` : ''}${rule.modelTypeLabel ? `<span class="badge">${escapeHtml(rule.modelTypeLabel)}</span>` : ''}</div>
    <p class="lead">${escapeHtml(rule.description || '执行已发布规则并返回统一平台响应。')}${rule.openApiEnabled ? ` <a href="#open-${encodeURIComponent(rule.ruleCode)}">查看 OpenAPI 契约执行入口</a>` : ''}</p>${schemaNotice}
    <h3>请求头 Header</h3><div class="table-wrap"><table><thead><tr><th>名称</th><th>必填</th><th>说明</th></tr></thead><tbody>
      <tr><td><code>Content-Type</code></td>${renderRequiredCell(true)}<td><code>application/json</code></td></tr>
      <tr><td>鉴权字段</td>${renderRequiredCell(true)}<td>选择一种已启用的<a href="#authentication">认证鉴权</a>方式传递</td></tr>
    </tbody></table></div>
    <p>${escapeHtml(idempotencyDescription(rule))} <a href="#execution-recovery">执行状态与断点恢复</a></p>
    ${renderFieldTable('请求体 Body', normalFields)}
    <h3>参数结构</h3><pre><code>${escapeHtml(body)}</code></pre>
    <h3>响应头 Header</h3><div class="table-wrap"><table><thead><tr><th>名称</th><th>说明</th></tr></thead><tbody><tr><td><code>Content-Type</code></td><td><code>application/json</code></td></tr></tbody></table></div>
    ${renderFieldTable('响应体 Body', responseFields)}
    ${renderScenarioTabs(rule)}
    <h3>代码示例</h3>${renderCodeTabs(rule, authentications || [], endpoint)}${rule.openApiEnabled ? renderOpenApiEndpoint(rule, authentications, responseFields) : ''}
  </section>`
}

function renderOpenApiEndpoint(rule, authentications, responseFields) {
  const path = '/api/rule/openapi/' + encodeURIComponent(rule.ruleCode)
  const fields = rule.openApiRequestFields || []
  const example = buildExampleBody(fields)
  const body = example === undefined ? '' : JSON.stringify(example, null, 2)
  const endpoint = { method: 'POST', path, baseUrl: 'https://api.example.com', body, headers: rule.openApiHeaderFields }
  const headers = (rule.openApiHeaderFields || []).map(item => ({ path: item.name, type: 'STRING', required: item.required, label: item.description, exampleValue: item.example }))
  const contract = rule.openApiContract || {}
  const openFields = [
    ...responseFields.filter(field => ['code', 'message'].includes(field.path)),
    { path: 'success', type: 'BOOLEAN', required: true, label: '平台操作是否成功', exampleValue: true },
    { path: 'detail', type: 'STRING', required: false, label: '本次请求的详细原因' },
    { path: 'traceId', type: 'STRING', required: false, label: '执行追踪标识' },
    { path: 'data', type: 'JSON', required: false, label: '按已发布响应模板生成的业务数据' },
  ]
  return '<div class="open-api-documentation" id="open-' + escapeAttribute(rule.ruleCode) + '">' +
    renderEndpointHeading(rule.ruleName || rule.ruleCode, 'OpenAPI 契约执行入口') +
    renderEndpointBar('POST', path, 'open') +
    '<p class="lead">此入口按已发布契约映射请求和响应，并使用契约配置的幂等策略和错误码。在线调用时，请将执行入口切换为「OpenAPI 契约」。</p>' +
    renderFieldTable('契约请求头 Header', headers) +
    renderFieldTable('Body 映射字段', fields) +
    (example === undefined ? '<p>数组下标较大，请按所列 JSONPath 填写请求体。</p>' : '') +
    '<pre><code>' + escapeHtml(body) + '</code></pre>' +
    renderFieldTable('OpenAPI 响应体', openFields) +
    ['successDataTemplate', 'errorDataTemplate'].filter(key => contract[key] != null).map(key =>
      '<h3>' + (key === 'successDataTemplate' ? '成功' : '异常') + '响应的 data 模板</h3><pre><code>' + escapeHtml(JSON.stringify(contract[key], null, 2)) + '</code></pre>').join('') +
    ((contract.responseMappings || []).length ? '<p>模板中 <code>${response}</code> 的字段为 ' + contract.responseMappings.map(item => '<code>' + escapeHtml(item.targetField) + '</code>').join('、') + '。</p>' : '') +
    ((contract.responseHeaderNames || []).length ? '<p>契约响应头 ' + contract.responseHeaderNames.map(name => '<code>' + escapeHtml(name) + '</code>').join('、') + '。</p>' : '') +
    (example === undefined ? '' : '<h3>OpenAPI 代码示例</h3>' + renderCodeTabs(rule, authentications || [], endpoint)) +
    '</div>'
}

export function idempotencyDescription(rule) {
  const config = rule.openApiContract?.idempotency
  const keys = (config?.components?.length ? config.components : [config?.operand]).map(item => item?.operand || item)
  const fieldNames = keys.filter(item => item?.kind === 'REFERENCE').map(item => item.code || item.value).filter(name => typeof name === 'string' && name.length)
  const keyText = fieldNames.length ? '已发布幂等键引用 ' + fieldNames.join('、') + '。' : ''
  const reuse = config?.enabled ? '幂等已启用。同一业务键与相同参数可在保留期内复用执行，保留期为 ' + (config.ttlSeconds ?? 86400) + ' 秒。' : '当前规则未配置跨请求幂等键，再次提交可创建独立执行。'
  return reuse + (config?.enabled ? keyText : '') + '标准执行默认使用 ORIGINAL_ONLY。'
}

export function renderExperimentEndpoint(experiment, auths, active, responses) {
  const path = experimentPath(experiment.experimentCode)
  const endpoint = { method: 'POST', path, body: JSON.stringify(experiment.exampleBody, null, 2) }
  const fields = Object.entries(experimentParameters).map(([key, schema]) => ({
    path: key, type: schema.type, label: schema.description, exampleValue: experiment.exampleBody[key]
  }))
  const mode = experiment.routingMode === 'CONDITION'
    ? '生产按条件分流。条件执行异常时，' + (experiment.routingErrorPolicy === 'PAUSE' ? '暂停进件，修复后按原实验追踪号恢复。' : '执行配置的兜底组，未指定兜底组时使用冠军组。')
    : '生产分流方式为 ' + (experiment.routingMode || '当前实验配置') + '。'
  return `<section id="experiment-${escapeAttribute(experiment.experimentCode)}" class="panel endpoint-panel${active ? ' active' : ''}" data-endpoint-value="${escapeAttribute(experiment.id)}">
    ${renderEndpointHeading('分流实验 / 执行', experiment.experimentName || experiment.experimentCode)}
    ${renderEndpointBar('POST', path, 'experiment')}
    <p>${escapeHtml(experiment.description)} ${escapeHtml(mode)}</p>
    ${renderFieldTable('请求体 Body', [...fields, { path: 'params', type: 'OBJECT', label: '当前版本的进件字段。各组所需字段可能不同。' }, ...experiment.requestFields])}
    ${experiment.inputFieldsAvailable ? '' : '<div class="notice">实验输入字段快照不可用。请核对实验组绑定的已发布规则版本后重新导出。</div>'}
    <p>每笔新进件请替换示例订单号。同一进件重试保留完整请求，包括 requestTime 与版本。分流取值仅决定分组。</p>
    <h3>读取实验结果</h3><p>用 <code>data.experimentTraceId</code> 跟踪整笔实验。正式决策取 <code>data.productionGroup.result</code>，组内追踪号在 <code>data.productionGroup.traceId</code>。<code>data.testGroups</code> 记录测试组的命中、跳过和执行结果。</p>
    ${renderScenarioTabs({ ruleCode: experiment.id }, [
      { title: '200 / 执行成功', requestJson: endpoint.body, responseJson: prettyJson(responses[200].content['application/json'].example) },
      ...failureScenarios(responses[504].content['application/json'].examples, endpoint.body)
    ])}
    <p><a href="#execution-recovery">执行状态与断点恢复</a></p>
    ${renderCodeTabs({ ruleCode: experiment.id }, auths, endpoint)}</section>`
}

const runtimeResults = {
  getExecutionStatus: [
    ['data.status', 'STRING', '当前执行状态，详见执行与恢复说明'],
    ['data.attemptNo', 'INTEGER', '执行尝试次数'],
    ['data.pollingDisposition', 'STRING', '轮询建议，可为 PENDING、SUCCEEDED、FAILED 或 REVIEW'],
    ['data.intermediate', 'OBJECT', '未完成时可用的步骤和外数调用信息']
  ],
  getExternalCall: [
    ['data.callId', 'STRING', '外数调用号'],
    ['data.requestBody', 'JSON', '留存的请求报文'],
    ['data.responseBody', 'JSON', '留存的响应报文'],
    ['data.originalResponseBody', 'JSON', '原始响应报文，未留存时不可用']
  ],
  execution: [
    ['data.result', 'JSON', '规则最终输出，开放订单按发布契约返回'],
    ['data.experimentTraceId', 'STRING', '分流实验的根追踪号'],
    ['data.productionGroup.result', 'JSON', '分流实验正式决策']
  ]
}

export function renderRuntimeEndpoint(item, auths, operation) {
  const method = item.method.toUpperCase()
  const identifier = operation.parameters.find(param => param.in === 'path')
  const example = operation.responses[200].content['application/json'].example
  const path = item.path.replace('{' + item.idName + '}', identifier.example)
  const results = runtimeResults[item.id] || runtimeResults.execution
  const resume = item.id === 'resumeExecution'
  return `<section id="${item.id}" class="panel endpoint-panel" data-endpoint-value="${item.id}">
    ${renderEndpointHeading('执行与恢复', item.title)}
    ${renderEndpointBar(method, item.path, item.id)}
    <p class="lead">${escapeHtml(item.description)}</p>
    <p>使用原项目的<a href="#authentication">鉴权凭据</a>。将路径中的 <code>{${item.idName}}</code> 替换为实际标识。</p>
    ${renderFieldTable('路径参数', [{ path: item.idName, type: 'STRING', required: true, exampleValue: identifier.example,
      label: item.idName === 'callId' ? '外数调用号' : '原订单根追踪号' }])}
    ${resume ? renderFieldTable('请求体 Body', [
      { path: 'externalRecoveryMode', type: 'STRING', required: false, label: recoveryMode.description, exampleValue: recoveryMode.default },
      { path: 'params', type: 'OBJECT', required: false, label: '原订单的业务参数，已留存时无需补交' }
    ]) + '<pre><code>' + escapeHtml(prettyJson(operation.requestBody.content['application/json'].example)) + '</code></pre>' : '<p>GET 请求不发送 Body。</p>'}
    ${renderFieldTable('响应体 Body', [
      { path: 'success', type: 'BOOLEAN', required: true, label: '本次接口调用是否成功', exampleValue: true },
      { path: 'code', type: 'STRING', required: true, label: '对外结果码', exampleValue: example.code },
      { path: 'message', type: 'STRING', required: true, label: '结果描述', exampleValue: example.message },
      { path: 'traceId', type: 'STRING', label: '请求追踪号', exampleValue: example.traceId },
      ...results.map(([path, type, label]) => ({ path, type, label }))
    ])}
    <h3>成功响应示例</h3><pre><code>${escapeHtml(prettyJson(example))}</code></pre>
    <p><a href="#execution-recovery">查看执行状态与处理建议</a> · <a href="#response-contract">响应码表</a></p>
    <h3>代码示例</h3>${renderCodeTabs({ ruleCode: item.id }, auths, { method, path })}
  </section>`
}

export function renderRecovery(mapping) {
  const rows = responseCodes(mapping)
  const code = systemCode => escapeHtml(rows.find(item => item.systemCode === systemCode)?.code || systemCode)
  const statusRows = Object.entries(executionStates).map(([state, action]) =>
    '<tr><td><code>' + state + '</code></td><td>' + action + '</td></tr>').join('')
  return `<section id="execution-recovery" hidden><h2>执行状态与断点恢复</h2>
    <p>提交后保存根追踪号。规则可从响应的 <code>traceId</code> 或 <code>data.traceId</code> 读取，实验还可从 <code>data.experimentTraceId</code> 读取。开放接口也返回 <code>X-Trace-Id</code>。用同项目凭据查询原订单。</p>
    <div class="table-wrap"><table><thead><tr><th>提交或查询响应</th><th>调用方处理</th></tr></thead><tbody>
      <tr><td>HTTP 202 · ${code('400006')} / ${code('400008')}</td><td>等待外数或最终结果。保留原追踪号，间隔查询执行状态。</td></tr>
      <tr><td>HTTP 409 · ${code('400005')} / ${code('400004')}</td><td>执行中时查询原订单。幂等冲突时核对原键、参数及版本。对外码合并时结合 detail 和可用的 X-Rule-Standard-Code 区分。</td></tr>
      <tr><td>HTTP 429 / 504 或客户端断线</td><td>有追踪号先查状态。限流按 Retry-After（若返回）退避。若没有追踪号，仅在已配置幂等的保留期内用相同键和原请求重试。</td></tr>
    </tbody></table></div>
    ${runtimeOperations.map(item => '<h3><a href="#' + item.id + '">' + escapeHtml(item.title) + '</a></h3><p>' + escapeHtml(item.description) + '</p>').join('')}
    <p>标准规则执行、分流实验和断点恢复在请求体顶层填写 <code>externalRecoveryMode</code>，与 <code>params</code> 同级。${escapeHtml(recoveryMode.description)}</p>
    <div class="table-wrap"><table><thead><tr><th>data.status</th><th>含义与下一步</th></tr></thead><tbody>${statusRows}</tbody></table></div>
  </section>`
}
