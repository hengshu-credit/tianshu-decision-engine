import { generateApiDocHtml, generateOpenApiDocument } from '@/utils/apiDoc'
import { loadApiDocFont } from '@/utils/apiDoc/font'
import { DEFAULT_ENGINE_FONT_VARIATION } from '@/system/engineFont'
import { DEFAULT_THEME_CONFIG } from '@/theme/themeConfig'

describe('完整 API 文档生成器', () => {
  test('配置的图片 URL 用于文档品牌并转义属性', () => {
    const html = generateApiDocHtml({ project: {}, rules: [] }, { logoSvg: 'https://images.example.com/logo.svg?v=1&mode=doc' })
    expect(html).toContain('src="https://images.example.com/logo.svg?v=1&amp;mode=doc"')
    expect(() => generateApiDocHtml({ project: {}, rules: [] }, { logoSvg: 'https://user:secret@example.com/logo.png' })).toThrow('不能包含登录凭据')
  })
  test('导出携带可直接调用的样例，开放契约不混入同步 DTO，Bearer 使用正确安全方案', () => {
    const exported = generateOpenApiDocument({
      project: { projectName: '文档回归' },
      authentications: [{ authType: 'BEARER_TOKEN' }],
      rules: [{ ruleCode: 'CHECK', openApiEnabled: true,
        inputVariables: [{ varCode: 'age', varType: 'INTEGER', exampleValue: 20 }],
        openApiContract: { requestMappings: [{ sourceType: 'BODY', sourcePath: '$.customerAge', targetType: 'INTEGER', defaultValue: 21 }] }
      }]
    })
    expect(exported.components.securitySchemes.projectAuth1).toEqual({ type: 'http', scheme: 'bearer' })
    const sync = exported.paths['/api/rule/sync/execute/CHECK'].post
    const open = exported.paths['/api/rule/openapi/CHECK'].post
    expect(sync.requestBody.content['application/json'].example.params).toEqual({ age: 20 })
    expect(open.requestBody.content['application/json'].example).toEqual({ customerAge: 21 })
    const success = sync.responses['200'].content['application/json']
    expect(success.example.success).toBe(true)
    expect(success.example.data.executeTimeMs).toBe(12)
    expect(success.schema.properties.data.properties.traces.type).toBe('array')
    expect(sync.responses['401'].content['application/json'].example.success).toBe(false)
    expect(open.responses['200'].content['application/json'].example).toBeUndefined()
    expect(open.responses['200'].content['application/json'].schema.properties.data).toEqual({})
  })
  test('开放契约保留 JSONPath 数组下标、带点键及根值，所有示例符合发布映射和模板', () => {
    const contract = {
      requestMappings: [
        { sourceType: 'BODY', sourcePath: '$.rows[1]["case.id"]', required: true, targetType: 'INTEGER', targetRefType: 'VARIABLE', targetVarId: 3 },
        { sourceType: 'HEADER', sourcePath: 'X-Channel', required: true, targetType: 'STRING' }
      ],
      responseMappings: [{ targetField: 'quote', sourceVarId: 8, sourceRefType: 'VARIABLE' }],
      successDataTemplate: { values: ['${response}', '${traceId}'] }, errorDataTemplate: { error: '${status.message}' }
    }
    const rule = { ruleCode: 'QUOTE', openApiEnabled: true, openApiContract: contract,
      inputVariables: [{ id: 3, varCode: 'amount', varType: 'INTEGER', exampleValue: '17' }],
      outputVariables: [{ id: 8, varCode: 'price', varType: 'DECIMAL' }] }
    const build = () => generateOpenApiDocument({ project: {}, rules: [rule] }).paths['/api/rule/openapi/QUOTE'].post
    const open = build()
    expect(open.parameters.map(({ name, required }) => [name, required])).toEqual([['X-Auth-Code', true], ['X-Channel', true]])
    const body = open.requestBody.content['application/json']
    expect(body.example).toEqual({ rows: [null, { 'case.id': 17 }] })
    expect(body.schema.required).toEqual(['rows'])
    expect(body.schema.properties.rows.prefixItems[1].properties['case.id'].type).toBe('integer')
    const success = open.responses['200'].content['application/json'].schema.properties.data
    expect(success.properties.values.prefixItems[0].properties.quote.type).toEqual(['number','null'])
    expect(open.responses['400'].content['application/json'].schema.properties.data).toMatchObject({ properties: { error: {} } })
    contract.requestMappings = [{ sourceType: 'BODY', sourcePath: '$', targetType: 'BOOLEAN', required: true, defaultValue: 'false' }]
    expect(build().requestBody).toMatchObject({ required: false, content: { 'application/json': { example: false, schema: { type: 'boolean' } } } })
    contract.requestMappings = [{ sourceType: 'BODY', sourcePath: '$[2000000000]', targetType: 'INTEGER', required: true }]
    expect(build().requestBody.content['application/json']).toMatchObject({ example: undefined, schema: { type: 'array', minItems: 2000000001 } })
  })

  test('导出使用品牌与多对一结果码映射，保留 success 和 HTTP 语义', () => {
    const doc = { project: {}, rules: [{ ruleCode: 'RISK' }], codeMapping: { version: 2, enabled: true, mappings: { '000000': { code: '0000', message: '处理完成' }, '100001': { code: 'ERR', message: '参数错误' }, '100002': { code: 'ERR', message: '参数错误' } } } }
    const responses = generateOpenApiDocument(doc).paths['/api/rule/sync/execute/RISK'].post.responses
    expect(responses['200'].content['application/json'].schema.properties.code.example).toBe('0000')
    const codes = responses['400'].content['application/json'].schema.properties.code
    expect(codes.enum.filter(code => code === 'ERR')).toHaveLength(1)
    expect(new RegExp(codes.pattern).test('ERR')).toBe(true)
    const html = generateApiDocHtml(doc, { logoSvg: 'data:image/png;base64,aGVsbG8=', brand: { systemName: '新系统', subtitle: '<副标题>' } })
    expect(html).toContain('新系统')
    expect(html).toContain('&lt;副标题&gt;')
    expect(html).toContain('data:image/png;base64,aGVsbG8=')
    expect(html).toContain('处理完成')
  })
  test('规则和分流使用可选的顶层恢复策略，开放契约与断点恢复保留原报文', () => {
    const input = { rules: [{ ruleCode: 'R', openApiEnabled: true,
      inputVariables: [{ varCode: 'externalRecoveryMode', exampleValue: '业务值' }] }],
    experiments: [{ experimentCode: 'E' }] }
    const { paths } = generateOpenApiDocument(input)
    for (const path of ['/api/rule/sync/execute/R', '/api/rule/runtime/experiment/execute/E', '/api/rule/openapi/R']) {
      const media = paths[path].post.responses[504].content['application/json']
      expect(media.example).toBeUndefined()
      expect(media.examples.timeout).toMatchObject({ summary: '接口超时', value: { success: false, code: '400003' } })
      expect(media.examples.interrupted).toMatchObject({ summary: '接口中断', value: { success: false, code: '400007' } })
    }
    for (const path of ['/api/rule/sync/execute/R', '/api/rule/runtime/experiment/execute/E']) {
      const { parameters = [], requestBody } = paths[path].post
      expect(parameters.some(item => item.name === 'externalRecoveryMode')).toBe(false)
      const { schema, example } = requestBody.content['application/json']
      expect(schema.properties.externalRecoveryMode).toMatchObject({
        default: 'ORIGINAL_ONLY', enum: ['ORIGINAL_ONLY', 'CACHE_THEN_CALL']
      })
      expect(schema.required || []).not.toContain('externalRecoveryMode')
      expect(example.externalRecoveryMode).toBe('ORIGINAL_ONLY')
    }
    expect(paths['/api/rule/sync/execute/R'].post.requestBody.content['application/json'].example.params.externalRecoveryMode).toBe('业务值')
    expect(paths['/api/rule/openapi/R'].post.requestBody.content['application/json'].example).toEqual({})
    const resume = paths['/api/rule/runtime/executions/{traceId}/resume'].post
    expect(resume.parameters.map(item => [item.in, item.name])).toEqual([['path', 'traceId']])
    expect(resume.requestBody.required).toBe(false)
    expect(resume.requestBody.content['application/json'].schema.properties.externalRecoveryMode.default).toBe('ORIGINAL_ONLY')
    const html = new DOMParser().parseFromString(generateApiDocHtml(input, { logoSvg: '<svg></svg>' }), 'text/html')
    for (const panel of ['endpoint-R', 'experiment-E']) {
      expect(html.getElementById(panel).textContent).toContain('504 / 接口中断')
      expect(html.getElementById(panel).textContent).toContain('504 / 接口超时')
      const field = html.getElementById(panel).querySelector('[data-field-row="externalRecoveryMode"]')
      expect(field.cells[2].textContent).toBe('否')
      expect(field.textContent).toContain('ORIGINAL_ONLY')
    }
  })

  test('码表在项目说明前，Mock 同时保留映射结果、业务场景和开放契约模板', () => {
    const input = {
      project: { description: '说明正文' },
      codeMapping: { enabled: true, mappings: { '000000': { code: 'OK', message: '已|完成' } } },
      authentications: [{ authType: 'BASIC', tokenTtlSeconds: 900, tokenGraceSeconds: 60 }], experiments: [{ experimentCode: 'E' }],
      rules: [{
        ruleCode: 'R', openApiEnabled: true, outputVariables: [{ id: 17, varCode: 'score', varType: 'INTEGER', exampleValue: 92 }],
        openApiContract: { successDataTemplate: { payload: '${response}', id: '${traceId}' }, errorDataTemplate: '${status.message}',
          responseMappings: [{ sourceRefType: 'VARIABLE', sourceVarId: 17, targetField: 'points' }] },
        scenarios: [
          { scenarioName: '通过', outerCode: 0, requestJson: '{"params":{"age":26}}', responseJson: '{"code":"OK","data":{"result":{"score":85}}}' },
          { scenarioName: '参数异常', outerCode: 100001, requestJson: '{"params":false}', responseJson: '{"code":"100001","success":false}' }
        ]
      }]
    }
    const api = JSON.parse(JSON.stringify(generateOpenApiDocument(input)))
    expect(api.info.description.startsWith('## 响应状态码表')).toBe(true)
    expect(api.paths['/api/rule/auth/token'].post.responses[200].content['application/json'].example.data)
      .toMatchObject({ accessToken: '<ACCESS_TOKEN>', expiresInSeconds: 900, graceExpiresInSeconds: 960 })
    expect(api.info.description).toContain('| 200 | OK | 已\\|完成 | 000000 |')
    expect(api.info.description.indexOf('入参校验失败')).toBeLessThan(api.info.description.indexOf('说明正文'))
    expect(api['x-response-codes']).toContainEqual({ httpStatus: 200, systemCode: '000000', code: 'OK', message: '已|完成' })
    const sync = api.paths['/api/rule/sync/execute/R'].post
    const sample = (operation, status) => operation.responses[status].content['application/json'].examples
    expect(sync.requestBody.content['application/json'].examples.scenario1.value.params).toEqual({ age: 26 })
    expect(sample(sync, 200).platform.value.code).toBe('OK')
    expect(sample(sync, 200).scenario1.value.data.result.score).toBe(85)
    expect(sample(sync, 400).scenario2.value.code).toBe('100001')
    const open = api.paths['/api/rule/openapi/R'].post
    expect(sample(open, 200).contract.value.data).toEqual({ payload: { points: 92 }, id: 'trace-example' })
    expect(sample(open, 400).contract.value.data).toBe('入参校验失败')
    for (const path of Object.values(api.paths)) {
      const operation = path.get || path.post
      for (const response of Object.values(operation.responses)) {
        const media = response.content['application/json']
        expect([media.example, media.examples].filter(Boolean)).toHaveLength(1)
      }
    }
  })
  test('成功、等待和鉴权失败的示例使用对应的平台码及描述', () => {
    const document = generateOpenApiDocument({ project: {}, rules: [{ ruleCode: 'RISK', openApiEnabled: true }] })
    for (const path of ['/api/rule/sync/execute/RISK', '/api/rule/openapi/RISK']) {
      const responses = document.paths[path].post.responses
      const success = responses['200'].content['application/json'].schema.properties
      const waiting = responses['202'].content['application/json'].schema.properties
      const unauthorized = responses['401'].content['application/json'].schema.properties
      expect(success.code.example).toBe('000000')
      expect(success.message.example).toBe('成功')
      expect(success.success.example).toBe(true)
      expect(waiting.code.example).toBe('400006')
      expect(waiting.success.example).toBe(false)
      expect(unauthorized.code.example).toBe('300001')
      expect(unauthorized.message.example).toBe('Token 已过期或失效')
      expect(unauthorized.success.example).toBe(false)
    }
  })
  test('生成可导入的 OpenAPI 3.1 文档且不输出凭据', () => {
    const openApi = generateOpenApiDocument({
      project: { projectCode: 'credit', projectName: '授信决策' },
      authentications: [{ authType: 'API_KEY', placement: 'HEADER', parameterName: 'X-Partner-Key' }],
      rules: [{
        ruleCode: 'RISK', ruleName: '风险决策',
        inputVariables: [{ varCode: 'age', varType: 'INTEGER', varLabel: '年龄' }],
        outputVariables: [{ varCode: 'decision', varType: 'STRING', varLabel: '决策' }]
      }]
    })

    expect(openApi.openapi).toBe('3.1.0')
    expect(openApi.paths['/api/rule/sync/execute/RISK']).toBeTruthy()
    expect(openApi.components.securitySchemes.projectAuth1.name).toBe('X-Partner-Key')
    expect(openApi.paths['/api/rule/sync/execute/RISK'].post.requestBody.content['application/json'].schema.properties.params.properties.age.type).toBe('integer')
    expect(openApi.paths['/api/rule/sync/execute/RISK'].post.responses['200'].content['application/json'].schema.properties.data.properties.result.properties.decision.type).toBe('string')
    expect(JSON.stringify(openApi)).not.toContain('secretMasked')
  })

  test('HMAC 安全方案声明完整签名头和签名语义', () => {
    const openApi = generateOpenApiDocument({
      project: { projectCode: 'credit' },
      authentications: [{ authType: 'HMAC_SHA256' }],
      rules: []
    })

    const scheme = openApi.components.securitySchemes.projectAuth1
    expect(scheme.name).toBe('X-Rule-Access-Key')
    expect(scheme.description).toContain('X-Rule-Timestamp')
    expect(scheme.description).toContain('X-Rule-Signature')
    const [signature] = openApi.paths['/api/rule/auth/token'].post.security
    expect(Object.keys(signature).map(key => openApi.components.securitySchemes[key].name)).toEqual([
      'X-Rule-Access-Key', 'X-Rule-Timestamp', 'X-Rule-Nonce', 'X-Rule-Signature'
    ])
  })

  test('已启用开放接口契约的规则导出 open 路径并标记契约状态', () => {
    const openApi = generateOpenApiDocument({
      project: { projectCode: 'credit' },
      rules: [{
        ruleCode: 'OPEN_RULE',
        openApiEnabled: true,
        schemaTrust: 'VERIFIED',
        openApiContract: {
          enabled: true,
          requestMappings: [{ sourceType: 'BODY', sourcePath: '$.customer.age', required: true, targetType: 'INTEGER' }],
          responseMappings: [{ sourceRefType: 'VARIABLE', sourceVarId: 7, targetField: 'decision' }]
        }
      }]
    })

    expect(openApi.paths['/api/rule/sync/execute/OPEN_RULE'].post.security).toEqual([{ projectCredential: [] }])
    const operation = openApi.paths['/api/rule/openapi/OPEN_RULE'].post
    expect(operation['x-open-api-contract-enabled']).toBe(true)
    expect(operation['x-rule-schema-trust']).toBe('VERIFIED')
    expect(operation['x-open-api-contract'].responseMappings[0].targetField).toBe('decision')
    expect(operation.requestBody.content['application/json'].schema.properties.customer.properties.age.type).toBe('integer')
    expect(operation.requestBody.content['application/json'].schema.properties.customer.required).toEqual(['age'])
  })
  const doc = {
    project: { id: 7, projectCode: 'credit', projectName: '授信决策', description: '测试项目' },
    authentications: [{
      authName: '合作方 Key',
      authType: 'API_KEY',
      placement: 'HEADER',
      parameterName: 'X-Partner-Key',
      tokenTtlSeconds: 7200,
      tokenGraceSeconds: 600
    }],
    dataObjects: [{ objectCode: 'internal-object' }],
    rules: [{
      id: 8,
      ruleCode: 'RISK',
      ruleName: '风险决策',
      description: '风险接口',
      modelJson: '{"internal":true}',
      inputVariables: [{ varCode: 'age', varType: 'INTEGER', varLabel: '年龄', exampleValue: '17' }],
      outputVariables: [{ varCode: 'decision', varType: 'STRING', varLabel: '决策结果', exampleValue: 'PASS' }],
      inputDataObjects: [],
      outputDataObjects: [],
      scenarios: [{
        scenarioName: '风险拒绝',
        outerCode: 200,
        businessCodePath: 'data.result.code',
        businessCode: 'REJECT',
        requestJson: '{"clientAppName":"demo","params":{"age":17}}',
        responseJson: '{"code":200,"message":"success","data":{"success":true,"result":{"code":"REJECT"}}}'
      }]
    }]
  }

  test('生成带三栏结构的离线单 HTML 文档', () => {
    const html = generateApiDocHtml(doc, { logoSvg: '<svg id="hengshucredit"></svg>' })

    expect(html.startsWith('<!DOCTYPE html>')).toBe(true)
    expect(html).toContain('<svg id="hengshucredit"></svg>')
    expect(html).toContain('认证鉴权')
    expect(html).toContain('通用响应约定与码表')
    expect(html).toContain('在线调用')
    expect(html).toContain('data-export-openapi')
    expect(html).toContain('可直接导入 Postman 或 Apifox 进行接口管理')
    expect(html).toContain('window.__OPEN_API__')
    expect(html).toContain('openapi":"3.1.0')
    const openApiStart = html.indexOf('window.__OPEN_API__=') + 'window.__OPEN_API__='.length
    const openApiEnd = html.indexOf(';</script>', openApiStart)
    const embeddedOpenApi = JSON.parse(html.slice(openApiStart, openApiEnd))
    expect(embeddedOpenApi.paths['/api/rule/sync/execute/RISK'].post.requestBody.content['application/json'].schema.properties.params.properties.age.type).toBe('integer')
    expect(html).toContain('Shell')
    expect(html).toContain('JavaScript')
    expect(html).toContain('风险拒绝')
    expect(html).not.toContain('项目数据对象')
    expect(html).not.toContain('internal-object')
    expect(html).not.toContain('modelJson')
  })

  test('左侧品牌与管理端 header-title 保持相同结构并在下方显示项目信息', () => {
    const html = generateApiDocHtml(doc, { logoSvg: '<svg id="hengshucredit"></svg>' })

    expect(html).toContain('class="brand-header-title"')
    expect(html).toContain('class="brand-logo"')
    expect(html).toContain('class="brand-main-text">天枢决策引擎')
    expect(html).toContain('class="brand-sub-text">天工开物，枢衡定策')
    expect(html).toContain('class="brand-project"')
    expect(html).toContain('授信决策')
    expect(html).toContain('credit')
  })

  test('包含 Java 服务接入、项目隔离和独立日志开关说明', () => {
    const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>' })

    expect(html).toContain('href="#java-integration"')
    expect(html).toContain('业务端 → Java 服务 → 决策引擎')
    expect(html).toContain('project-code: &quot;credit&quot;')
    expect(html).toContain('trace-enabled: false')
    expect(html).toContain('log-report-enabled: false')
    expect(html).toContain('已关联的全局规则')
    expect(html).toContain('服务端审计')
    expect(html).toContain('ruleClient.execute(')
    expect(html).toContain('traceEnabled')
  })

  test('文档数据中的 script 闭合标签不会突破内联数据脚本', () => {
    const malicious = JSON.parse(JSON.stringify(doc))
    malicious.project.description = '</script><script>alert(1)</script>'

    const html = generateApiDocHtml(malicious, { logoSvg: '<svg></svg>' })

    expect(html).not.toContain('</script><script>alert(1)</script>')
    expect(html).toContain('\\u003c/script\\u003e')
  })

  test('拒绝非 SVG Logo 内容', () => {
    expect(() => generateApiDocHtml(doc, { logoSvg: '<img src=x>' })).toThrow('hengshucredit Logo')
  })

  test('不配置业务场景时只输出平台样例', () => {
    const withoutBusiness = JSON.parse(JSON.stringify(doc))
    withoutBusiness.rules[0].scenarios = []

    const html = generateApiDocHtml(withoutBusiness, { logoSvg: '<svg></svg>' })

    expect(html).toContain('200 / 执行成功')
    expect(html).not.toContain('风险拒绝')
    expect(html).not.toContain('REJECT')
  })

  test('内置字段树折叠交互且不依赖外部脚本', () => {
    const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>' })

    expect(html).toContain('data-field-toggle')
    expect(html).toContain("closest('[data-field-toggle]')")
    expect(html).toContain('aria-expanded')
    expect(html).not.toContain('<script src=')
  })

  test('接口以单页 Tab 切换并包含两侧拖拽栏', () => {
    const multiple = JSON.parse(JSON.stringify(doc))
    multiple.rules.push({
      id: 9,
      ruleCode: 'SECOND',
      ruleName: '第二接口',
      requestFields: [],
      responseFields: [],
      scenarios: []
    })

    const html = generateApiDocHtml(multiple, { logoSvg: '<svg></svg>' })

    expect(html).toContain('data-resize="nav"')
    expect(html).toContain('data-resize="runner"')
    expect(html).toContain('data-endpoint-nav="8"')
    expect(html).toContain('data-endpoint-nav="9"')
    expect((html.match(/endpoint-panel active/g) || [])).toHaveLength(1)
    expect(html).toContain('scrollIntoView')
  })

  test('完整文档内联编辑器运行时且不加载外部资源', () => {
    const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>' })

    expect(html).toContain('window.ApiDocEditors')
    expect(html).toContain('data-code-editor="runner-body"')
    expect(html).toContain('new FormData()')
    expect(html).not.toContain('monaco')
    expect(html).not.toContain('<script src=')
  })

  test('导出内嵌默认字体和已发布上传子字体，保留命名样式和品牌字体回退', async () => {
    const fetchFont = vi.fn(async url => {
      const uploaded = url.startsWith('/api/')
      return { ok: true, headers: new Headers(), blob: async () => new Blob([uploaded ? 'selected-face' : 'wOF2']) }
    })
    vi.stubGlobal('fetch', fetchFont)
    try {
      const font = await loadApiDocFont({ source: 'UPLOAD', assetId: 'saved-font', face: 2, instance: 3,
        coordinates: { wght: 760, BEVL: 40 }, previewUrl: 'blob:unsaved-preview' })
      const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>', font })
      const style = new DOMParser().parseFromString(html, 'text/html').getElementById('engine-document-font').textContent
      expect(fetchFont.mock.calls.map(([url]) => url)).toEqual([expect.stringMatching(/\/fonts\/font\.woff2$/), '/api/auth/console/brand/fonts/saved-font/2'])
      expect(style).toContain('data:font/woff2;base64,d09GMg==')
      expect(style).toContain('data:font/sfnt;base64,c2VsZWN0ZWQtZmFjZQ==')
      expect(style).toContain('--tianshu-font-family:"TianshuDocumentFont", "AlimamaFangYuanTiVF"')
      expect(style).toContain('--tianshu-font-variation:"wght" 760, "BEVL" 40')
      expect(style).not.toMatch(/blob:|\/api\//)
    } finally { vi.unstubAllGlobals() }
  })

  test('本机字体按名称匹配，缺字或未安装时有内嵌默认字体可回退', () => {
    const font = { font: { source: 'LOCAL', family: 'Example "Local"' }, defaultData: 'data:font/woff2;base64,d09GMg==' }
    const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>', font })
    const style = new DOMParser().parseFromString(html, 'text/html').getElementById('engine-document-font').textContent
    expect(style).toContain('src:local("Example \\"Local\\"")')
    expect(style).toContain('data:font/woff2;base64,d09GMg==')
    expect(style).toContain('font-variation-settings:' + DEFAULT_ENGINE_FONT_VARIATION)
    expect(style).toContain('--tianshu-font-variation:normal')
  })

  test('首选 WOFF2 或上传子字体不可读时，以内嵌的默认 TTF 完成导出', async () => {
    vi.stubGlobal('fetch', vi.fn(async url => url.endsWith('fonts/font.ttf')
      ? { ok: true, headers: new Headers(), blob: async () => new Blob(['ttf']) }
      : { ok: false }))
    try {
      const font = await loadApiDocFont({ source: 'UPLOAD', assetId: 'missing', face: 1 })
      const html = generateApiDocHtml(doc, { logoSvg: '<svg></svg>', font })
      const style = new DOMParser().parseFromString(html, 'text/html').getElementById('engine-document-font').textContent
      expect(font.uploadedData).toBeNull()
      expect(style).toContain('data:font/ttf;base64,dHRm')
      expect(style).toContain('--tianshu-font-variation:' + DEFAULT_ENGINE_FONT_VARIATION)
      expect(style).not.toContain('TianshuDocumentFont')
    } finally { vi.unstubAllGlobals() }
  })

  test('字体资源加载失败时导出返回错误', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: true, headers: new Headers({ 'Content-Type': 'text/html' }) })))
    try { await expect(loadApiDocFont()).rejects.toThrow('无法读取引擎字体') }
    finally { vi.unstubAllGlobals() }
  })

  test('导出文档沿用当前主题的模式和强调色', () => {
    const html = generateApiDocHtml(doc, {
      logoSvg: '<svg></svg>',
      theme: { ...DEFAULT_THEME_CONFIG, colorScheme: 'DARK', accentPreset: 'LIQUID_PURPLE' }
    })

    expect(html).toContain('color-scheme:dark')
    expect(html).toContain('--brand:#873FF2')
    expect(html).toContain('--bg:#101828')
    expect(html).toContain('--surface:#151D31')
    expect(html).toContain('--tianshu-scrollbar-thumb-vertical:#873FF2')
    expect(html).toContain('--tianshu-scrollbar-thumb-solid:#873FF2')
    expect(html).toContain('--tianshu-scrollbar-track:rgba(135, 63, 242, 0.12)')
  })

  test('离线页面使用直角，横向和纵向滚动条按当前渐变方向分别着色', () => {
    const html = generateApiDocHtml(doc, {
      logoSvg: '<svg></svg>',
      theme: { ...DEFAULT_THEME_CONFIG, accentMode: 'CUSTOM_GRADIENT', customGradientColors: ['#125DFF', '#E94FC7'] }
    })
    expect(html).toContain('*{box-sizing:border-box;border-radius:0}')
    expect(html).not.toMatch(/border-radius:\s*(?!0[;}])\S+/)
    expect(html).toContain('--tianshu-scrollbar-thumb:linear-gradient(90deg, #125DFF 0%, #E94FC7 100%)')
    expect(html).toContain('--tianshu-scrollbar-thumb-vertical:linear-gradient(180deg, #125DFF 0%, #E94FC7 100%)')
    expect(html).toContain('--tianshu-scrollbar-track:rgba(18, 93, 255, 0.08)')
  })
})
