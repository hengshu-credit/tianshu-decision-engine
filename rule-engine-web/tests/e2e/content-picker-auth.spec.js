const { expect, test } = require('@playwright/test')
const { fillCodeInput, readCodeInput } = require('./support/codeInput.cjs')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')

test('接口测试的风险和鉴权提示与下一项保留间距', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: createDetailApiData()
  })
  await page.goto(`${origin}/#/datasource/api/22?projectId=1`)
  const panel = page.getByRole('tabpanel', { name: '接口测试', exact: true })
  for (const mode of ['Bearer', 'Token接口']) {
    await page.getByRole('tab', { name: '接口鉴权', exact: true }).click()
    await page.locator('.el-select:visible').filter({ has: page.getByRole('combobox', { name: '接口鉴权', exact: true }) }).click()
    await page.getByRole('option', { name: mode, exact: true }).click()
    await page.getByRole('tab', { name: '接口测试', exact: true }).click()
    const alerts = panel.getByRole('alert')
    await expect(alerts).toHaveCount(mode === 'Bearer' ? 2 : 1)
    for (const width of [1440, 680]) {
      await page.setViewportSize({ width, height: 900 })
      for (const alert of await alerts.all()) {
        await expect(alert).toBeVisible()
        const gap = await alert.evaluate(el => el.nextElementSibling.getBoundingClientRect().top - el.getBoundingClientRect().bottom)
        expect(gap).toBeGreaterThanOrEqual(12)
      }
    }
  }
  assertClean()
})

async function chooseReference(page, input, keyword) {
  await input.click()
  const picker = page.locator('.fp-panel:visible')
  await picker.getByRole('textbox', { name: '搜索内容名称或编码' }).fill(keyword)
  await picker.locator('.fp-row').filter({ hasText: keyword }).last().dblclick()
}

async function typeMonaco(page, editor, text) {
  await editor.locator('.view-lines').click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.press('Control+Shift+End')
  await page.keyboard.press('Backspace')
  await page.keyboard.insertText(text)
  await expect(editor.getByRole('textbox')).toHaveValue(text)
}

// Monaco 会把跨行的名称拆成多个 span。按源码区间拼回各次引用，仍逐项核对数量、顺序和完整文案。
async function expectReferenceNames(editor, expected) {
  const fragments = editor.locator('.view-lines .content-ref__name')
  await expect.poll(() => fragments.evaluateAll(nodes => {
    const names = new Map()
    for (const node of nodes) {
      const range = [...node.classList].find(name => /^content-ref__range-\d+-\d+$/.test(name))
      if (!range) throw new Error('引用名称缺少源码区间')
      names.set(range, (names.get(range) || '') + node.textContent)
    }
    return [...names.values()].map(name => name.replace(/\s+/g, ' ').trim())
  })).toEqual(expected)
}

test('外数脚本分别渲染真实的请求、响应和 Token 上下文，切换后可继续编辑和撤销', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: createDetailApiData(),
  })
  await page.goto(origin + '/#/datasource/api/22?projectId=1')
  await page.getByRole('button', { name: /高级能力/ }).click()
  await page.getByRole('tab', { name: '脚本处理' }).click()
  const request = page.locator('.el-form-item').filter({ hasText: /^请求前置脚本/ })
  const response = page.locator('.el-form-item').filter({ hasText: /^响应后置脚本/ })
  async function enter(editor, script) {
    await editor.locator('.view-lines').click()
    await page.keyboard.press('Control+a')
    await page.keyboard.insertText(script)
  }
  const script = 'apiMd5(requestId)'
  await enter(request, script)
  await expectReferenceNames(request, ['MD5 摘要', '请求标识'])
  await page.keyboard.press('Control+Home')
  await page.keyboard.insertText('!')
  const toggle = request.getByRole('switch', { name: '显示引用名称与版本' })
  await toggle.press('Space')
  await expect(request.locator('.content-ref__metadata')).toHaveCount(0)
  await expect(request.locator('.view-lines')).toContainText('!' + script)
  await toggle.press('Space')
  await request.getByRole('textbox').focus()
  const source = () => page.evaluate(() => window.monaco.editor.getModels().find(model => model.getValue().includes('apiMd5(requestId)'))?.getValue())
  await expect.poll(source).toBe('!' + script)
  await page.keyboard.press('Control+z')
  await expect.poll(source).toBe(script)

  await enter(response, 'strLength(rawBody) + httpStatus + requestId')
  await expectReferenceNames(response, ['字符串长度', '原始响应文本', 'HTTP 状态码'])
  await page.getByRole('button', { name: /业务配置/ }).click()
  await page.getByRole('tab', { name: '接口鉴权', exact: true }).click()
  await page.locator('.el-select:visible').filter({ has: page.getByRole('combobox', { name: '接口鉴权', exact: true }) }).click()
  await page.getByRole('option', { name: 'Token接口', exact: true }).click()
  await page.getByText('Token 响应处理脚本', { exact: true }).click()
  const token = page.locator('.api-auth-editor:visible .el-collapse-item').filter({ hasText: 'Token 响应处理脚本' })
  await enter(token, 'return jsonParse(rawBody); // state')
  await expectReferenceNames(token, ['JSON 文本解析', '原始响应文本'])
  await token.getByRole('switch', { name: '显示引用名称与版本' }).press('Space')
  await expect(token.locator('.content-ref__metadata')).toHaveCount(0)
  assertClean()
})

