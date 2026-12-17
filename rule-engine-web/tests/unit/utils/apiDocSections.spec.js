import {
  buildEndpointScenarios,
  renderAuthentication,
  renderResponseContract,
  renderRuleEndpoint
} from '@/utils/apiDoc/sections'

describe('API 文档内容区块', () => {
  test('鉴权 Tab 使用已配置的 API Key 位置且不包含凭据', () => {
    const html = renderAuthentication({
      authentications: [{
        authName: '合作方 Key',
        authType: 'API_KEY',
        placement: 'HEADER',
        parameterName: 'X-Partner-Key',
        tokenTtlSeconds: 7200,
        tokenGraceSeconds: 600
      }]
    })

    expect(html).toContain('X-Partner-Key')
    expect(html).toContain('&lt;API_KEY&gt;')
    expect(html).toContain('仅为示例')
    expect(html).not.toContain('secretMasked')
  })

  test('平台场景自动生成，业务场景保持显式配置', () => {
    const scenarios = buildEndpointScenarios({ ruleCode: 'RISK', scenarios: [] })

    expect(scenarios.map(item => item.title)).toContain('200 / 执行成功')
    expect(scenarios.map(item => item.title)).toContain('422 / 规则执行失败')
    expect(scenarios.map(item => item.title)).toContain('401 / 鉴权失败')
    expect(scenarios.map(item => item.title)).toContain('404 / 规则不存在')
    expect(scenarios.some(item => item.kind === 'BUSINESS')).toBe(false)
  })

  test('用户选择的业务场景按已保存内容追加', () => {
    const scenarios = buildEndpointScenarios({
      scenarios: [{
        scenarioName: '风险拒绝',
        outerCode: 200,
        businessCode: 'REJECT',
        requestJson: '{"params":{"age":17}}',
        responseJson: '{"code":200,"data":{"result":{"code":"REJECT"}}}'
      }]
    })

    const business = scenarios.find(item => item.kind === 'BUSINESS')
    expect(business.title).toBe('200 / 风险拒绝 / REJECT')
    expect(business.requestJson).toBe('{"params":{"age":17}}')
    expect(business.responseJson).toBe('{"code":200,"data":{"result":{"code":"REJECT"}}}')
  })

  test('未配置业务 code 时场景标题不虚构 code', () => {
    const scenarios = buildEndpointScenarios({
      scenarios: [{
        scenarioName: '人工复核',
        outerCode: 200,
        requestJson: '{}',
        responseJson: '{}'
      }]
    })

    expect(scenarios.find(item => item.kind === 'BUSINESS').title).toBe('200 / 人工复核')
  })

  test('通用响应约定只需判断平台成功码并区分业务决策', () => {
    const html = renderResponseContract()

    expect(html).toContain('通用响应约定与码表')
    expect(html).toContain('401')
    expect(html).toContain('000000')
    expect(html).toContain('业务通过、拒绝或复核')
    expect(html).toContain('400006')
    expect(html).toContain('artifactDigest')
  })

  test('接口请求体和响应体使用可折叠树形字段表', () => {
    const html = renderRuleEndpoint({
      ruleCode: 'RISK',
      requestFields: [{ path: 'params.customer.age', type: 'INTEGER', label: '年龄' }],
      responseFields: [{ path: 'data.result.decision', type: 'STRING', label: '决策结果' }]
    }, [])

    expect(html).toContain('data-field-toggle="params"')
    expect(html).toContain('data-field-toggle="data"')
    expect(html).toContain('--field-depth:2')
    expect(html).toContain('实际执行制品摘要')
  })

  test('仅突出必填列中的“是”，覆盖固定请求头、嵌套字段、响应及开放契约', () => {
    const root = document.createElement('div')
    root.innerHTML = renderRuleEndpoint({
      ruleCode: 'RISK',
      requestFields: [{ path: 'params.customer.age', required: true }],
      openApiEnabled: true,
      openApiHeaderFields: [{ name: 'X-Auth-Code', required: true }],
      openApiRequestFields: [{ path: 'amount', required: false, exampleValue: '是' }]
    }, [])

    const marked = [...root.querySelectorAll('td.field-required')]
    expect(marked.map(cell => cell.parentElement.cells[0].textContent)).toEqual([
      'Content-Type', '鉴权字段', 'params', 'age', 'code', 'message', 'success', 'success',
      'X-Auth-Code', 'code', 'message', 'success'
    ])
    expect(marked.every(cell => cell.textContent === '是')).toBe(true)
    const optional = root.querySelector('[data-field-row="amount"]')
    expect(optional.cells[2].textContent).toBe('否')
    expect(optional.querySelector('.field-required')).toBeNull()
  })

  test('启用 OpenAPI 时保留普通执行区块并追加 OpenAPI 区块', () => {
    const html = renderRuleEndpoint({
      ruleCode: 'OPEN_RULE',
      openApiEnabled: true,
      requestFields: [{ path: 'params.age', type: 'INTEGER' }],
      openApiRequestFields: [{ path: 'customer.age', type: 'INTEGER', required: true }],
      responseFields: []
    }, [])

    expect(html).toContain('/api/rule/sync/execute/OPEN_RULE')
    expect(html).toContain('/api/rule/openapi/OPEN_RULE')
    expect(html).toContain('OpenAPI 契约执行入口')
  })
})
