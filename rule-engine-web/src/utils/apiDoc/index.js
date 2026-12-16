import { fieldsSchema, templateSchema } from './fieldSchema'
import { addRuntimePaths, apiResponseHeaders, projectEndpoints, recoveryParameter, runtimeSchemas } from './runtimeContract'
import { responseCodes } from './responseCodes'
import { escapeHtml, serializeForScript } from './escape'
import { buildExampleBody, normalizeApiDoc } from './model'
import { renderOnlineRunner, renderOnlineRunnerScript } from './onlineRunner'
import { renderLayoutScript, renderResizeHandles } from './layout'
import { renderFieldTreeScript } from './fieldTree'
import { renderCodeEditorScript } from './editor'
import { buildEndpointScenarios, guideIcon, renderAuthentication, renderProjectEndpoints, renderResponseContract, renderRuleEndpoint, renderExperimentEndpoint, renderRecovery, idempotencyDescription } from './sections'
import { apiDocStyles } from './styles'
import { renderApiDocFont } from './font'
import { renderJavaIntegration } from './javaIntegration'
import { resolvePrimaryTextColor, scrollbarProperties } from '../../theme/themeRuntime'
import {
  createPrimaryScale,
  mixThemeColors,
  normalizeThemeConfig,
  resolveThemeAccent,
} from '../../theme/themeConfig'

function renderThemeStyles(theme) {
  const normalized = normalizeThemeConfig(theme)
  const accent = resolveThemeAccent(normalized)
  const scale = createPrimaryScale(accent.primary)
  const dark = normalized.colorScheme === 'DARK'
  const surface = dark ? '#151D31' : '#FFFFFF'
  const surfaceSoft = dark ? '#1F2A40' : '#F9FAFB'
  const background = dark ? '#101828' : '#F6F8FB'
  const text = dark ? '#F2F4F7' : '#172033'
  const muted = dark ? '#A7B2C5' : '#667085'
  const border = dark ? '#33415F' : '#DFE5EF'
  const danger = dark ? '#F97066' : '#B42318'
  const dangerSoft = dark ? '#3A1F28' : '#FEF3F2'
  const success = dark ? '#6EE7B7' : '#067647'
  const successSoft = dark ? '#14382F' : '#ECFDF3'
  const warning = dark ? '#FEC84B' : '#B54708'
  const warningSoft = dark ? '#3B2C13' : '#FFFAEB'
  const code = mixThemeColors(surfaceSoft, accent.primary, dark ? 0.05 : 0.025)
  const runner = surface
  const runnerBorder = border
  const brandSoft = mixThemeColors(accent.primary, dark ? surface : '#FFFFFF', dark ? 0.85 : 0.9)
  const brandText = resolvePrimaryTextColor(accent.primary, normalized.colorScheme)
  const scrollbars = Object.entries(scrollbarProperties(accent, scale.rgb, normalized.colorScheme))
    .map(([name, value]) => `${name}:${value}`).join(';')
  const gradient = accent.kind === 'gradient' ? accent.background : 'none'
  return `<style>:root{
    color-scheme:${dark ? 'dark' : 'light'};
    --brand:${accent.primary};--brand-strong:${scale.dark2};--brand-soft:${brandSoft};--brand-text:${brandText};
    --bg:${background};--surface:${surface};--surface-soft:${surfaceSoft};--text:${text};--muted:${muted};--border:${border};
    --danger:${danger};--danger-soft:${dangerSoft};--success:${success};--success-soft:${successSoft};--warning:${warning};--warning-soft:${warningSoft};
    --code:${code};--runner:${runner};--runner-border:${runnerBorder};--brand-foreground:${accent.foreground};--brand-gradient:${gradient};
    ${scrollbars}
  }
  .button.primary{background:var(--brand);background-image:var(--brand-gradient);color:var(--brand-foreground)}</style>`
}