test('步骤 Token 地址更新保留未完成字段，完成配置后可提交预览', async ({ page }) => {
  const data = createDetailApiData()
  const api = data.get('/api/rule/datasource/api-config/22')
  api.requestMode = 'ASYNC'
  api.executionConfig = JSON.stringify({ version: 2, requestFields: [], steps: [{
    id: 'submit', type: 'HTTP', endpointUrl: '/submit', requestMethod: 'POST', requestFields: [], authMode: 'TOKEN_API',
    authApiConfig: JSON.stringify({ tokenUrl: '/token', headers: {}, body: { known: { kind: 'LITERAL', valueType: 'STRING', value: 'kept' } } })
  }] })
  let preview
  data.set('POST /api/rule/datasource/api-config/22/request-preview', ({ request }) => { preview = request.postDataJSON(); return { networkCalled: false } })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  const auth = page.locator('.api-execution-editor:visible .api-auth-editor')
  const body = auth.locator('section[aria-label="鉴权请求体"]')
  await body.getByRole('button', { name: '添加配置项', exact: true }).click()
  await body.getByRole('textbox', { name: '配置路径', exact: true }).last().fill('client_secret')
  await auth.locator('.el-form-item').filter({ hasText: /^Token 地址/ }).getByRole('textbox').fill('/token-v2')
  await expect(body.getByRole('textbox', { name: '配置路径', exact: true })).toHaveCount(2)
  await page.getByRole('tab', { name: '接口测试', exact: true }).click()
  await expect(page.getByRole('tab', { name: '多步链路', exact: true })).toHaveAttribute('aria-selected', 'true')
  await body.locator('.api-value-editor input').last().click()
  const picker = page.locator('.fp-panel:visible')
  await picker.getByRole('button', { name: '输入阈值', exact: true }).click()
  await picker.getByRole('textbox', { name: /^阈值内容/ }).fill('test-only-value')
  await expect(picker.getByRole('button', { name: '应用阈值', exact: true })).toBeInViewport()
  await picker.getByRole('button', { name: '应用阈值', exact: true }).click()
  await page.getByRole('tab', { name: '接口测试', exact: true }).click()
  await page.getByRole('button', { name: '生成请求预览', exact: true }).click()
  await expect.poll(() => preview).toBeTruthy()
  const saved = JSON.parse(JSON.parse(preview.config.executionConfig).steps[0].authApiConfig)
  expect(saved.tokenUrl).toBe('/token-v2')
  expect(saved.body.client_secret).toMatchObject({ kind: 'LITERAL', value: 'test-only-value' })
  expect(saved.body.known.value).toBe('kept')
  assertClean()
})

