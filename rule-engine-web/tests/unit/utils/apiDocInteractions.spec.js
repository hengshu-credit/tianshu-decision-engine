import { JSDOM, VirtualConsole } from 'jsdom'
import { generateApiDocHtml } from '@/utils/apiDoc'

const recoveryIds = ['getExecutionStatus', 'getExecutionResult', 'resumeExecution', 'getExternalCall']

const doc = {
  project: { id: 7, projectCode: 'credit', projectName: '接口交互验收' },
  authentications: [
    { authType: 'API_KEY', authName: 'API Key', parameterName: 'X-Partner-Key' },
    { authType: 'BASIC', authName: 'Basic' }
  ],
  experiments: [{ experimentCode: 'EXP', experimentName: '分流实验', inputFieldsAvailable: true, inputVariables: [{ varCode: 'amount', varType: 'INTEGER' }] }],
  rules: [
    { id: 8, ruleCode: 'RISK', ruleName: '风险决策', inputVariables: [{ varCode: 'customer.age', varType: 'INTEGER', exampleValue: 17 }], openApiEnabled: true, openApiContract: { requestMappings: [{ sourceType: 'BODY', sourcePath: '$.age', targetType: 'INTEGER', defaultValue: 18 }] } },
    { id: 9, ruleCode: 'SECOND', ruleName: '第二接口', inputVariables: [{ varCode: 'amount', varType: 'INTEGER', exampleValue: 100 }] }
  ]
}