function renderGuide(doc) {
  const hasBusiness = doc.rules.length + doc.experiments.length > 0
  return `<div id="guide" class="panel"${hasBusiness ? ' hidden' : ''}>
    <div class="guide-heading"><h1>接入说明</h1>
      <button type="button" data-guide-back${hasBusiness ? '' : ' hidden'}>← 返回接口</button>
    </div>
    <nav class="tabs guide-tabs" aria-label="接入说明章节">
      <a class="tab" href="#overview">快速接入</a>
      <a class="tab" href="#authentication">认证鉴权</a>
      <a class="tab" href="#response-contract">响应码表</a>
      <a class="tab" href="#execution-recovery">执行与恢复</a>
      <a class="tab" href="#java-integration">Java 接入</a>
    </nav>
    <section id="overview">
      <h2>${escapeHtml(doc.project.projectName || 'API 接口文档')} <code>${escapeHtml(doc.project.projectCode)}</code></h2>
      ${doc.project.description ? `<p class="lead">${escapeHtml(doc.project.description)}</p>` : ''}
      <div class="overview-metrics"><span><strong>${doc.rules.length}</strong> 已发布规则</span><span><strong>${doc.experiments.length}</strong> 已启用实验</span><span><strong>${doc.authentications.length}</strong> 鉴权方式</span></div>
      <ol class="quick-start">
        <li><strong>确认服务地址</strong><span>将示例域名替换为实际部署地址，保留网关路径前缀。内网可先做<a href="#checkReadiness">健康检查</a>。</span></li>
        <li><strong>配置鉴权与参数</strong><span>从目录选择接口，按<a href="#authentication">认证鉴权</a>配置凭据，填写 JSON 请求体。文档中的凭据和参数均为示例。</span></li>
        <li><strong>调用并核对结果</strong><span>保存根追踪号，按<a href="#response-contract">响应码表</a>核对结果。收到 HTTP 202 时，<a href="#execution-recovery">查询原执行状态</a>。</span></li>
      </ol>
      <div class="overview-actions"><button class="button primary" type="button" data-export-openapi>导出 OpenAPI 3.1</button><span class="muted">可直接导入 Postman 或 Apifox 进行接口管理</span></div>
    </section>
    ${renderAuthentication(doc)}
    ${renderResponseContract(doc.codeMapping)}
    ${renderRecovery(doc.codeMapping)}
    ${renderJavaIntegration(doc)}
  </div>`
}

function renderNavigation(doc, logoSvg, brand) {
  const endpoints = [
    ...projectEndpoints.map(item => ({ value: item.id, name: item.title, code: item.path, method: item.method })),
    ...doc.rules.map(rule => ({ value: rule.id || rule.ruleCode, name: rule.ruleName, code: rule.ruleCode })),
    ...doc.experiments.map(item => ({ value: item.id, name: item.experimentName, code: item.experimentCode }))
  ]
  const endpointLinks = endpoints.map(item => `<button class="nav-link endpoint-link" type="button" data-endpoint-nav="${escapeHtml(item.value)}" title="${escapeHtml(item.name || item.code)} · ${escapeHtml(item.code)}">
    <span class="nav-type nav-method${item.method === 'GET' ? ' get' : ''}">${item.method || 'POST'}</span>
    <span class="nav-endpoint-text"><span>${escapeHtml(item.name || item.code)}</span><code>${escapeHtml(item.code)}</code></span>
  </button>`).join('')
  return `<nav class="nav" aria-label="文档目录">
  <div class="brand">
    <div class="brand-header-title">
      <div class="brand-logo">${logoSvg}</div>
      <div class="brand-text"><span class="brand-main-text">${escapeHtml(brand.systemName)}</span><span class="brand-sub-text">${escapeHtml(brand.subtitle)}</span></div>
    </div>
    <div class="brand-project"><strong>${escapeHtml(doc.project.projectName || '未命名项目')}</strong><code>${escapeHtml(doc.project.projectCode || '-')}</code></div>
  </div>
  <div class="nav-group">
    <div class="nav-title">接口文档 <span>${endpoints.length} 个接口</span></div>
    <label class="nav-search"><span class="sr-only">搜索接口名称或编码</span><input id="endpoint-search" type="search" placeholder="搜索名称或编码" autocomplete="off"></label>
    <div class="nav-items">
      <a class="nav-link guide-link" href="#overview"><span class="nav-type">${guideIcon}</span>接入说明</a>
      ${endpointLinks}
      <p id="endpoint-search-empty" class="muted" hidden>没有匹配的接口</p>
    </div>
  </div>
  </nav>`
}

