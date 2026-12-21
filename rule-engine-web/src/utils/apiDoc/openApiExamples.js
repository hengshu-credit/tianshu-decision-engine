import { responseCodes } from './responseCodes'

export function responseCodeTable(rows) {
  const cell = value => String(value).replace(/\r?\n/g, ' ').replaceAll('|', '\\|').replaceAll('<', '&lt;')
  return [
    '## 响应状态码表',
    '通过 `success` 判断接口是否成功。业务决策请读取 `data`，具体错误原因见 `detail`。健康检查单独返回 `status`。',
    '',
    '| HTTP 状态码 | 对外结果码 | 响应说明 | 标准码 |',
    '| --- | --- | --- | --- |',
    ...rows.map(row => `| ${row.httpStatus} | ${cell(row.code)} | ${cell(row.message)} | ${row.systemCode} |`)
  ].join('\n')
}

// 同一媒体类型的 example 和 examples 互斥。增加业务场景时保留原来的默认示例。
function appendExample(media, key, summary, description, value) {
  if (!media.examples) {
    media.examples = { platform: { summary: '平台示例', value: media.example } }
    delete media.example
  }
  media.examples[key] = { summary, description, value }
}

function scenarioStatus(rows, response, outerCode) {
  // 历史场景把 code 存为整数，会丢掉 000000 的前导零。优先读取原始报文。
  const code = String(response.code ?? outerCode ?? '')
  const direct = rows.filter(row => row.code === code || row.systemCode === code)
  const statuses = new Set(direct.map(row => row.httpStatus))
  if (statuses.size === 1) return direct[0].httpStatus
  if (/^[1-5]\d\d$/.test(code)) return Number(code)
  if (response.success === true || code === '0' || !code) return 200
  return 'default'
}

export function addBusinessExamples(operation, rule) {
  if (!rule.scenarios.length) return
  const rows = responseCodes(rule.codeMapping)
  rule.scenarios.forEach((item, index) => {
    let request, response
    try {
      request = JSON.parse(item.requestJson)
      response = JSON.parse(item.responseJson)
    } catch {
      // 历史非 JSON 样例仍由 HTML 按原文显示。
      return
    }
    if (!response || typeof response !== 'object') return
    const key = 'scenario' + (index + 1)
    const status = scenarioStatus(rows, response, item.outerCode)
    const target = operation.responses[status] ||= {
      description: '项目保存的业务场景', content: { 'application/json': { schema: {}, examples: {} } }
    }
    appendExample(operation.requestBody.content['application/json'], key, item.scenarioName, item.description, request)
    appendExample(target.content['application/json'], key, item.scenarioName, item.description, response)
  })
}

function renderTemplate(template, values) {
  if (Array.isArray(template)) return template.map(value => renderTemplate(value, values))
  if (template && typeof template === 'object') {
    return Object.fromEntries(Object.entries(template).map(([name, value]) => [name, renderTemplate(value, values)]))
  }
  if (typeof template !== 'string') return template
  const exact = /^\$\{([A-Za-z0-9_.-]+)\}$/.exec(template)
  if (exact) return values.get(exact[1]) ?? null
  return template.replace(/\$\{([A-Za-z0-9_.-]+)\}/g, (_, name) => values.get(name) ?? '')
}

// 按开放契约的模板返回 data，避免把同步执行的内部 DTO 当成开放接口示例。
export function contractExample(rule, template, status, sample) {
  const { success, code, message, detail = null } = sample
  const traceId = 'trace-example'
  const values = new Map(Object.entries({
    'status.success': success, 'status.code': code, 'status.message': message,
    'status.detail': detail, 'status.httpStatus': Number(status), traceId
  }))
  if (success) {
    for (const [name, value] of Object.entries(sample.data || {})) values.set(name, value)
    const response = Object.fromEntries(rule.mappedResponseFields.map(field => [field.name, field.exampleValue]))
    values.set('response', response)
    for (const field of rule.openApiContract.responseMappings || []) {
      values.set('output.' + field.sourceRefType + '.' + field.sourceVarId, response[field.targetField])
    }
    if (rule.openApiContract.returnTrace) values.set('trace', [])
  }
  return { success, code, message, detail, traceId, data: renderTemplate(template, values) ?? null }
}