describe('导出 API 文档真实脚本交互', () => {
  let dom
  let errors

  async function openDoc(data, hash = '') {
    errors = []
    const virtualConsole = new VirtualConsole()
    virtualConsole.on('jsdomError', error => errors.push(error.message))
    dom = new JSDOM(generateApiDocHtml(data, { logoSvg: '<svg></svg>' }), {
      url: 'https://docs.example.com/' + hash,
      runScripts: 'dangerously',
      virtualConsole,
      beforeParse(window) {
        window.HTMLElement.prototype.scrollIntoView = vi.fn()
        window.Headers = Headers
        window.fetch = vi.fn().mockResolvedValue(new Response('{"code":200,"data":{"success":true}}', {
          headers: { 'Content-Type': 'application/json' }
        }))
        window.navigator.clipboard = { writeText: vi.fn().mockResolvedValue(undefined) }
      }
    })
    await new Promise(resolve => dom.window.addEventListener('load', resolve, { once: true }))
  }

  beforeEach(() => openDoc(doc))
  afterEach(() => dom.window.close())

  test('没有已发布接口时默认展示接入说明，仍可切换章节和导出 OpenAPI', async () => {
    dom.window.close()
    await openDoc({ project: doc.project })
    const page = dom.window.document
    expect(page.querySelector('.guide-link').getAttribute('aria-current')).toBe('page')
    expect(page.querySelector('#guide').hidden).toBe(false)
    expect(page.querySelector('#overview').hidden).toBe(false)
    expect(page.querySelector('#overview [data-export-openapi]')).not.toBeNull()
    expect(page.querySelector('[data-guide-back]').hidden).toBe(true)
    expect([...page.querySelectorAll('[data-endpoint-nav]')].map(item => item.dataset.endpointNav)).toEqual(['checkReadiness', 'issueProjectToken', ...recoveryIds])
    expect(page.getElementById('runner-endpoint').value).toBe('checkReadiness')
    page.querySelector('.guide-tabs a[href="#authentication"]').click()
    expect(page.querySelector('#authentication').hidden).toBe(false)
    expect(errors).toEqual([])
  })

  test('可直接打开旧版说明锚点，浏览器回退恢复接口和调试栏', async () => {
    dom.window.close()
    await openDoc(doc, '#java-integration')
    const page = dom.window.document
    expect(page.querySelector('#guide').hidden).toBe(false)
    expect(page.querySelector('#java-integration').hidden).toBe(false)
    page.querySelector('[data-endpoint-nav="9"]').click()
    page.querySelector('.guide-link').click()
    dom.window.history.back()
    await vi.waitFor(() => expect(page.querySelector('.endpoint-panel.active')?.id).toBe('endpoint-SECOND'))
    expect(page.getElementById('runner-endpoint').value).toBe('9')
    expect(errors).toEqual([])
  })

  test('接入说明位于同级目录首项，规则、开放入口和实验均可查看说明并返回原接口', () => {
    const page = dom.window.document
    const nav = page.querySelector('.nav-link')
    expect(nav.textContent.trim()).toBe('接入说明')
    const order = ['checkReadiness', 'issueProjectToken', '8', '9', 'experiment:EXP', ...recoveryIds]
    expect([...nav.parentElement.querySelectorAll('[data-endpoint-nav]')].map(item => item.dataset.endpointNav)).toEqual(order)
    expect([...page.getElementById('runner-endpoint').options].map(item => item.value)).toEqual(order)
    const guide = page.getElementById('guide')
    expect(guide.hidden).toBe(true)
    expect(page.querySelector('.endpoint-panel.active').id).toBe('endpoint-RISK')

    for (const button of page.querySelectorAll('[data-endpoint-nav]')) {
      button.click()
      const panel = page.querySelector('.endpoint-panel.active')
      const links = panel.querySelectorAll('a[href="#overview"]')
      expect(links).toHaveLength(button.dataset.endpointNav === '8' ? 2 : 1)
      for (const link of links) {
        dom.window.ApiDocEditors.set('runner-body', '{"params":{"age":42}}')
        link.click()
        expect(guide.hidden).toBe(false)
        expect(page.querySelector('.endpoint-panel.active')).toBeNull()
        expect(page.querySelector('.nav-link.active')).toBe(nav)
        expect(page.querySelector('#guide > section:not([hidden])').id).toBe('overview')
        guide.querySelector('[data-guide-back]').click()
        expect(guide.hidden).toBe(true)
        expect(page.querySelector('.nav-link.active')).toBe(button)
        expect(page.querySelector('.endpoint-panel.active')).toBe(panel)
        expect(page.getElementById('runner-endpoint').value).toBe(button.dataset.endpointNav)
        expect(JSON.parse(page.getElementById('runner-body').value)).toEqual({ params: { age: 42 } })
      }
    }
    expect(errors).toEqual([])
  })

  test('正文锚点直达对应说明，切换调试接口时退出说明并更新目录', () => {
    const page = dom.window.document
    const guide = page.getElementById('guide')
    for (const id of ['authentication', 'execution-recovery']) {
      page.querySelector(`.endpoint-panel.active a[href="#${id}"]`).click()
      expect(guide.hidden).toBe(false)
      expect(guide.querySelector('section:not([hidden])').id).toBe(id)
      guide.querySelector('[data-guide-back]').click()
    }
    page.querySelector('.nav-link').click()
    for (const id of ['response-contract', 'java-integration', 'overview']) {
      guide.querySelector(`a[href="#${id}"]`).click()
      expect([...guide.querySelectorAll('section:not([hidden])')].map(item => item.id)).toEqual([id])
    }
    const select = page.getElementById('runner-endpoint')
    select.value = '9'
    select.dispatchEvent(new dom.window.Event('change'))
    expect(guide.hidden).toBe(true)
    expect(page.querySelector('.nav-link.active').dataset.endpointNav).toBe('9')
    expect(page.querySelector('.endpoint-panel.active').id).toBe('endpoint-SECOND')
    expect(errors).toEqual([])
  })

  test('字段树单击父行任一列可收放，保留子级状态且不影响其他表', () => {
    const page = dom.window.document
    const [request, response] = page.querySelectorAll('.endpoint-panel.active .field-tree')
    const parent = request.querySelector('[data-field-toggle="params"]')
    const child = request.querySelector('[data-field-toggle="params.customer"]')
    const leaf = request.querySelector('[data-field-row="params.customer.age"]')
    const row = child.closest('tr')
    for (const cell of row.cells) {
      cell.click()
      expect(leaf.hidden).toBe(true)
      row.querySelector('.field-name code').click()
      expect(leaf.hidden).toBe(false)
    }
    leaf.cells[0].click()
    expect(leaf.hidden).toBe(false)
    row.click()
    expect(leaf.hidden).toBe(true)
    expect(child.getAttribute('aria-expanded')).toBe('false')
    parent.click()
    expect(child.closest('tr').hidden).toBe(true)
    parent.click()
    expect(child.closest('tr').hidden).toBe(false)
    expect(leaf.hidden).toBe(true)
    child.click()
    expect(leaf.hidden).toBe(false)
    const all = request.querySelector('[data-field-all]')
    all.click()
    expect(leaf.hidden).toBe(true)
    expect(response.querySelector('tr[hidden]')).toBeNull()
    all.click()
    expect(request.querySelector('tr[hidden]')).toBeNull()
    expect(errors).toEqual([])
  })

  test('实验受理后沿用根追踪号查询和恢复，不会自动重发进件', async () => {
    const page = dom.window.document
    const select = page.getElementById('runner-entry')
    const selectEntry = value => { select.value = value; select.dispatchEvent(new dom.window.Event('change')) }
    const send = async (response, status, calls) => {
      dom.window.fetch.mockResolvedValueOnce(new Response(JSON.stringify(response), { status }))
      page.getElementById('runner-send').click()
      await vi.waitFor(() => expect(dom.window.fetch).toHaveBeenCalledTimes(calls))
      await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
      return dom.window.fetch.mock.calls[calls - 1]
    }
    // 选择同一项目的实验，使用实际 DOM 编辑器完成提交。
    page.querySelector('[data-endpoint-nav="experiment:EXP"]').click()
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/runtime/experiment/execute/EXP')
    dom.window.ApiDocEditors.set('runner-body', '{"requestKey":"order-70","params":{"amount":10}}')
    await send({ success: false, code: '400008', traceId: 'root-70' }, 202, 1)
    expect(page.getElementById('runner-status').textContent).toContain('结果尚未就绪')
    selectEntry('getExecutionStatus')
    expect(page.querySelector('.endpoint-panel.active').id).toBe('getExecutionStatus')
    expect(page.getElementById('runner-identifier').value).toBe('root-70')
    const [statusUrl, options] = await send({ success: true, data: { status: 'RUNNING' } }, 200, 2)
    expect(statusUrl).toMatch(/\/executions\/root-70$/)
    expect(options.method).toBe('GET')
    expect(options.body).toBeUndefined()
    selectEntry('resumeExecution')
    expect(page.querySelector('.nav-link.active').dataset.endpointNav).toBe('resumeExecution')
    const [url, resume] = await send({ success: true, data: { experimentTraceId: 'root-70' } }, 200, 3)
    expect(url).toMatch(/\/executions\/root-70\/resume$/)
    expect(resume.method).toBe('POST')
    expect(resume.body).toBeUndefined()
    page.querySelector('[data-body-type="json"]').click()
    const [withMode, override] = await send({ success: true, data: { experimentTraceId: 'root-70' } }, 200, 4)
    expect(withMode).toBe(url)
    expect(JSON.parse(override.body)).toEqual({ externalRecoveryMode: 'ORIGINAL_ONLY' })
    expect(errors).toEqual([])
  })

  test('恢复目录每一项都有独立文档，路径参数和代码示例可用，复制不混入按钮文字', async () => {
    const page = dom.window.document
    for (const id of recoveryIds) {
      page.querySelector('[data-endpoint-nav="' + id + '"]').click()
      const panel = page.querySelector('.endpoint-panel.active')
      expect(panel.id).toBe(id)
      expect(page.getElementById('runner-endpoint').value).toBe(id)
      expect(panel.querySelector('.path').textContent).toBe(page.getElementById('runner-path').textContent)
      expect(panel.querySelector('[data-field-row="' + (id === 'getExternalCall' ? 'callId' : 'traceId') + '"]')).not.toBeNull()
      const code = panel.querySelector('.tab-panel.active .sample-code')
      code.querySelector('.sample-copy').click()
      await vi.waitFor(() => expect(code.querySelector('.sample-copy').textContent).toBe('已复制'))
      const copied = dom.window.navigator.clipboard.writeText.mock.calls.at(-1)[0]
      expect(copied).toBe(code.querySelector('pre code').textContent)
      expect(copied).toContain(id === 'resumeExecution' ? 'curl -X POST' : 'curl -X GET')
      expect(copied).not.toContain('--data-binary')
      expect(copied).not.toContain('复制代码')
    }
    expect(page.querySelectorAll('.content pre > code').length).toBe(page.querySelectorAll('.sample-copy').length)
    expect(dom.window.fetch).not.toHaveBeenCalled()
    expect(errors).toEqual([])
  })

  test('大报文按原文复制且不会创建海量高亮节点，后续小响应仍格式化', async () => {
    const page = dom.window.document
    const editor = page.getElementById('runner-body')
    const body = JSON.stringify({ params: { list: Array(30000).fill(123) } })
    dom.window.ApiDocEditors.set('runner-body', body)
    expect(editor.classList.contains('is-plain')).toBe(true)
    const raw = JSON.stringify({ success: true, data: { traceId: 'root-1', traces: Array(12000).fill({ elapsed: 1 }) } })
    dom.window.fetch.mockResolvedValueOnce(new Response(raw))
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
    expect(dom.window.fetch.mock.calls[0][1].body).toBe(body)
    const output = page.getElementById('runner-response-body')
    expect(output.textContent).toBe(raw.slice(0, 32768))
    expect(output.childElementCount).toBe(0)
    expect(page.getElementById('runner-preview-note').hidden).toBe(false)
    page.getElementById('runner-copy-response').click()
    await vi.waitFor(() => expect(dom.window.navigator.clipboard.writeText).toHaveBeenCalledWith(raw))
    page.querySelector('[data-endpoint-nav="getExecutionStatus"]').click()
    expect(page.getElementById('runner-identifier').value).toBe('root-1')
    expect(page.getElementById('runner-preview-note').hidden).toBe(true)
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(output.querySelector('.code-token-key')).not.toBeNull())
  })

  test('目录支持名称和编码搜索，清空恢复所有接口且无结果时给出提示', () => {
    const page = dom.window.document
    const search = page.getElementById('endpoint-search')
    const filter = value => { search.value = value; search.dispatchEvent(new dom.window.Event('input')) }
    filter('risk')
    expect(page.querySelector('[data-endpoint-nav="8"]').hidden).toBe(false)
    expect(page.querySelector('[data-endpoint-nav="9"]').hidden).toBe(true)
    filter('第二')
    expect(page.querySelector('[data-endpoint-nav="9"]').hidden).toBe(false)
    filter('不存在的接口')
    expect(page.getElementById('endpoint-search-empty').hidden).toBe(false)
    expect(page.querySelector('.guide-link').hidden).toBe(false)
    filter('')
    expect([...page.querySelectorAll('[data-endpoint-nav]')].every(link => !link.hidden)).toBe(true)
    expect(page.getElementById('endpoint-search-empty').hidden).toBe(true)
  })

  test('两种执行入口的代码页签独立，调试入口与 Body、cURL 保持一致', async () => {
    const page = dom.window.document
    const ids = [...page.querySelectorAll('[id]')].map(element => element.id)
    expect(new Set(ids).size).toBe(ids.length)
    page.querySelector('[data-tab-target="code-RISK-open-0-python"]').click()
    expect(page.getElementById('code-RISK-open-0-python').classList.contains('active')).toBe(true)
    expect(page.getElementById('code-RISK-sync-0-shell').classList.contains('active')).toBe(true)
    expect(page.getElementById('runner-body-panel').classList.contains('active')).toBe(true)
    const entry = page.getElementById('runner-entry')
    entry.value = 'open'
    entry.dispatchEvent(new dom.window.Event('change'))
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/openapi/RISK')
    expect(JSON.parse(page.getElementById('runner-body').value)).toEqual({ age: 18 })
    page.getElementById('runner-copy-curl').click()
    await vi.waitFor(() => expect(dom.window.navigator.clipboard.writeText).toHaveBeenCalled())
    const curl = dom.window.navigator.clipboard.writeText.mock.calls[0][0]
    expect(curl).toContain('/api/rule/openapi/RISK')
    expect(curl).toContain('"age": 18')
    expect(curl).not.toContain('clientAppName')
    page.querySelector('[data-endpoint-nav="9"]').click()
    expect(entry.value).toBe('sync')
    expect(entry.querySelector('[value="open"]').disabled).toBe(true)
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/sync/execute/SECOND')
    expect(JSON.parse(page.getElementById('runner-body').value).params).toEqual({ amount: 100 })
  })

  test('完整 HTML 启动无脚本异常，页签和接口按钮均能切换内容', () => {
    expect(errors).toEqual([])
    const page = dom.window.document
    expect(dom.window.ApiDocEditors).toBeDefined()
    page.querySelector('[data-tab-target="auth-1"]').click()
    expect(page.getElementById('auth-1').classList.contains('active')).toBe(true)
    expect(page.getElementById('auth-0').classList.contains('active')).toBe(false)
    page.querySelector('[data-endpoint-nav="9"]').click()
    expect(page.querySelector('.endpoint-panel.active').id).toBe('endpoint-SECOND')
    expect(page.getElementById('runner-endpoint').value).toBe('9')
    expect(JSON.parse(page.getElementById('runner-body').value).params).toEqual({ amount: 100 })
    expect(errors).toEqual([])
  })

  test('桌面调试栏关闭后释放空间，URL 旁的调试按钮可重新打开并保留同一入口内容', () => {
    const page = dom.window.document
    const button = page.querySelector('.endpoint-panel.active .endpoint-head [data-debug-entry="sync"]')
    dom.window.ApiDocEditors.set('runner-body', '{"age":22}')
    page.getElementById('runner-close').click()
    expect(dom.window.getComputedStyle(page.getElementById('online-runner')).display).toBe('none')
    expect(dom.window.getComputedStyle(button).display).not.toBe('none')
    expect(dom.window.getComputedStyle(button).position).not.toBe('fixed')
    button.click()
    expect(dom.window.getComputedStyle(page.getElementById('online-runner')).display).not.toBe('none')
    expect(dom.window.getComputedStyle(button).display).toBe('none')
    expect(page.getElementById('runner-body').value).toBe('{"age":22}')
    expect(page.activeElement.id).toBe('runner-close')
  })

  test('同一规则不同 URL 及实验的调试按钮选择对应方法、路径和请求体，不会自动发送', () => {
    const page = dom.window.document
    const open = entry => {
      page.getElementById('runner-close').click()
      page.querySelector(`.endpoint-panel.active [data-debug-entry="${entry}"]`).click()
      expect(page.getElementById('runner-entry').value).toBe(entry)
      return JSON.parse(page.getElementById('runner-body').value)
    }
    expect(open('open')).toEqual({ age: 18 })
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/openapi/RISK')
    expect(open('sync').params.customer.age).toBe(17)
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/sync/execute/RISK')
    page.querySelector('[data-endpoint-nav="experiment:EXP"]').click()
    expect(open('experiment').requestKey).toMatch(/^doc-/)
    expect(page.getElementById('runner-path').textContent).toBe('/api/rule/runtime/experiment/execute/EXP')
    expect(dom.window.fetch).not.toHaveBeenCalled()
    expect(errors).toEqual([])
  })

  test('换令牌只用基础凭据，健康检查不带凭据和请求体，网页响应不会误判为就绪', async () => {
    const page = dom.window.document
    const send = async (response, count) => {
      dom.window.fetch.mockResolvedValueOnce(new Response(response))
      page.getElementById('runner-send').click()
      await vi.waitFor(() => expect(dom.window.fetch).toHaveBeenCalledTimes(count))
      await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
      return dom.window.fetch.mock.calls[count - 1]
    }
    const auth = page.getElementById('runner-auth')
    auth.value = '2'
    auth.dispatchEvent(new dom.window.Event('change'))
    page.querySelector('[data-endpoint-nav="issueProjectToken"]').click()
    expect(auth.value).toBe('0')
    expect(auth.options[2].disabled).toBe(true)
    page.getElementById('credential-apiKey').value = 'example-key'
    const [tokenUrl, token] = await send('{"success":true,"data":{"accessToken":"sample"}}', 1)
    expect(tokenUrl).toBe('https://api.example.com/api/rule/auth/token')
    expect(token.method).toBe('POST')
    expect(token.headers.get('X-Partner-Key')).toBe('example-key')
    expect(token.body).toBeUndefined()
    page.querySelector('[data-endpoint-nav="checkReadiness"]').click()
    expect(page.getElementById('runner-response-body').textContent).toBe('—')
    expect(auth.parentElement.hidden).toBe(true)
    const [url, health] = await send('<html>console</html>', 2)
    expect(url).toBe('https://api.example.com/actuator/health/readiness')
    expect(health.method).toBe('GET')
    expect(health.credentials).toBe('omit')
    expect([...health.headers]).toEqual([])
    expect(health.body).toBeUndefined()
    expect(page.getElementById('runner-status').textContent).toContain('核对内网地址')
    await send('{"status":"UP"}', 3)
    expect(page.getElementById('runner-status').textContent).toBe('服务已就绪')
    expect(page.querySelector('#runner-response-body .code-token-key').textContent).toBe('"status"')
    expect(errors).toEqual([])
  })

  test('准备请求时立即防止重复发送，取消后不会继续请求', async () => {
    const page = dom.window.document
    const send = page.getElementById('runner-send')
    send.click()
    expect(send.disabled).toBe(true)
    expect(page.getElementById('runner-cancel').disabled).toBe(false)
    send.click()
    page.getElementById('runner-cancel').click()
    await vi.waitFor(() => expect(send.disabled).toBe(false))
    expect(dom.window.fetch).not.toHaveBeenCalled()
    expect(page.getElementById('runner-status').textContent).toBe('请求已取消')
  })

  test('发送后展示响应并能复制，取消只中止当前请求', async () => {
    const page = dom.window.document
    page.getElementById('runner-base-url').value = 'localhost:8080/gateway'
    page.getElementById('credential-apiKey').value = 'test-key'
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(page.getElementById('runner-status').textContent).toBe('请求完成'))
    const [url, options] = dom.window.fetch.mock.calls[0]
    expect(url).toBe('http://localhost:8080/gateway/api/rule/sync/execute/RISK')
    expect(options.headers.get('X-Partner-Key')).toBe('test-key')
    expect(JSON.parse(options.body).params).toEqual({ customer: { age: 17 } })
    page.getElementById('runner-copy-response').click()
    await vi.waitFor(() => expect(dom.window.navigator.clipboard.writeText).toHaveBeenCalledWith(JSON.stringify({ code: 200, data: { success: true } }, null, 2)))

    dom.window.fetch.mockImplementationOnce((url, options) => new Promise((resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(new dom.window.DOMException('Cancelled', 'AbortError')))
    }))
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(dom.window.fetch).toHaveBeenCalledTimes(2))
    page.getElementById('runner-cancel').click()
    await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
    expect(dom.window.fetch.mock.calls[1][1].signal.aborted).toBe(true)
    expect(page.getElementById('runner-status').textContent).toBe('请求已取消')
  })

  test('参数页签、Body 类型、表单增删、编辑器格式化与重置均实际生效', () => {
    const page = dom.window.document
    page.querySelector('[data-runner-tab="body"]').click()
    expect(page.getElementById('runner-body-panel').classList.contains('active')).toBe(true)
    expect(page.getElementById('runner-query-panel')).toBeNull()
    expect(page.getElementById('runner-header-panel').classList.contains('active')).toBe(false)
    const body = page.getElementById('runner-body')
    body.value = '{"test":true}'
    body.dispatchEvent(new dom.window.Event('input', { bubbles: true }))
    page.querySelector('[data-editor-format="runner-body"]').click()
    expect(body.value).toBe('{\n  "test": true\n}')
    page.querySelector('[data-editor-reset="runner-body"]').click()
    expect(JSON.parse(body.value).params).toEqual({ customer: { age: 17 } })

    page.querySelector('[data-body-type="form-data"]').click()
    expect(page.querySelector('[data-body-panel="form-data"]').classList.contains('active')).toBe(true)
    const before = page.querySelectorAll('[data-form-row]').length
    page.getElementById('runner-form-data-add').click()
    expect(page.querySelectorAll('[data-form-row]')).toHaveLength(before + 1)
    page.querySelector('[data-form-row]:last-child [data-form-row-delete]').click()
    expect(page.querySelectorAll('[data-form-row]')).toHaveLength(before)
    page.querySelector('[data-body-type="none"]').click()
    expect(page.querySelector('[data-body-panel="none"]').classList.contains('active')).toBe(true)
    expect(errors).toEqual([])
  })

  test('复制 cURL 包含当前参数且不会发送请求，剪贴板受限时有明确提示', async () => {
    const page = dom.window.document
    page.getElementById('runner-use-page-origin').click()
    expect(page.getElementById('runner-base-url').value).toBe('https://docs.example.com')
    dom.window.ApiDocEditors.set('runner-headers', 'X-Customer=sample')
    page.getElementById('runner-copy-curl').click()
    await vi.waitFor(() => expect(dom.window.navigator.clipboard.writeText).toHaveBeenCalled())
    const command = dom.window.navigator.clipboard.writeText.mock.calls[0][0]
    expect(command).toContain("https://docs.example.com/api/rule/sync/execute/RISK'")
    expect(command).toContain('x-customer: sample')
    expect(command).toContain('--data-binary')
    expect(command).toContain('"age": 17')
    expect(dom.window.fetch).not.toHaveBeenCalled()

    dom.window.navigator.clipboard.writeText.mockRejectedValue(new Error('denied'))
    page.execCommand = vi.fn().mockReturnValue(false)
    page.getElementById('runner-copy-curl').click()
    await vi.waitFor(() => expect(page.getElementById('runner-status').textContent).toContain('请手动复制'))
    expect(page.execCommand).toHaveBeenCalledWith('copy')
    expect(page.querySelectorAll('textarea')).toHaveLength(2)
  })

  test('只在调用方选择 Query API Key 鉴权时自动携带指定键，恢复策略始终只放 Body', async () => {
    dom.window.close()
    await openDoc({ ...doc, authentications: [{ authType: 'API_KEY', placement: 'QUERY', parameterName: 'partner' }] })
    const page = dom.window.document
    page.getElementById('credential-apiKey').value = 'sample'
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(dom.window.fetch).toHaveBeenCalledOnce())
    const [url, options] = dom.window.fetch.mock.calls[0]
    expect(new URL(url).search).toBe('?partner=sample')
    expect(JSON.parse(options.body).externalRecoveryMode).toBe('ORIGINAL_ONLY')
    expect(page.querySelector('[data-runner-tab="query"]')).toBeNull()
  })

  test('错误参数不会发请求且发送按钮恢复，网络失败不会残留旧响应', async () => {
    const page = dom.window.document
    dom.window.ApiDocEditors.set('runner-body', '{bad json')
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
    expect(page.getElementById('runner-status').textContent).toBe('请求 Body 不是有效 JSON')
    expect(dom.window.fetch).not.toHaveBeenCalled()
    dom.window.ApiDocEditors.set('runner-body', '{}')
    dom.window.fetch.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    page.getElementById('runner-response-body').textContent = '旧响应'
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(page.getElementById('runner-status').textContent).toContain('网络请求失败'))
    expect(page.getElementById('runner-response-body').textContent).toBe('—')
    expect(page.getElementById('runner-cancel').disabled).toBe(true)
  })

  test('超时中止请求并恢复按钮，超时上限与输入框约定一致', async () => {
    const page = dom.window.document
    let expire
    const timer = vi.spyOn(dom.window, 'setTimeout').mockImplementation(callback => { expire = callback; return 1 })
    dom.window.fetch.mockImplementationOnce((url, options) => new Promise((resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(new dom.window.DOMException('Timeout', 'AbortError')))
    }))
    page.getElementById('runner-timeout').value = '999999'
    page.getElementById('runner-send').click()
    await vi.waitFor(() => expect(dom.window.fetch).toHaveBeenCalled())
    expect(timer).toHaveBeenCalledWith(expect.any(Function), 180000)
    expire()
    await vi.waitFor(() => expect(page.getElementById('runner-send').disabled).toBe(false))
    expect(page.getElementById('runner-status').textContent).toBe('请求超时')
    expect(page.getElementById('runner-connection-help').textContent).toContain('请求超时')
    expect(page.getElementById('runner-cancel').disabled).toBe(true)
  })

  test('离线 Mock 按场景切换成对请求与响应，保留编辑中的正文且不发送请求', async () => {
    dom.window.close()
    await openDoc({ ...doc, rules: [{ ...doc.rules[0], scenarios: [
      { scenarioName: '拒绝', requestJson: '{"params":{"age":15}}', responseJson: '{"code":"000000","data":{"result":"拒绝"}}' }
    ] }] })
    const page = dom.window.document
    const picker = page.getElementById('runner-mock-scenario')
    page.querySelector('#runner-mock summary').click()
    picker.selectedIndex = [...picker.options].findIndex(option => option.text.includes('拒绝'))
    picker.dispatchEvent(new dom.window.Event('change'))
    expect(JSON.parse(page.querySelector('#runner-mock-request code').textContent).params.age).toBe(15)
    expect(JSON.parse(page.getElementById('runner-mock-response').textContent).data.result).toBe('拒绝')
    expect(JSON.parse(page.getElementById('runner-body').value).params.customer.age).toBe(17)
    page.querySelector('[data-endpoint-nav="checkReadiness"]').click()
    expect(page.getElementById('runner-mock-request').hidden).toBe(true)
    expect(JSON.parse(page.getElementById('runner-mock-response').textContent)).toEqual({ status: 'UP' })
    expect(dom.window.fetch).not.toHaveBeenCalled()
    expect(errors).toEqual([])
  })

  test('OpenAPI 按钮下载当前项目的 JSON 文件', async () => {
    const page = dom.window.document
    const createUrl = vi.fn().mockReturnValue('blob:api-doc')
    dom.window.URL.createObjectURL = createUrl
    dom.window.URL.revokeObjectURL = vi.fn()
    let download
    page.addEventListener('click', event => {
      if (event.target.tagName === 'A') {
        download = { name: event.target.download, href: event.target.href }
        event.preventDefault()
      }
    }, true)
    page.getElementById('runner-base-url').value = 'localhost:9090/risk/?token=private-key#secret'
    page.querySelector('[data-export-openapi]').click()
    expect(download).toEqual({ name: 'credit-openapi.json', href: 'blob:api-doc' })
    const reader = new dom.window.FileReader()
    const content = new Promise(resolve => { reader.onload = () => resolve(reader.result) })
    reader.readAsText(createUrl.mock.calls[0][0])
    const exported = JSON.parse(await content)
    expect(exported.openapi).toBe('3.1.0')
    expect(exported.servers).toEqual([{ url: 'http://localhost:9090/risk' }])
    expect(await content).not.toContain('private-key')
    expect(Object.keys(exported.paths)).toEqual([
      '/api/rule/sync/execute/RISK', '/api/rule/openapi/RISK', '/api/rule/sync/execute/SECOND',
      '/api/rule/runtime/experiment/execute/EXP', '/api/rule/runtime/executions/{traceId}', '/api/rule/runtime/executions/{traceId}/result',
      '/api/rule/runtime/executions/{traceId}/resume', '/api/rule/runtime/external-calls/{callId}', '/api/rule/auth/token',
      '/actuator/health/readiness'
    ])
    expect(exported.paths['/actuator/health/readiness'].get.security).toEqual([])
    await vi.waitFor(() => expect(dom.window.URL.revokeObjectURL).toHaveBeenCalledWith('blob:api-doc'))
    expect(errors).toEqual([])
  })
})