function renderInteractionScript() {
  return `(function () {
  var search = document.getElementById('endpoint-search');
  search.addEventListener('input', function () {
    var query = search.value.trim().toLowerCase();
    var count = 0;
    document.querySelectorAll('[data-endpoint-nav]').forEach(function (link) {
      link.hidden = !link.textContent.toLowerCase().includes(query);
      if (!link.hidden) count++;
    });
    document.getElementById('endpoint-search-empty').hidden = count > 0 || !query;
    document.querySelector('.nav-items').scrollTop = 0;
  });
  document.addEventListener('click', function (event) {
    var exportOpenApi = event.target.closest('[data-export-openapi]');
    if (exportOpenApi) {
      var openApi = window.__OPEN_API__;
      if (!openApi) return;
      var objectUrl = URL.createObjectURL(new Blob([JSON.stringify(openApi, null, 2)], { type: 'application/json;charset=utf-8' }));
      var anchor = document.createElement('a');
      var project = window.__API_DOC__ && window.__API_DOC__.project || {};
      var projectCode = String(project.projectCode || 'api').replace(/[\\/:*?"<>|]/g, '_');
      anchor.href = objectUrl;
      anchor.download = projectCode + '-openapi.json';
      document.body.appendChild(anchor);
      anchor.click();
      document.body.removeChild(anchor);
      window.setTimeout(function () { URL.revokeObjectURL(objectUrl); }, 0);
      return;
    }
    var button = event.target.closest('[data-tab-target]');
    if (!button) return;
    var group = button.closest('[data-tabs]');
    if (!group) return;
    group.querySelectorAll('[data-tab-target]').forEach(function (item) {
      item.classList.toggle('active', item === button);
      var panel = document.getElementById(item.getAttribute('data-tab-target'));
      if (panel) panel.classList.toggle('active', item === button);
    });
  });
}());`
}