test('步骤请求导入自己的样例并选择特殊路径，保存刷新后保持独立', async ({ page }) => {
  const data = createDetailApiData()
  const api = data.get('/api/rule/datasource/api-config/22')
  api.requestMode = 'ASYNC'
  api.executionConfig = JSON.stringify({ version: 2, requestSample: { RootOnly: '' }, requestFields: [], steps: [
    { id: 'submit', type: 'HTTP', endpointUrl: '/submit', requestMethod: 'POST', authMode: 'NONE', requestFields: [{ id: 'mobile', location: 'JSON', path: '', value: { kind: 'LITERAL', valueType: 'STRING', value: 'configured-value' } }] },
    { id: 'poll', type: 'HTTP', endpointUrl: '/poll', requestMethod: 'GET', authMode: 'NONE', requestFields: [], requestSample: { OrderId: '' } }
  ] })
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => { saved = JSON.parse(request.postDataJSON().snapshotJson); Object.assign(api, saved); return { resourceId: 22, resourceType: 'EXTERNAL_API', state: 'DRAFT' } })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  const step = page.locator('.api-workflow-step[data-step-id="submit"]')
  await step.getByText('本步骤请求样例与字段目录', { exact: true }).click()
  await fillCodeInput(page, step, '请求 JSON 样例', '{"Mobile.Number":"sample-only","Customer":{"Age":18}}')
  await step.getByRole('button', { name: '导入请求字段目录', exact: true }).click()
  await chooseReference(page, step.locator('.api-parameter-fields .protocol-path-picker input').first(), '["Mobile.Number"]')
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect.poll(() => saved).toBeTruthy()
  const spec = JSON.parse(saved.executionConfig)
  expect(spec.steps[0].requestFields[0]).toMatchObject({ path: '["Mobile.Number"]', value: { kind: 'LITERAL', value: 'configured-value' } })
  expect(spec.steps[1].requestSample).toEqual({ OrderId: '' })
  expect(spec.requestSample).toEqual({ RootOnly: '' })
  await page.reload()
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  await expect(step.locator('.api-parameter-fields .protocol-path-picker input').first()).toHaveValue('["Mobile.Number"]')
  assertClean()
})

test('切换外数具名样例和固定用例时只更新对应 ID 的输入', async ({ page }) => {
  const data = createDetailApiData()
  const route = '/api/rule/datasource/api-config/22'
  const api = data.get(route)
  const samples = [{ id: 'first', name: '样例甲', params: { score: 1 } }, { id: 'second', name: '样例乙', params: { score: 2 } }]
  api.executionConfig = JSON.stringify({ ...JSON.parse(api.executionConfig), samples })
  data.set('GET ' + route + '/test-cases', [{ id: 92, code: 'fixed', name: '固定评估', paramsJson: '{"score":4}',
    expectedJson: '[{"path":["success"],"op":"eq","value":true}]' }])
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    saved = JSON.parse(request.postDataJSON().snapshotJson)
    return { resourceId: 22, resourceType: 'EXTERNAL_API', state: 'DRAFT' }
  })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { apiData: data, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/index.html#/datasource/api/22?projectId=1&tab=test&sampleId=first')
  const panel = page.getByRole('tabpanel', { name: '接口测试', exact: true })
  const named = panel.locator('.el-form-item').filter({ hasText: '选择测试样例' }).locator('.el-select')
  const fixed = panel.locator('.resource-test-cases .el-select')
  const score = async () => JSON.parse(await readCodeInput(panel, '接口测试参数')).score
  await expect(named).toContainText('样例甲')
  await expect.poll(score).toBe(1)
  await page.getByRole('tab', { name: '多份测试样例', exact: true }).click()
  const editor = page.getByRole('tabpanel', { name: '多份测试样例', exact: true }).first()
  const useSecond = editor.getByRole('button', { name: '用于调用测试' }).nth(1)
  await fillCodeInput(page, editor, '测试样例 2 参数', '[]')
  await expect(useSecond).toBeDisabled()
  await expect(editor.getByRole('alert')).toContainText('测试参数必须是合法的 JSON 对象')
  await fillCodeInput(page, editor, '测试样例 2 参数', '{"score":23,"order":9007199254740993}')
  await useSecond.click()
  await expect(named).toContainText('样例乙')
  await expect.poll(score).toBe(23)
  await expect.poll(() => readCodeInput(panel, '接口测试参数')).toContain('9007199254740993')
  await fillCodeInput(page, panel, '接口测试参数', '{"score":32}')
  await panel.getByRole('button', { name: '保存样例', exact: true }).click()
  await fixed.click()
  await page.getByRole('option', { name: /固定评估/ }).click()
  await expect.poll(score).toBe(4)
  await expect(named).toContainText('选择已保存样例')
  await named.click()
  await page.getByRole('option', { name: '样例甲', exact: true }).click()
  await expect.poll(score).toBe(1)
  await expect(fixed).toContainText('选择固定测试用例')
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect.poll(() => saved && JSON.parse(saved.executionConfig).samples).toEqual([samples[0], { ...samples[1], params: { score: 32 } }])
  assertClean()
})

test('八千字段步骤样例可整体导入，轮询从目录选择末尾字段并保存', async ({ page }) => {
  const data = createDetailApiData()
  const api = data.get('/api/rule/datasource/api-config/22')
  api.requestMode = 'ASYNC'
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    saved = JSON.parse(request.postDataJSON().snapshotJson)
    Object.assign(api, saved)
    return { resourceId: 22, resourceType: 'EXTERNAL_API', state: 'DRAFT' }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  await page.getByRole('tab', { name: '响应结构', exact: true }).click()
  await page.getByRole('button', { name: '导入链路配置', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '导入链路配置' })
  const responseSample = Object.fromEntries(Array.from({ length: 8000 }, (_, i) => ['field_' + i, i]))
  const specification = { version: 2, steps: [{ id: 'poll', type: 'HTTP', endpointUrl: '/poll', responseSample,
    poll: { intervalMs: 50, maxAttempts: 0, until: { path: 'body.field_0', operator: 'exists' } } }] }
  await fillCodeInput(page, dialog, '链路配置 JSON', JSON.stringify(specification))
  await dialog.getByRole('button', { name: '导入并检查' }).click()
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  const row = page.locator('[data-step-id="poll"] .el-form-item').filter({ has: page.getByText('完成条件', { exact: true }) })
  await row.locator('.operand-picker input[aria-label="打开内容选择器"]').first().click()
  const picker = page.locator('.fp-panel:visible')
  await picker.getByRole('textbox', { name: '搜索内容名称或编码' }).fill('field_7999')
  await picker.locator('.fp-row').filter({ has: page.getByText('body.field_7999', { exact: true }) }).dblclick()
  await page.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect.poll(() => saved).toBeTruthy()
  const [step] = JSON.parse(saved.executionConfig).steps
  expect(Object.keys(step.responseSample)).toHaveLength(8000)
  expect(step.poll.until.children[0].left).toMatchObject({ kind: 'PATH', value: 'body.field_7999' })
  expect(step.responseBranches).toEqual([])
  assertClean()
})