export function generateApiDocHtml(doc, options = {}) {
  const brand = options.brand || { systemName: '天枢决策引擎', subtitle: '天工开物，枢衡定策' }
  let logoSvg = String(options.logoSvg || '').trim()
  const png = /^data:image\/png;base64,[A-Za-z0-9+/=]+$/.test(logoSvg)
  const imageUrl = /^https?:\/\//.test(logoSvg)
  if (imageUrl) {
    const url = new URL(logoSvg)
    if (url.username || url.password) throw new Error('Logo 地址不能包含登录凭据')
  }
  if (!/^<svg(?:\s|>)/i.test(logoSvg) && !png && !imageUrl) {
    throw new Error('加载 hengshucredit Logo 失败：内容不是 SVG')
  }
  if (png || imageUrl) logoSvg = `<img src="${escapeHtml(logoSvg)}" alt="${escapeHtml(brand.systemName)}" style="width:40px;height:40px;object-fit:contain">`
  const normalized = normalizeApiDoc(doc)
  const openApiDocument = generateOpenApiDocument(doc)
  const endpointPanels = [
    renderProjectEndpoints(normalized),
    ...normalized.rules.map((rule, index) => renderRuleEndpoint(rule, normalized.authentications, index === 0)),
    ...normalized.experiments.map((item, index) => renderExperimentEndpoint(item, normalized.authentications, !normalized.rules.length && index === 0))
  ].join('')
  const resizeHandles = renderResizeHandles()
  const title = `${normalized.project.projectName || normalized.project.projectCode || '项目'} API 文档`
  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <meta name="referrer" content="no-referrer">
  <title>${escapeHtml(title)}</title>
  ${renderApiDocFont(options.font)}
  <style>${apiDocStyles}</style>
  ${renderThemeStyles(options.theme)}
</head>
<body>
  <div class="app">
    ${renderNavigation(normalized, logoSvg, brand)}
    ${resizeHandles.nav}
    <main class="content">
      ${renderGuide(normalized)}
      ${endpointPanels}
    </main>
    ${resizeHandles.runner}
    ${renderOnlineRunner()}
  </div>
  <script>window.__API_DOC__=${serializeForScript(normalized)};window.__OPEN_API__=${serializeForScript(openApiDocument)};</script>
  <script>${renderInteractionScript()}\n${renderFieldTreeScript()}\n${renderCodeEditorScript()}\n${renderOnlineRunnerScript()}\n${renderLayoutScript()}</script>
</body>
</html>`
}

function openApiSecurity(authentications) {
  const schemes = {}
  const alternatives = []
  ;(authentications || []).forEach((auth, index) => {
    const name = `projectAuth${index + 1}`
    const type = String(auth.authType || '').toUpperCase()
    if (type === 'BASIC') schemes[name] = { type: 'http', scheme: 'basic' }
    else if (type === 'API_KEY') schemes[name] = { type: 'apiKey', in: auth.placement === 'QUERY' ? 'query' : 'header', name: auth.parameterName || 'X-Rule-Api-Key' }
    else if (type === 'HMAC_SHA256') schemes[name] = {
      type: 'apiKey',
      in: 'header',
      name: 'X-Rule-Access-Key',
      description: 'HMAC-SHA256 需要同时发送 X-Rule-Access-Key、X-Rule-Timestamp、X-Rule-Nonce、X-Rule-Signature；签名覆盖请求方法、路径、原始 Query、Body SHA-256、时间戳和 nonce。'
    }
    else if (type === 'BEARER_TOKEN') schemes[name] = { type: 'http', scheme: 'bearer' }
    else schemes[name] = { type: 'apiKey', in: 'header', name: 'X-Rule-Token' }
    const requirement = { [name]: [] }
    if (type === 'HMAC_SHA256') {
      for (const suffix of ['Timestamp', 'Nonce', 'Signature']) {
        const companion = name + suffix
        schemes[companion] = { type: 'apiKey', in: 'header', name: 'X-Rule-' + suffix }
        requirement[companion] = []
      }
    }
    alternatives.push(requirement)
  })
  const base = alternatives.filter((_, index) => authentications[index].authType !== 'BEARER_TOKEN')
  if (!alternatives.length) {
    schemes.projectCredential = { type: 'http', scheme: 'bearer', description: '接入需要项目凭据。导出时未启用鉴权，请先联系项目管理员配置。' }
    alternatives.push({ projectCredential: [] })
  }
  if (base.length && !Object.values(schemes).some(scheme => scheme.scheme === 'bearer')) {
    schemes.temporaryBearer = { type: 'http', scheme: 'bearer' }
    alternatives.push({ temporaryBearer: [] })
  }
  return { schemes, alternatives, base }
}

/** Generate an importable OpenAPI 3.1 document from the same normalized doc as the HTML export. */
export function generateOpenApiDocument(doc) {
  const normalized = normalizeApiDoc(doc)
  const security = openApiSecurity(normalized.authentications)
  const paths = {}
  normalized.rules.forEach(rule => {
    const path = `/api/rule/sync/execute/${encodeURIComponent(rule.ruleCode)}`
    const schemaNote = rule.schemaTrust === 'UNVERIFIED'
      ? `字段契约未通过已发布制品校验：${(rule.schemaDiagnostics || []).join('；') || '请重新发布后再使用此文档。'}`
      : ''
    paths[path] = { post: {
      operationId: `execute_${rule.ruleCode}`,
      summary: rule.ruleName || rule.ruleCode,
      description: [rule.description || '执行已发布规则并返回统一平台响应。', idempotencyDescription(rule), schemaNote].filter(Boolean).join('\n\n'),
      'x-rule-schema-trust': rule.schemaTrust || 'UNKNOWN',
      'x-rule-schema-diagnostics': rule.schemaDiagnostics || [],
      'x-open-api-contract-enabled': false,
      'x-open-api-contract': undefined,
      security: security.alternatives,
      parameters: [recoveryParameter],
      requestBody: { required: true, content: { 'application/json': { example: { clientAppName: 'api-doc-example', params: buildExampleBody(rule.requestFields).params || {} }, schema: { type: 'object', properties: {
            clientAppName: { type: 'string', description: '调用方应用名' }, traceEnabled: { type: 'boolean', default: true, description: '是否采集表达式追踪；false 不关闭服务端基础日志与审计' }, params: fieldsSchema(rule.requestFields, 'params')
          }, required: ['params'] }
      } } },
      responses: {
        '200': { description: '规则执行完成', content: { 'application/json': { schema: {
          type: 'object', properties: { code: { type: 'string', pattern: '^[0-9]{6}$', example: '000000' }, message: { type: 'string', example: '成功' }, detail: { type: ['string', 'null'] }, success: { type: 'boolean' }, traceId: { type: ['string', 'null'] }, data: { type: 'object', properties: {
            ...runtimeSchemas.RuleResult.properties, result: rule.responseFields.length ? fieldsSchema(rule.responseFields, 'data.result') : {}
          } } }
        } } } },
        '400': { description: '请求参数或规则执行失败' }, '401': { description: '鉴权失败' }, '404': { description: '规则不存在' }, '409': { description: '幂等请求冲突或执行中' }, '429': { description: '限流或并发超过限制' }
      }
    } }
    const schema = paths[path].post.responses['200'].content['application/json'].schema
    for (const httpStatus of new Set(responseCodes(normalized.codeMapping).map(item => item.httpStatus))) {
      const codes = responseCodes(normalized.codeMapping).filter(item => item.httpStatus === httpStatus)
      const responseSchema = {
        ...schema,
        properties: {
          ...schema.properties,
          code: { type: 'string', pattern: normalized.codeMapping?.enabled ? '^[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}$' : '^[0-9]{6}$', enum: [...new Set(codes.map(item => item.code))], example: codes[0].code },
          message: { type: 'string', example: codes[0].message },
          success: { type: 'boolean', example: httpStatus === 200 },
          data: httpStatus === 200 ? schema.properties.data : {},
        },
      }
      paths[path].post.responses[httpStatus] = {
        description: codes.map(item => item.code + ' ' + item.message).join('；'),
        headers: apiResponseHeaders(normalized.codeMapping, httpStatus),
        content: { 'application/json': { schema: responseSchema } },
      }
    }
    buildEndpointScenarios(rule).filter(item => item.kind === 'PLATFORM').forEach(item => {
      const response = paths[path].post.responses[item.title.split(' / ')[0]]
      if (response) response.content['application/json'].example = JSON.parse(item.responseJson)
    })
    if (rule.openApiEnabled) {
      const openPath = `/api/rule/openapi/${encodeURIComponent(rule.ruleCode)}`
      const openOperation = JSON.parse(JSON.stringify(paths[path].post))
      openOperation.operationId = `execute_openapi_${rule.ruleCode}`
      openOperation['x-open-api-contract-enabled'] = true
      openOperation['x-open-api-contract'] = rule.openApiContract
      openOperation.parameters = rule.openApiHeaderFields.filter(header => !['authorization','content-type','accept'].includes(header.name.toLowerCase())).map(header => ({
        in: 'header', name: header.name, required: header.required, schema: { type: 'string' }, example: header.example, description: header.description
      }))
      openOperation.requestBody.required = rule.openApiRequestFields.some(field => field.required)
      openOperation.requestBody.content['application/json'].schema = rule.openApiRequestFields.length ? fieldsSchema(rule.openApiRequestFields) : {}
      openOperation.requestBody.content['application/json'].example = buildExampleBody(rule.openApiRequestFields || [])
      // 开放接口 data 由发布模板决定，不能复用同步执行 DTO 的内部字段。
      for (const [status, response] of Object.entries(openOperation.responses)) {
        const template = status === '200' ? rule.openApiContract.successDataTemplate : rule.openApiContract.errorDataTemplate
        response.content['application/json'].schema.properties.data = template == null ? {} : templateSchema(template, rule.mappedResponseFields)
        delete response.content['application/json'].example
        response.headers = { ...response.headers, ...Object.fromEntries(['X-Trace-Id', ...(rule.openApiContract.responseHeaderNames || [])].map(name => [name, { schema: { type: 'string' } }])) }
      }
      paths[openPath] = { post: openOperation }
    }
  })
  addRuntimePaths(paths, normalized, security)
  return {
    openapi: '3.1.0',
    info: { title: normalized.project.projectName || normalized.project.projectCode || '天枢决策 API', description: normalized.project.description || '天枢决策引擎已发布规则接口', version: 'published' },
    servers: [{ url: 'https://api.example.com' }], paths,
    components: { securitySchemes: security.schemes, schemas: runtimeSchemas }
  }
}

export { normalizeApiDoc } from './model'