test('项目规则可以从可引用目录选择全局外数的真实输出字段', async ({ page }) => {
  const data = createDesignerApiData()
  let projectId
  data.set('/api/rule/datasource/api-config/available', ({ url }) => {
    projectId = url.searchParams.get('projectId')
    return [{ id: '9007199254740993', apiCode: 'GlobalCredit', apiName: '全局征信接口', scope: 'GLOBAL', projectId: '0', resultFields: [{ value: 'body.Score', label: '征信评分', type: 'NUMBER' }] }]
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/designer/table/101')
  await page.getByRole('button', { name: '添加行', exact: true }).click()
  const field = page.getByPlaceholder('选择左操作数...')
  await chooseReference(page, field, 'GlobalCredit.body.Score')
  await expect(field).toHaveValue(/全局征信接口.*征信评分/)
  expect(projectId).toBe('1')
  assertClean()
})

test('多步链路鉴权切换页签保留所选 ID，预览只提交当前鉴权字段', async ({ page }) => {
  const data = createDetailApiData()
  const api = data.get('/api/rule/datasource/api-config/22')
  api.requestMode = 'ASYNC'
  api.executionConfig = JSON.stringify({ version: 2, requestFields: [], steps: [{ id: 'submit', type: 'HTTP', endpointUrl: '/submit', requestMethod: 'POST', contentType: 'application/json', authMode: 'BEARER', authApiConfig: '{}', requestFields: [] }] })
  data.set('/api/rule/variable/project/1', [{ id: '9007199254740993', varCode: 'tenantToken', varLabel: '租户令牌', varType: 'STRING', varSource: 'INPUT', status: 1 }])
  let preview
  data.set('POST /api/rule/datasource/api-config/22/request-preview', ({ request }) => { preview = request.postDataJSON(); return { steps: { submit: { networkCalled: false } } } })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  const editor = page.locator('.api-execution-editor:visible .api-auth-editor')
  await chooseReference(page, editor.locator('.api-value-editor input'), 'tenantToken')
  await page.getByRole('tab', { name: '请求字段', exact: true }).click()
  await page.getByRole('tab', { name: '多步链路', exact: true }).click()
  await expect(editor.locator('.api-value-editor input')).toHaveValue(/租户令牌/)
  await page.getByRole('tab', { name: '接口测试', exact: true }).click()
  await page.getByRole('button', { name: '生成请求预览', exact: true }).click()
  await expect.poll(() => preview).toBeTruthy()
  const auth = JSON.parse(JSON.parse(preview.config.executionConfig).steps[0].authApiConfig)
  expect(auth.token).toMatchObject({ refType: 'VARIABLE', refId: '9007199254740993' })
  expect(auth).not.toHaveProperty('username')
  expect(auth).not.toHaveProperty('body')
  assertClean()
})

test('规则断点的默认外数策略与显式重新调用均能保存并回显', async ({ page }) => {
  const data = createDetailApiData()
  const revisions = data.get('/api/rule/definition/101/revisions')
  const draft = { ...revisions[0], id: 42, revisionNo: 8, state: 'DRAFT', baseRevisionId: 41 }
  data.set('/api/rule/definition/101/revisions', [draft, ...revisions])
  data.set('/api/rule/definition/101/revisions/42', draft)
  let saved
  data.set('POST /api/rule/definition/save', ({ request }) => {
    saved = request.postDataJSON()
    Object.assign(draft, saved, { lockVersion: draft.lockVersion + 1 })
    return { revision: draft, issues: [], compileSuccess: true }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/rule/101')
  const tab = page.getByRole('tab', { name: '执行配置' })
  await tab.click()
  const pick = page.getByRole('combobox', { name: '断点恢复外数' })
  await expect(pick.locator('..').locator('..')).toContainText('优先沿用原调用')
  await page.locator('.el-select').filter({ has: pick }).click()
  await page.getByRole('option', { name: '先查接口缓存，未命中重新调用' }).click()
  await page.getByRole('button', { name: '保存执行配置' }).click()
  await expect.poll(() => saved && JSON.parse(saved.openApiConfigJson).idempotency.externalRecoveryMode).toBe('CACHE_THEN_CALL')
  await page.reload()
  await tab.click()
  await expect(pick.locator('..').locator('..')).toContainText('先查接口缓存')
  assertClean()
})

test('规则开放 API 从样例选择带点号的键并保存当前契约', async ({ page }) => {
  const data = createDetailApiData()
  const revisions = data.get('/api/rule/definition/101/revisions')
  const draft = { ...revisions[0], id: 42, revisionNo: 8, state: 'DRAFT', baseRevisionId: 41 }
  data.set('/api/rule/definition/101/revisions', [draft, ...revisions])
  data.set('/api/rule/definition/101/revisions/42', draft)
  let saved
  data.set('POST /api/rule/definition/save', ({ request }) => {
    saved = request.postDataJSON()
    Object.assign(draft, saved, { lockVersion: draft.lockVersion + 1 })
    return { revision: draft, issues: [], compileSuccess: true }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/rule/101')
  await page.getByRole('tab', { name: /开放接口/ }).click()
  const section = page.locator('.open-api-section').filter({ has: page.getByText('请求映射', { exact: true }) })
  const requestSample = section.locator('.el-collapse-item').filter({ hasText: '导入请求样例辅助选择来源路径' })
  await requestSample.getByText('导入请求样例辅助选择来源路径', { exact: true }).click()
  await typeMonaco(page, requestSample.locator('.monaco-editor:visible'), '{"Applicant.Age":28}')
  await section.getByRole('button', { name: '生成请求路径目录', exact: true }).click()
  await chooseReference(page, section.locator('.protocol-path-picker input'), '$["Applicant.Age"]')
  await page.getByRole('button', { name: '保存契约', exact: true }).click()
  await expect.poll(() => saved).toBeTruthy()
  expect(JSON.parse(saved.openApiConfigJson).requestMappings[0]).toMatchObject({ targetRefType: 'VARIABLE', targetVarId: 1, sourcePath: '$["Applicant.Age"]' })
  await page.reload()
  await page.getByRole('tab', { name: /开放接口/ }).click()
  await expect(section.locator('.protocol-path-picker input')).toHaveValue('$["Applicant.Age"]')
  assertClean()
})

test('数据源 Token 鉴权编辑字段与响应路径后保存、刷新，原样保留配置', async ({ page }) => {
  const data = createDetailApiData()
  const source = data.get('/api/rule/datasource/21')
  source.authType = 'TOKEN_API'
  source.authConfig = JSON.stringify({ body: {}, headers: {}, tokenUrl: '/token' })
  data.set('/api/rule/variable/project/1', [{ id: '9007199254740993', varCode: 'clientCode', varLabel: '客户账号', varType: 'STRING', varSource: 'INPUT', status: 1 }])
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    saved = JSON.parse(request.postDataJSON().snapshotJson)
    Object.assign(source, saved)
    return { resourceId: 21, resourceType: 'EXTERNAL_DATASOURCE', state: 'DRAFT' }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/source/21')
  const editor = page.locator('.api-auth-editor')
  const body = editor.locator('section[aria-label="鉴权请求体"]')
  await body.getByRole('button', { name: '添加配置项', exact: true }).click()
  await body.getByRole('textbox', { name: '配置路径', exact: true }).fill('Client.ID')
  await chooseReference(page, body.locator('.api-value-editor input'), 'clientCode')
  const responseSample = editor.locator('.el-collapse-item').filter({ hasText: '响应样例与路径目录' })
  await responseSample.getByText('响应样例与路径目录', { exact: true }).click()
  await typeMonaco(page, responseSample.locator('.monaco-editor:visible'), '{"access":{"token":"sample"},"expires":3600}')
  await editor.getByRole('button', { name: '导入鉴权响应样例', exact: true }).click()
  await chooseReference(page, editor.locator('.el-form-item').filter({ hasText: /^Token 路径/ }).locator('input'), 'body.access.token')
  await page.getByTestId('save-external-datasource').click()
  await expect.poll(() => saved).toBeTruthy()
  const auth = JSON.parse(saved.authConfig)
  expect(auth.body['Client.ID']).toMatchObject({ kind: 'REFERENCE', refId: '9007199254740993', refType: 'VARIABLE' })
  expect(auth.tokenPath).toBe('body.access.token')
  await page.reload()
  await expect(editor.locator('.el-form-item').filter({ hasText: /^Token 路径/ }).locator('input')).toHaveValue('body.access.token')
  await expect(body.getByRole('textbox', { name: '配置路径', exact: true })).toHaveValue('Client.ID')
  assertClean()
})

test('数据库对象通过 SQL 参数选择器保存稳定引用', async ({ page }) => {
  const data = createManagementApiData()
  data.set('/api/rule/dataobject/tree/1', [])
  data.set('/api/rule/function/project/1/all', [])
  data.set('/api/rule/model/project/1/all', [])
  data.set('/api/rule/project/1', { id: 1, projectName: 'E2E 项目', projectCode: 'e2e_project', status: 1 })
  data.set('/api/rule/variable/project/1', [{ id: '9007199254740993', varCode: 'clientCode', varLabel: '客户账号', varType: 'STRING', varSource: 'INPUT', status: 1 }])
  data.set('/api/rule/variable/source-options', { databaseOptions: [{ id: 31, code: 'risk_mysql', name: '风控只读库' }], apiOptions: [], listOptions: [] })
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => { saved = JSON.parse(request.postDataJSON().snapshotJson); return { resourceId: 77, resourceType: 'DATA_OBJECT', state: 'DRAFT' } })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/variable?projectId=1')
  await page.getByRole('tab', { name: /数据对象/ }).click()
  await page.getByRole('button', { name: '新建对象', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建数据对象', exact: true })
  await dialog.getByPlaceholder('英文标识，如 TaxRequest').fill('CustomerReport')
  await dialog.getByPlaceholder('中文名称，如 税务请求').fill('客户报告')
  const source = dialog.getByRole('region', { name: '来源与加载设置' })
  await expect(source).toBeVisible()
  await source.locator('.el-form-item').filter({ hasText: /^来源类型/ }).locator('.el-select').click()
  await page.getByRole('option', { name: '数据库查询', exact: true }).click()
  await chooseReference(page, source.getByPlaceholder('选择数据库源', { exact: true }), 'risk_mysql')
  const query = source.getByRole('group', { name: '查询 SQL', exact: true })
  await typeMonaco(page, query.locator('.monaco-editor:visible'), 'SELECT score FROM customer WHERE client_id = ?')
  expect(await readCodeInput(dialog, '固定示例值')).toBe('')
  const parameters = source.getByRole('region', { name: 'SQL 参数配置' })
  await expect(parameters).toContainText('SQL 需要 1 个参数，已配置 0 个')
  await parameters.getByRole('button', { name: '补齐参数', exact: true }).click()
  await parameters.getByRole('combobox', { name: '参数 1 类型' }).press('ArrowDown')
  await page.getByRole('option', { name: '业务字段', exact: true }).click()
  await chooseReference(page, parameters.getByRole('textbox', { name: '打开内容选择器', exact: true }), 'clientCode')
  await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect.poll(() => saved).toBeTruthy()
  expect(JSON.parse(saved.sourceContent).params[0]).toMatchObject({ refType: 'VARIABLE', refId: '9007199254740993' })
  expect(JSON.parse(saved.sourceContent).sql).toBe('SELECT score FROM customer WHERE client_id = ?')
  assertClean()
})

test('API 鉴权从内容选择器绑定 ID，生成预览后配置保持完整', async ({ page }) => {
  const data = createDetailApiData()
  const api = data.get('/api/rule/datasource/api-config/22')
  api.authMode = 'BASIC'
  api.authApiConfig = JSON.stringify({ username: null, password: null, nullPolicy: 'FAIL' })
  data.set('/api/rule/variable/project/1', [{ id: '9007199254740993', varCode: 'clientCode', varLabel: '客户账号', varType: 'STRING', varSource: 'INPUT', status: 1 }])
  let preview
  data.set('POST /api/rule/datasource/api-config/22/request-preview', ({ request }) => { preview = request.postDataJSON(); return { method: 'POST', headers: { Authorization: 'Basic ******' } } })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  const editor = page.locator('.api-auth-editor')
  await editor.locator('.el-form-item').filter({ hasText: /^用户名/ }).locator('.api-value-editor input').click()
  const picker = page.locator('.fp-panel:visible')
  await picker.getByRole('textbox', { name: '搜索内容名称或编码' }).fill('clientCode')
  await picker.locator('.fp-row').filter({ hasText: '客户账号' }).dblclick()
  await expect(editor.locator('.el-form-item').filter({ hasText: /^用户名/ }).locator('.api-value-editor input')).toHaveValue(/客户账号/)
  await editor.locator('.el-form-item').filter({ hasText: /^密码/ }).locator('.api-value-editor input').click()
  await picker.getByRole('button', { name: '输入阈值', exact: true }).click()
  await picker.getByRole('textbox', { name: /^阈值内容/ }).fill('test-secret')
  await picker.getByRole('button', { name: '应用阈值', exact: true }).click()
  await expect(editor.locator('.el-form-item').filter({ hasText: /^密码/ }).locator('.api-value-editor input')).not.toHaveValue(/test-secret/)
  await page.getByRole('tab', { name: '接口测试', exact: true }).click()
  await page.getByRole('button', { name: '生成请求预览', exact: true }).click()
  await expect.poll(() => preview).toBeTruthy()
  const auth = JSON.parse(preview.config.authApiConfig)
  expect(auth.username).toMatchObject({ kind: 'REFERENCE', refType: 'VARIABLE', refId: '9007199254740993' })
  expect(auth.password).toMatchObject({ kind: 'LITERAL', value: 'test-secret' })
  expect(JSON.parse(preview.config.executionConfig).version).toBe(2)
  expect(preview.config).not.toHaveProperty('requestMapping')
  assertClean()
})

test('当前请求样例生成字段目录，选择特殊字段名保持原文', async ({ page }) => {
  const data = createDetailApiData()
  data.set('/api/rule/variable/source-options', { apiOptions: [], databaseOptions: [], listOptions: [] })
  const api = data.get('/api/rule/datasource/api-config/22')
  api.executionConfig = JSON.stringify({ version: 2, requestSample: { 'Mobile.Number': '', Profile: { Age: 1 } }, requestFields: [{ id: 'mobile', location: 'JSON', path: '', value: null }] })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  await page.getByRole('tab', { name: '请求字段', exact: true }).click()
  const field = page.locator('.api-parameter-table .protocol-path-picker input').first()
  await field.click()
  const picker = page.locator('.fp-panel:visible')
  await picker.getByRole('textbox', { name: '搜索内容名称或编码' }).fill('Mobile.Number')
  await picker.locator('.fp-row').filter({ hasText: '["Mobile.Number"]' }).dblclick()
  await expect(field).toHaveValue('["Mobile.Number"]')
  assertClean()
})
