const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

for (const colorScheme of ['LIGHT', 'DARK']) test(`${colorScheme} 函数方法选择保留精确类型并在宽窄切换后保持可操作`, async ({ page }) => {
  await page.addInitScript(scheme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ schemaVersion: 1, colorScheme: scheme, accentPreset: 'LIQUID_PURPLE', sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false })), colorScheme)
  const params = [{ name: 'Left_Value', type: 'NUMBER', javaType: 'int', label: '左值' }, { name: 'Right_Value', type: 'NUMBER', javaType: 'int', label: '右值' }]
  const row = { id: 901, projectId: 1, scope: 'PROJECT', status: 1, funcCode: 'e2eMath', funcName: '边界值计算', implType: 'JAVA', implClass: 'java.lang.Math', implMethod: 'max', returnType: 'NUMBER', paramsJson: JSON.stringify(params) }
  const methods = ['max', 'min'].map(name => ({ name, signature: `${name}(int,int)`, displaySignature: `${name}(int, int) → int`, staticMethod: true, available: true, parameters: params.map(param => ({ name: null, javaType: param.javaType, suggestedType: 'NUMBER' })) }))
  let submitted
  const data = new Map([
    ['/api/rule/function/list', { records: [row], total: 1 }],
    ['POST /api/rule/function/methods', ({ request }) => ({ status: 'AVAILABLE', valid: true, signature: `${request.postDataJSON().implMethod}(int,int)`, message: '方法已核对', methods })],
    ['POST /api/rule/governance/drafts', ({ request }) => { submitted = request.postDataJSON(); return { id: 992 } }],
    ['/api/rule/governance/requests/992', { id: 992, resourceType: 'FUNCTION', action: 'UPDATE', status: 'DRAFT', resourceId: 901, snapshotJson: JSON.stringify(row), dependencies: [] }],
  ])
  const harness = await installDistRoutes(page, { apiData: data })
  await page.addInitScript(() => { window.__nativeResizeErrors = []; window.addEventListener('error', event => window.__nativeResizeErrors.push(event.message)) })
  await page.setViewportSize({ width: 1600, height: 1000 })
  await page.goto('http://tianshu.local/index.html#/function')
  await page.getByRole('row').filter({ hasText: 'e2eMath' }).getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '编辑函数', exact: true })
  await expect(dialog).toContainText('方法已核对')
  await dialog.getByTestId('function-method-select').click()
  await page.getByRole('option', { name: 'min(int, int) → int', exact: true }).click()
  for (const width of [560, 1600, 560, 1600]) {
    await page.setViewportSize({ width, height: width === 560 ? 900 : 1000 })
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    const box = await dialog.locator('.el-dialog').boundingBox()
    expect(box.x).toBeGreaterThanOrEqual(0); expect(box.x + box.width).toBeLessThanOrEqual(width + 1)
    const body = await dialog.locator('.el-dialog__body').evaluate(element => ({ visible: element.clientWidth, full: element.scrollWidth }))
    expect(body.full).toBeLessThanOrEqual(body.visible + 1)
  }
  await expect(dialog.getByTestId('function-method-select')).toContainText('min(int, int) → int')
  await dialog.getByTestId('function-method-select').click()
  await page.getByRole('option', { name: 'max(int, int) → int', exact: true }).click()
  await expect(dialog.locator('.function-parameter-java-type code')).toHaveText(['int', 'int'])
  expect(await page.evaluate(() => window.__nativeResizeErrors)).toEqual([])
  await dialog.getByRole('button', { name: '保存', exact: true }).click()
  await expect(dialog).toBeHidden()
  await expect(page).toHaveURL(/#\/function$/)
  expect(submitted.action).toBe('UPDATE')
  expect(harness.requests.filter(request => request.method === 'POST' && /\/governance\/requests\/\d+\/submit$/.test(new URL(request.url).pathname))).toEqual([])
  const snapshot = JSON.parse(submitted.snapshotJson)
  expect(snapshot.implMethod).toBe('max'); expect(JSON.parse(snapshot.paramsJson)).toEqual(params)
  harness.assertClean()
})

for (const scheme of ['LIGHT','DARK']) test(`${scheme} 空输入框的提示可复制，输入和复制实际值仍使用原字段`, async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const theme = { ...DEFAULT_THEME_CONFIG, colorScheme: scheme }
  await page.addInitScript(value => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(value)), theme)
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: new Map([
    ['/api/auth/console/preferences/theme', theme],
    ['/api/rule/function/list', { records: [], total: 0 }],
  ]) })
  await page.goto(`${origin}/#/function`)
  await expect(page.locator('html')).toHaveAttribute('data-theme', scheme.toLowerCase())
  await page.getByRole('button', { name: '新建函数', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建函数', exact: true })
  const code = dialog.getByPlaceholder('如 calcTax（QLExpress 脚本中的调用名）')
  const description = dialog.getByPlaceholder('函数功能说明')
  const name = dialog.getByPlaceholder('中文名称，如 计算税额')
  const colors = await code.evaluate(el => [getComputedStyle(el).color, getComputedStyle(el, '::placeholder').color])
  expect(colors[0]).not.toBe(colors[1])
  await code.dblclick()
  await expect(code).toHaveAttribute('data-selected-hint', '')
  await page.keyboard.press('Control+c')
  await expect(code).toHaveValue('')
  await name.click()
  await page.keyboard.press('Control+v')
  await expect(name).toHaveValue(await code.getAttribute('placeholder'))
  const box = await code.boundingBox()
  await page.mouse.move(box.x + 10, box.y + box.height / 2)
  await page.mouse.down()
  await page.mouse.move(box.x + 90, box.y + box.height / 2, { steps: 4 })
  await page.mouse.up()
  await expect(code).toHaveAttribute('data-selected-hint', '')
  await code.press('Control+c')
  await description.click()
  await description.press('Control+v')
  await expect(description).toHaveValue(await code.getAttribute('placeholder'))
  await description.fill('')
  await description.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.press('Control+c')
  await expect(description).toHaveValue('')
  await name.fill('')
  await name.press('Control+v')
  await expect(name).toHaveValue('函数功能说明')
  await code.click()
  await code.press('Control+a')
  await page.keyboard.insertText('realValue')
  await expect(code).toHaveValue('realValue')
  await code.press('End')
  for (let i = 0; i < 5; i++) await code.press('Shift+ArrowLeft')
  await code.press('Control+c')
  await description.click()
  await description.press('Control+v')
  await expect(description).toHaveValue('Value')
  harness.assertClean()
})

test('函数脚本可单独调高，Java 类和 Bean 输入后自动读取实际方法', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const targets = []
  const apiData = new Map([
    ['/api/rule/function/list', { records: [], total: 0 }],
    ['POST /api/rule/function/methods', ({ request }) => {
      const form = request.postDataJSON()
      targets.push(form.implType === 'JAVA' ? form.implClass : form.implBeanName)
      return { status: 'AVAILABLE', valid: false, message: '请选择实际方法', methods: [
        { name: 'score', signature: 'score()', displaySignature: 'score() → int', available: true, returnJavaType: 'int', parameters: [] },
      ] }
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(`${origin}/#/function`)
  await page.getByRole('button', { name: '新建函数', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建函数', exact: true })
  const editor = dialog.locator('.monaco-editor-container')
  await editor.locator('.view-lines').click()
  await page.keyboard.insertText('return 42;')
  const handle = dialog.getByRole('separator', { name: '调整脚本编辑器高度' })
  await handle.scrollIntoViewIfNeeded()
  const initialHeight = (await editor.boundingBox()).height
  const grip = await handle.boundingBox()
  await page.mouse.move(grip.x + grip.width / 2, grip.y + grip.height / 2)
  await page.mouse.down()
  await page.mouse.move(grip.x + grip.width / 2, grip.y + grip.height / 2 + 80, { steps: 5 })
  await page.mouse.up()
  await expect.poll(async () => (await editor.boundingBox()).height).toBeGreaterThanOrEqual(initialHeight + 78)
  await handle.dblclick()
  await expect.poll(async () => (await editor.boundingBox()).height).toBe(initialHeight)
  await expect(editor.locator('.view-lines')).toContainText('return 42;')

  await dialog.getByText('Java 类', { exact: true }).click()
  const javaClass = dialog.getByPlaceholder('已部署的 Java 类全名')
  await javaClass.fill('example.Score')
  await expect.poll(() => targets).toEqual(['example.Score'])
  await expect(javaClass).toBeFocused()
  await dialog.getByTestId('function-method-select').click()
  await page.getByRole('option', { name: 'score() → int' }).click()
  await dialog.getByText('Spring Bean', { exact: true }).click()
  const bean = dialog.getByPlaceholder('已部署的 Spring Bean 名称')
  await bean.fill('scoreBean')
  await expect.poll(() => targets).toEqual(['example.Score', 'scoreBean'])
  await expect(bean).toBeFocused()
  await dialog.getByText('Java 类', { exact: true }).click()
  await expect.poll(() => targets).toEqual(['example.Score', 'scoreBean', 'example.Score'])
  harness.assertClean()
})

test('项目工作台加载失败后可重试，且未取得结果时不显示已就绪', async ({ page }, testInfo) => {
  const { pageErrors } = await installDistRoutes(page, { apiData: workflowFixtures() })
  let calls = 0
  let releaseFirst
  await page.route('**/api/rule/project/1/workbench', async route => {
    calls++
    if (calls === 1) {
      await new Promise(resolve => { releaseFirst = resolve })
      await route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ message: '检查服务暂不可用' }) })
      return
    }
    await route.fulfill({ contentType: 'application/json', body: JSON.stringify({
      code: '000000', success: true, message: '成功', data: { metrics: {}, checks: [{ code: 'RULE', title: '设计决策规则', status: 'READY', reason: '已配置规则' }], warnings: [] },
    }) })
  })
  await page.goto('http://tianshu.local/index.html#/project/1')
  await expect(page.getByText('正在检查', { exact: true })).toBeVisible()
  await expect(page.locator('.recent-panel')).toContainText('正在读取最近一次执行')
  await expect(page.getByTestId('refresh-workbench')).toBeDisabled()
  releaseFirst()
  await expect(page.getByText('状态读取失败', { exact: true })).toBeVisible()
  await expect(page.locator('.recent-panel')).toContainText('读取失败')
  await expect(page.getByText('当前检查项已就绪', { exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '重新加载', exact: true }).click()
  await expect(page.getByText('当前检查项已就绪', { exact: true })).toBeVisible()
  await expect(page.locator('.recent-panel')).toContainText('暂无执行记录')
  expect(calls).toBe(2)
  expect(pageErrors).toEqual([])
  await page.screenshot({ path: testInfo.outputPath('workbench-recovered.png') })
})

test('工作台分别显示来源可见范围，从下一步直接在当前项目打开首条规则表单', async ({ page }) => {
  const fixtures = workflowFixtures()
  fixtures.set('/api/rule/project/1/workbench', {
    metrics: { databaseDataSourceCount: 3, enabledDatabaseDataSourceCount: 2 },
    checks: [{ code: 'RULE', title: '设计决策规则', status: 'ACTION_REQUIRED', actionCode: 'CREATE_RULE', actionLabel: '创建规则' }],
    sectionStates: { RECENT: 'RESTRICTED', DATABASE: 'READY', EXTERNAL: 'RESTRICTED', SFTP: 'UNAVAILABLE' },
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/index.html#/project/1')
  const metrics = page.locator('.metrics-grid')
  await expect(metrics).toContainText('数据库：2/3')
  await expect(metrics).toContainText('外数：无查看权限')
  await expect(metrics).toContainText('SFTP：读取失败')
  await expect(page.locator('.recent-panel')).toContainText('无执行日志查看权限')
  await page.locator('.next-action-card').getByRole('button', { name: '创建规则' }).click()
  await expect(page.getByRole('dialog', { name: '新建规则' })).toBeVisible()
  await expect(page).toHaveURL(/#\/project\/1(?:\?|$)/)
  assertClean()
})

test('工作台显示执行失败建议并携带项目范围进入日志', async ({ page }, testInfo) => {
  const fixtures = workflowFixtures()
  fixtures.set('/api/rule/project/1/workbench', {
    metrics: { recentExecutionCount: 12, recentSuccessRate: 83.3 },
    checks: [{ code: 'RUN', title: '检查执行结果', status: 'ATTENTION', reason: '最近 24 小时共有 12 次执行，其中 2 次失败，请查看日志。', actionCode: 'VIEW_LOGS', actionLabel: '排查执行失败' }],
    recentExecution: { success: 0, ruleCode: 'age_rule', executeTimeMs: 23, source: 'SERVER' },
    warnings: [],
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.setViewportSize({ width: 1280, height: 720 })
  await page.goto('http://tianshu.local/index.html#/project/1')
  await expect(page.getByText('还有 1 项待处理', { exact: true })).toBeVisible()
  await expect(page.locator('.next-action-card')).toContainText('2 次失败')
  await page.screenshot({ path: testInfo.outputPath('workbench-failed-run.png') })
  await page.locator('.next-action-card').getByRole('button', { name: '排查执行失败' }).click()
  await expect(page).toHaveURL(/#\/log\?projectId=1$/)
  assertClean()
})

test('从最近执行按 trace 和项目 ID 查询，旧日期和规则筛选仅属于普通日志页', async ({ page }) => {
  const fixtures = workflowFixtures()
  const trace = 'workbench-current-trace'
  fixtures.set('/api/rule/project/1/workbench', { checks: [], metrics: {},
    recentExecution: { traceId: trace, success: 1, ruleCode: 'age_rule', executeTimeMs: 3 } })
  const { requests, assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/index.html#/project/1')
  const key = 'qlexpress.pageState.ExecutionLog:project:1'
  const cached = { qp: { traceId: 'other-trace', ruleCode: 'old_rule', pageNum: 3 }, timeRange: ['2020-01-01 00:00:00', '2020-01-02 00:00:00'] }
  await page.evaluate(([key, value]) => sessionStorage.setItem(key, JSON.stringify(value)), [key, cached])
  await page.locator('.recent-panel').getByRole('button', { name: '查看执行日志' }).click()
  await expect(page.getByPlaceholder('完整 trace_id')).toHaveValue(trace)
  await expect.poll(() => requests.filter(item => new URL(item.url).pathname === '/api/rule/log/list').length).toBeGreaterThan(0)
  const params = new URL(requests.filter(item => new URL(item.url).pathname === '/api/rule/log/list').at(-1).url).searchParams
  expect(params.get('projectId')).toBe('1')
  expect(params.get('traceId')).toBe(trace)
  expect(params.get('pageNum')).toBe('1')
  expect(params.get('ruleCode') || '').toBe('')
  expect(params.has('startTime')).toBe(false)
  expect(params.has('endTime')).toBe(false)
  expect(await page.evaluate(key => JSON.parse(sessionStorage.getItem(key)), key)).toEqual(cached)
  assertClean()
})

test('大整数项目工作台跳到日志时保持路由和实际查询项目一致', async ({ page }) => {
  const id = '9007199254740993'
  const fixtures = workflowFixtures()
  fixtures.set('/api/rule/project/' + id, { id, projectCode: 'large_project', projectName: '大编号项目', status: 1 })
  fixtures.set('/api/rule/definition/project-list/' + id, { records: [], total: 0 })
  fixtures.set('/api/rule/project/' + id + '/workbench', {
    checks: [{ code: 'MODEL', title: '接入预测模型', status: 'RESTRICTED', reason: '当前账户无查看权限' },
      { code: 'PROJECT', title: '启用项目', status: 'READY' }],
    recentExecution: { traceId: 'large-project-trace', success: 1 }, metrics: {},
  })
  const { requests } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/#/project/' + id)
  await expect(page.getByText('1/1 已就绪', { exact: true })).toBeVisible()
  await expect(page.locator('.next-action-card')).toHaveCount(0)
  await page.locator('.recent-panel').getByRole('button', { name: '查看执行日志' }).click()
  await expect(page).toHaveURL(new RegExp('projectId=' + id))
  await expect.poll(() => requests.filter(item => new URL(item.url).pathname === '/api/rule/log/list')
    .map(item => new URL(item.url).searchParams.get('projectId'))).toContain(id)
})

test.describe('窄屏规则选型帮助', () => {
  test.use({ hasTouch: true, viewport: { width: 390, height: 720 } })

  test('触屏可选最后一项，键盘可进入浮层并单独退出', async ({ page }) => {
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData: workflowFixtures(), origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
    await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)),
      { ...DEFAULT_THEME_CONFIG, colorScheme: 'DARK' })
    await page.goto(origin + '/#/rule?projectId=1')
    await page.getByRole('button', { name: '新建规则', exact: true }).tap()
    const dialog = page.getByRole('dialog', { name: '新建规则' })
    const trigger = dialog.getByRole('button', { name: '按业务场景选型' })
    const panel = dialog.getByRole('dialog', { name: '按业务场景选型' })
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
    await expect(page.locator('.dialog-fade-enter-active')).toHaveCount(0)
    for (const width of [520, 390, 320]) {
      await page.setViewportSize({ width, height: 720 })
      await trigger.tap()
      await expect(panel).toBeInViewport({ ratio: 1 })
      expect(await panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
      await panel.getByRole('button', { name: /直接编写脚本/ }).tap()
      await expect(panel).toBeHidden()
      await expect(dialog.locator('.el-form-item').filter({ hasText: '模型类型' }).locator('.el-select')).toContainText('QL脚本')
    }
    await page.setViewportSize({ width: 1280, height: 800 })
    await dialog.getByRole('textbox', { name: '描述', exact: true }).focus()
    await page.keyboard.press('Shift+Tab')
    await expect(trigger).toBeFocused()
    await expect(panel).toBeVisible()
    await page.keyboard.press('Tab')
    await expect(panel.getByRole('button').first()).toBeFocused()
    await expect(panel.locator('.current-model strong')).toHaveText('决策表')
    await expect(panel.locator('[aria-pressed=true] strong')).toHaveText('QL 脚本')
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    await expect(trigger).toBeFocused()
    await expect(dialog).toBeVisible()
    await page.keyboard.press('Enter')
    await expect(panel.locator('.current-model strong')).toHaveText('QL 脚本')
    await page.keyboard.press('Tab')
    await panel.getByRole('button', { name: /按两个条件查结果/ }).hover()
    await expect(panel.locator('.current-model strong')).toHaveText('交叉表')
    await page.keyboard.press('Tab')
    await expect(panel.locator('.current-model strong')).toHaveText('决策树')
    await page.keyboard.press('Space')
    await expect(panel).toBeHidden()
    await expect(dialog.locator('.el-form-item').filter({ hasText: '模型类型' }).locator('.el-select')).toContainText('决策树')
    assertClean()
  })
})

for (const entry of ['project', 'rule']) {
  test(`${entry} 新建规则按业务说明选型并保留输入内容和类型`, async ({ page }, testInfo) => {
    const fixtures = workflowFixtures()
    let submitted
    fixtures.set('POST /api/rule/definition', ({ request }) => {
      submitted = request.postDataJSON()
      return { id: 202, ...submitted }
    })
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData: fixtures, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
    await page.setViewportSize({ width: 1280, height: 720 })
    await page.goto(`${origin}/index.html#/${entry === 'project' ? 'project/1' : 'rule?projectId=1'}`)
    if (entry === 'project') await page.getByRole('tab', { name: '项目规则', exact: true }).click()
    await page.getByRole('button', { name: '新建规则', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '新建规则' })
    await dialog.getByRole('textbox', { name: '规则编码' }).fill('Audit_Rule_MixedCase')
    await dialog.getByRole('textbox', { name: '规则名称' }).fill('审批前评分验证')
    const trigger = dialog.getByRole('button', { name: '按业务场景选型', exact: true })
    const panel = dialog.getByRole('dialog', { name: '按业务场景选型', exact: true })
    const description = dialog.getByRole('textbox', { name: '描述', exact: true })
    await expect(panel).toBeHidden()
    await expect(page.locator('.dialog-fade-enter-active')).toHaveCount(0)
    await page.evaluate(() => document.fonts.ready)
    const initial = await description.boundingBox()
    for (const [type, help] of [['决策流', '编排多个判断'], ['QL脚本', '直接编写 QL 脚本'], ['评分卡', '按权重累加']]) {
      await dialog.locator('.el-form-item').filter({ hasText: '模型类型' }).locator('.el-select').click()
      await page.getByRole('option', { name: type, exact: true }).click()
      await trigger.hover()
      await expect(panel).toBeInViewport({ ratio: 1 })
      await expect(panel).toContainText(help)
      await expect(panel).toContainText('建议测试')
      await expect(panel.locator('[aria-pressed=true] strong')).toHaveText(type === 'QL脚本' ? 'QL 脚本' : type)
      expect(await description.boundingBox()).toEqual(initial)
      await panel.hover()
      await page.keyboard.press('Escape')
      await expect(panel).toBeHidden()
      await expect(dialog).toBeVisible()
    }
    await trigger.hover()
    const choices = panel.getByRole('button')
    await expect(choices).toHaveCount(9)
    const start = await choices.first().boundingBox()
    const third = await choices.nth(2).boundingBox()
    const fourth = await choices.nth(3).boundingBox()
    expect(third.y).toBe(start.y)
    expect(third.x).toBeGreaterThan(start.x + start.width)
    expect(fourth.y).toBeGreaterThan(start.y)
    expect(fourth.x).toBe(start.x)
    expect((await panel.boundingBox()).height).toBeLessThan(360)
    for (const option of await choices.all()) {
      await option.hover()
      await expect(panel.locator('.current-model strong')).toHaveText(await option.locator('strong').innerText())
      await expect(panel.locator('[aria-pressed=true] strong')).toHaveText('评分卡')
      await expect(dialog.locator('.el-form-item').filter({ hasText: '模型类型' }).locator('.el-select')).toContainText('评分卡')
      expect(await choices.first().boundingBox()).toEqual(start)
    }
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    await page.setViewportSize({ width: 520, height: 720 })
    await dialog.getByText('按业务场景选型', { exact: true }).click()
    await expect(panel.locator('.current-model strong')).toHaveText('评分卡')
    await expect(dialog.locator('.scenario-chooser button')).toHaveCount(9)
    const body = dialog.locator('.el-dialog__body')
    expect(await body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await dialog.getByRole('button', { name: /按两个条件查结果/ }).click()
    await expect(panel).toBeHidden()
    await expect(trigger).toBeFocused()
    await expect(dialog.locator('.model-type-help')).toContainText('交叉格')
    await dialog.getByText('按业务场景选型', { exact: true }).click()
    await dialog.getByRole('button', { name: /逐项打分后定级/ }).click()
    await expect(dialog.locator('.model-type-help')).toContainText('按权重累加')
    await page.setViewportSize({ width: 1280, height: 720 })
    await trigger.hover()
    await expect(panel).toBeVisible()
    await expect(panel).toContainText('通过校验和审批后再发布')
    const box = await dialog.boundingBox()
    expect(box.y).toBeGreaterThanOrEqual(0)
    expect(box.y + box.height).toBeLessThanOrEqual(720)
    await page.screenshot({ path: testInfo.outputPath(`${entry}-rule-guide.png`) })
    await page.mouse.move(1, 1)
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    await dialog.getByRole('button', { name: '仅创建', exact: true }).click()
    await expect(dialog).not.toBeVisible()
    expect(submitted).toEqual(expect.objectContaining({ ruleCode: 'Audit_Rule_MixedCase', ruleName: '审批前评分验证', modelType: 'SCORE' }))
    expect(String(submitted.projectId)).toBe('1')
    assertClean()
  })
}

function workflowFixtures() {
  const routes = new Map([
    ...createDetailApiData(),
    ...createManagementApiData()
  ])
  routes.set('/api/rule/governance/requests/summary', {
    pendingCount: 3,
    myDraftCount: 1,
    myRequestCount: 6,
    completedCount: 9
  })
  routes.set('/api/rule/governance/requests', {
    records: [{
      id: 91,
      requestNo: 'GOV-E2E-91',
      projectId: 1,
      resourceType: 'LIST_RECORD_BATCH',
      resourceId: 0,
      action: 'CREATE',
      status: 'PENDING',
      applicant: 'e2e-applicant',
      submitTime: '2026-08-03T08:30:00',
      submittedSnapshotJson: JSON.stringify({
        batchId: 101,
        listCode: 'Mobile_BLACK',
        listName: '手机号黑名单',
        addCount: 2,
        updateCount: 1,
        deleteCount: 1
      })
    }],
    total: 1
  })
  routes.set('/api/rule/variable/source-options', {
    apiOptions: [{
      id: 22,
      code: 'credit_query',
      name: '征信查询',
      scope: 'PROJECT',
      projectId: 1,
      parentId: 21,
      parentName: '征信供应商'
    }],
    databaseOptions: [{
      id: 31,
      code: 'risk_mysql',
      name: '风控只读库',
      scope: 'PROJECT',
      projectId: 1
    }],
    listOptions: [{
      id: 9,
      code: 'mobile_black',
      name: '手机号黑名单',
      scope: 'PROJECT',
      projectId: 1
    }]
  })
  routes.set('/api/rule/datasource/api-config/22/binding-contract', {
    requestFields: [],
    resultFields: [{ value: 'body.score', label: '评分 score', type: 'NUMBER' }]
  })
  routes.set('POST /api/rule/variable/preview', {
    varCode: 'riskScore',
    varSource: 'API',
    resolvedValue: 88,
    resolvedParams: { riskScore: 88 }
  })
  return routes
}

test('审批任务中心默认跨模块展示待处理事项并覆盖全部资源筛选', async ({
  page
}) => {
  const data = workflowFixtures()
  const approvals = data.get('/api/rule/governance/requests')
  approvals.records.push({ id: 92, requestNo: 'GOV-E2E-92', projectId: 0, status: 'PENDING', action: 'UPDATE',
    resourceType: 'RULE', submittedSnapshotJson: '{"ruleCode":"shared_rule","ruleName":"共享规则","scope":"GLOBAL"}' })
  approvals.total = approvals.records.length
  const { assertClean } = await installDistRoutes(page, { apiData: data })

  await page.goto('http://tianshu.local/index.html#/approval')

  await expect(page.getByRole('region', { name: '审批任务概览' })).toBeVisible()
  await expect(page.getByRole('heading', { name: '审批任务中心' })).toHaveCount(0)
  await expect(page.getByRole('tab', { name: '待处理', exact: true }))
    .toHaveAttribute('aria-selected', 'true')
  const selection = page.locator('.approval-table thead th').first()
  await expect(selection.locator('.el-checkbox__inner')).toBeVisible()
  await expect(selection.getByRole('checkbox')).toBeEnabled()
  const headers = page.locator('.approval-table thead th:not(.el-table-column--selection) .cell')
  expect((await headers.allTextContents()).slice(0, 5)).toEqual(['项目范围', '项目编码', '项目名称', '资源编码', '资源名称'])
  const row = page.getByRole('row').filter({ hasText: 'GOV-E2E-91' })
  await expect(row.getByRole('cell').nth(1)).toHaveText('项目级')
  await expect(row.getByRole('cell').nth(2)).toHaveText('e2e_project')
  await expect(row.getByRole('cell').nth(3)).toHaveText('E2E 项目')
  await expect(row.getByRole('cell').nth(4)).toHaveText('Mobile_BLACK')
  await expect(row.getByRole('cell').nth(5)).toHaveText('手机号黑名单')
  const globalRow = page.getByRole('row').filter({ hasText: 'GOV-E2E-92' })
  await expect(globalRow.getByRole('cell').nth(1)).toHaveText('全局')
  await page.getByRole('combobox', { name: '资源类型', exact: true }).click()
  await expect(page.getByText('名单内容批次', { exact: true }).last()).toBeVisible()
  await expect(page.getByText('计费配置', { exact: true }).last()).toBeVisible()
  await page.keyboard.press('Escape')
  assertClean()
})

test('审批详情配置差异只显示一组编辑器版本标题', async ({ page }) => {
  const fixtures = workflowFixtures()
  fixtures.set('/api/rule/governance/requests/91', {
    request: {
      id: 91,
      requestNo: 'GOV-E2E-91',
      resourceType: 'UNKNOWN',
      resourceId: 7,
      action: 'UPDATE',
      status: 'PENDING',
      applicant: 'e2e-applicant',
      baseVersionNo: 1,
      baseVersionId: 100,
      submittedSnapshotJson: '{"timeout":60}'
    },
    diff: {
      summary: '共 1 项变更',
      fields: [{
        key: '$.timeout',
        leftValue: 30,
        rightValue: 60,
        changeType: 'MODIFIED',
        changed: true
      }]
    },
    events: [],
    dependencies: [],
    versions: [{
      id: 100,
      versionNo: 1,
      snapshotJson: '{"timeout":30}'
    }]
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })

  await page.goto('http://tianshu.local/index.html#/approval/91')
  await expect(page.locator('h2').filter({ hasText: '配置差异' }).first()).toBeVisible()
  await expect(page.locator('h2 .diff-summary')).toHaveText('内容有差异')
  const leftSelector = page.locator('.version-selector-left')
  const rightSelector = page.locator('.version-selector-right')
  const leftBox = await leftSelector.boundingBox()
  const rightBox = await rightSelector.boundingBox()
  expect(leftBox.width).toBeGreaterThan(0)
  expect(rightBox.width).toBeGreaterThan(0)
  expect(rightBox.x).toBeGreaterThan(leftBox.x + leftBox.width)
  await expect(page.locator('.diff-columns-head')).toHaveCount(0)
  await expect(page.locator('.json-version-diff__head')).toHaveCount(0)
  const comparison = page.locator('.version-preview-summary')
  const timeout = comparison.locator('.basic-field').filter({ has: page.locator('dt', { hasText: 'timeout' }) })
  await expect(timeout.locator('dd')).toHaveCount(2)
  await expect(timeout.locator('dd').first()).toContainText('30')
  await expect(timeout.locator('dd').last()).toContainText('60')
  await page.locator('.approval-version-actions').getByRole('button', { name: '查看' }).click()
  const preview = page.getByRole('dialog', { name: '历史生效 V1' })
  await expect(preview.locator('.version-preview-summary')).toContainText('30')
  await expect(preview.locator('pre.version-preview')).toHaveCount(0)
  await preview.getByRole('button', { name: '查看原始 JSON（完整配置）' }).click()
  await expect(preview.locator('pre.version-preview')).toContainText('"timeout": 30')
  assertClean()
})

test('审批详情在历史版本下展示血缘引用与时间线，两个面板均可独立调高或调低', async ({ page }) => {
  const fixtures = workflowFixtures()
  fixtures.set('/api/rule/governance/requests/91', {
    request: {
      id: 91,
      requestNo: 'GOV-E2E-91',
      resourceType: 'DATA_OBJECT',
      resourceId: 3,
      action: 'UPDATE',
      status: 'PENDING',
      applicant: 'e2e-applicant',
      baseVersionNo: 1,
      submittedSnapshotJson: JSON.stringify({
        fields: [{ projectId: 3, varLabel: '项目归属' }]
      })
    },
    diff: { summary: '共 1 项变更', fields: [] },
    events: [{ id: 1, action: 'SUBMIT', comment: '提交审批' }],
    dependencies: [{
      targetResourceType: 'PROJECT',
      targetResourceId: 3,
      targetVersionNo: 1,
      referencePath: '$.fields[0].projectId'
    }],
    versions: [{ id: 100, versionNo: 1, snapshotJson: '{"fields":[]}' }]
  })
  fixtures.set('/api/rule/lineage/graph', {
    startNode: {
      id: 'DATA_OBJECT:3',
      refId: 3,
      type: 'DATA_OBJECT',
      code: 'application',
      label: '申请信息',
      hasUpstream: true,
      hasDownstream: false
    },
    nodes: [{
      id: 'DATA_OBJECT:3',
      refId: 3,
      type: 'DATA_OBJECT',
      code: 'application',
      label: '申请信息',
      hasUpstream: true,
      hasDownstream: false
    }],
    edges: []
  })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures, origin, liveStatic: !!process.env.E2E_DEV_BASE_URL })

  await page.goto(origin + '/index.html#/approval')
  await page.getByRole('row').filter({ hasText: 'GOV-E2E-91' }).getByRole('button', { name: '查看' }).click()
  await expect(page.locator('.lineage-page.is-embedded')).toBeVisible()
  await expect(page.locator('.dependency-reference')).toContainText(
    '字段 1（项目归属） · 项目 ID = 3'
  )
  await expect(page.locator('.dependency-reference')).not.toContainText('$.fields')
  await expect(page.locator('.lineage-page.is-embedded')).toContainText('申请信息')

  const versions = await page.locator('.versions-card').boundingBox()
  const dependency = page.getByRole('article').filter({ has: page.getByRole('heading', { name: '血缘与依赖' }) })
  const timeline = page.getByRole('article').filter({ has: page.getByRole('heading', { name: '审批时间线' }) })
  const canvas = dependency.locator('.graph-wrap')
  const initialCanvas = await canvas.boundingBox()
  const left = await dependency.boundingBox()
  const right = await timeline.boundingBox()
  expect(versions.y + versions.height).toBeLessThan(left.y)
  expect(right.y).toBe(left.y)
  for (const [panel, other] of [[dependency, timeline], [timeline, dependency]]) {
    const grip = panel.getByRole('separator')
    await grip.scrollIntoViewIfNeeded()
    const box = await grip.boundingBox()
    const before = await panel.boundingBox()
    const otherBefore = await other.boundingBox()
    const x = box.x + box.width / 2
    const y = box.y + box.height / 2
    await page.mouse.move(x, y)
    await page.mouse.down()
    await page.mouse.move(x, y - 80, { steps: 5 })
    await page.mouse.up()
    await expect.poll(async () => (await panel.boundingBox()).height).toBe(before.height - 80)
    expect((await other.boundingBox()).height).toBe(otherBefore.height)
    await grip.dblclick()
    await expect.poll(async () => (await panel.boundingBox()).height).toBe(before.height)
  }
  await dependency.getByRole('separator').press('End')
  await expect.poll(async () => (await canvas.boundingBox()).height).toBeGreaterThan(initialCanvas.height)
  await page.setViewportSize({ width: 760, height: 900 })
  await expect.poll(async () => (await timeline.boundingBox()).y - (await dependency.boundingBox()).y)
    .toBeGreaterThanOrEqual((await dependency.boundingBox()).height)
  await timeline.getByRole('separator').press('ArrowUp')
  expect((await timeline.boundingBox()).height).toBe(right.height - 32)
  assertClean()
})

test('外数 API 配置入口收敛为单层主页签且保留完整配置入口', async ({
  page
}) => {
  const { assertClean } = await installDistRoutes(page, {
    apiData: workflowFixtures()
  })

  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')

  await expect(page.getByText('配置检查', { exact: true })).toBeVisible()
  const configTab = (name) => page.locator('.config-tabs > .el-tabs__header .el-tabs__item').filter({ hasText: name })
  await expect(configTab('接口鉴权')).toBeVisible()
  await expect(page.getByText('接口鉴权', { exact: true }).last()).toBeVisible()
  await page.getByRole('button', { name: /稳定性策略/ }).click()
  await configTab('连接&流控').click()
  await expect(page.getByText('连接&流控', { exact: true })).toBeVisible()
  await expect(page.getByText('异常&重试', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: /高级能力/ }).click()
  await configTab('脚本处理').click()
  await expect(page.getByText('脚本处理', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '保存草稿', exact: true }))
    .toBeVisible()
  assertClean()
})

test('外数 API 配置检查直接定位对应页签，切换分组保留响应配置', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: workflowFixtures() })
  await page.setViewportSize({ width: 1280, height: 620 })
  await page.goto(origin + '/#/datasource/api/22?projectId=1')
  const guide = page.getByRole('region', { name: '外数 API 配置进度' })
  const selectedTab = page.locator('.config-tabs > .el-tabs__header [aria-selected="true"]')
  const openStep = async (key, label) => {
    await guide.locator('[data-step="' + key + '"]').click()
    await expect(selectedTab).toHaveText(label)
    await expect(selectedTab).toBeInViewport()
    await expect(selectedTab).toBeFocused()
  }
  await page.getByRole('button', { name: /稳定性策略/ }).click()
  await openStep('response', '响应结构')
  await page.getByRole('button', { name: '添加响应条件分支' }).click()
  await page.getByPlaceholder('分支名称').fill('核验成功')
  await page.getByRole('button', { name: /高级能力/ }).click()
  await expect(selectedTab).toHaveText('脚本处理')
  await openStep('request', '请求字段')
  await expect(page.getByRole('button', { name: '添加请求条件分支' })).toBeVisible()
  await openStep('response', '响应结构')
  await expect(page.getByPlaceholder('分支名称')).toHaveValue('核验成功')
  await openStep('preview', '接口测试')
  await expect(page.getByRole('button', { name: '生成请求预览' })).toBeVisible()
  await guide.locator('[data-step="basic"]').click()
  await expect(page.locator('.api-detail-page .basic-panel .panel-title')).toBeInViewport()
  await guide.locator('[data-step="effective"]').click()
  await expect(page.getByRole('button', { name: '保存草稿', exact: true })).toBeInViewport()
  assertClean()
})

test('外数异常重试提示随条件分支次数变化，不阻碍不重试配置', async ({ page }) => {
  const apiData = workflowFixtures()
  const detail = apiData.get('/api/rule/datasource/api-config/22')
  apiData.set('/api/rule/datasource/api-config/22', { ...detail, retryCount: 0, executionConfig: JSON.stringify({ version: 2, requestFields: [], responseBranches: [], retryBranches: [], steps: [], samples: [] }) })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/datasource/api/22?projectId=1')
  const configTab = (name) => page.locator('.config-tabs > .el-tabs__header .el-tabs__item').filter({ hasText: name })
  const openRetry = async () => {
    await page.getByRole('button', { name: /稳定性策略/ }).click()
    await configTab('异常&重试').click()
  }
  const openBranches = async () => {
    await page.getByRole('button', { name: /稳定性策略/ }).click()
    await configTab('重试条件').click()
  }
  await page.getByRole('button', { name: /业务配置/ }).click()
  await expect(configTab('接口鉴权')).toBeVisible()
  await expect(configTab('请求字段')).toBeVisible()
  await expect(configTab('响应结构')).toBeVisible()
  expect(await page.locator('.config-tabs > .el-tabs__header .el-tabs__item').allTextContents()).toEqual([
    '接口鉴权', '请求字段', '响应结构', '多份测试样例', '报文留存', '接口测试'
  ])
  const strategy = page.locator('.el-form-item').filter({ hasText: '异常策略' }).locator('.el-select')
  await openRetry()
  expect(await page.locator('.config-tabs > .el-tabs__header .el-tabs__item').allTextContents()).toEqual([
    '连接&流控', '异常&重试', '缓存&计费', '异常条件', '重试条件'
  ])
  await strategy.click()
  await page.getByRole('option', { name: '异常重试', exact: true }).click()
  await expect(page.locator('.strategy-warning')).toContainText('至少 1 次')
  await expect(page.locator('.strategy-warning')).not.toContainText('retryBranches')
  await openBranches()
  const activeExecutionEditor = page.locator('.api-execution-editor:visible')
  await activeExecutionEditor.getByRole('button', { name: '添加条件分支', exact: true }).click()
  const retryPane = activeExecutionEditor.locator('#pane-retryBranches')
  await expect(retryPane).toContainText('重试次数')
  const branchRetryCount = retryPane.locator('.el-form-item').filter({ hasText: '重试次数' }).locator('input').first()
  await branchRetryCount.fill('2')
  await branchRetryCount.press('Tab')
  await openRetry()
  await expect(page.locator('.strategy-warning')).toHaveCount(0)
  await openBranches()
  await branchRetryCount.fill('0')
  await branchRetryCount.press('Tab')
  await openRetry()
  await expect(page.locator('.strategy-warning')).toBeVisible()
  await strategy.click()
  await page.getByRole('option', { name: '快速失败', exact: true }).click()
  await expect(page.locator('.strategy-warning')).toHaveCount(0)
  await expect(page.getByLabel('重试次数', { exact: true }).filter({ visible: true })).toHaveValue('0')
  assertClean()
})

test('新建字段按业务取值方式引导并可在送审前预览外数结果', async ({
  page
}) => {
  const { requests, assertClean } = await installDistRoutes(page, {
    apiData: workflowFixtures()
  })

  await page.goto('http://tianshu.local/index.html#/variable?projectId=1')
  await page.getByRole('button', { name: '新建字段', exact: true }).click()

  const dialog = page.locator('.el-dialog:visible').last()
  await expect(dialog.getByText('按业务取值方式完成字段配置', { exact: true }))
    .toBeVisible()
  await expect(dialog.getByText('3 个可用', { exact: true })).toHaveCount(0)
  for (const source of ['外数接口', '数据库查询', '名单匹配', 'SFTP 文件']) {
    await expect(dialog.getByRole('button', { name: new RegExp(source) }).getByText('1 个可用', { exact: true })).toBeVisible()
  }
  await expect(dialog.getByText('1 个可用', { exact: true })).toHaveCount(4)
  await dialog.getByRole('button', { name: /外数接口/ }).click()
  await expect(dialog.getByText('预览取值（可选）', { exact: true })).toBeVisible()

  await dialog.locator('.el-form-item').filter({ hasText: '字段编码' })
    .locator('input').fill('riskScore')
  await dialog.locator('.el-form-item').filter({ hasText: '字段名称' })
    .locator('input').fill('风险分')
  await dialog.locator('.el-form-item').filter({ hasText: '接口配置' })
    .locator('input').click()
  await page.locator('.fp-panel:visible .fp-row').filter({ hasText: 'credit_query' }).locator('.content-ref__name').dblclick()

  await expect(dialog.getByText('3 / 3 已就绪', { exact: true })).toBeVisible()
  await expect(dialog.getByRole('button', { name: '保存草稿', exact: true })).toBeEnabled()
  expect(requests.some(req => new URL(req.url).pathname === '/api/rule/variable/preview')).toBe(false)
  await dialog.getByRole('button', { name: /预览取值|真实调用测试/, exact: true }).click()
  await expect(dialog.getByText('3 / 3 已就绪', { exact: true })).toBeVisible()
  await expect(dialog.locator('.draft-preview-result')).toContainText('88')
  await expect(dialog.getByRole('button', {
    name: '保存草稿', exact: true
  })).toBeVisible()
  expect(requests.some(request =>
    request.method === 'POST' &&
    new URL(request.url).pathname === '/api/rule/variable/preview'
  )).toBe(true)
  assertClean()
})

test('数据库只读查询按 SQL 占位符引导填写参数并区分结果状态', async ({
  page
}) => {
  let queryPayload
  const fixtures = workflowFixtures()
  fixtures.set('POST /api/rule/database/31/query', async ({ request }) => {
    queryPayload = request.postDataJSON()
    return [{ score: queryPayload.params[0] }]
  })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: fixtures })

  await page.goto(`${origin}/#/database`)
  const datasourceRow = page.getByRole('row').filter({ hasText: 'risk_mysql' })
  await datasourceRow.getByRole('button', { name: '查询', exact: true }).click()

  const dialog = page.locator('.el-dialog:visible').last()
  await expect(dialog.getByText('只读查询', { exact: true })).toBeVisible()
  for (const width of [1440, 450]) {
    await page.setViewportSize({ width, height: 900 })
    const layout = await dialog.evaluate(el => {
      const rect = selector => el.querySelector(selector).getBoundingClientRect()
      const timeoutLabel = Array.from(el.querySelectorAll('label')).find(label => label.textContent.includes('查询超时'))
      const text = document.createRange()
      text.selectNodeContents(timeoutLabel)
      const body = el.querySelector('.el-dialog__body')
      return {
        targetGap: rect('.el-form').top - rect('.query-target').bottom,
        timeoutGap: rect('.query-no-params').top - text.getBoundingClientRect().bottom,
        stateGap: rect('.query-result-state').top - rect('.query-no-params').bottom,
        descriptionGap: rect('.query-result-state span').top - rect('.query-result-state strong').bottom,
        overflow: body.scrollWidth - body.clientWidth
      }
    })
    expect(layout.targetGap).toBeGreaterThanOrEqual(12)
    expect(layout.timeoutGap).toBeGreaterThanOrEqual(8)
    expect(layout.stateGap).toBeGreaterThanOrEqual(12)
    expect(layout.descriptionGap).toBeGreaterThanOrEqual(4)
    expect(layout.overflow).toBeLessThanOrEqual(1)
  }
  await page.setViewportSize({ width: 1440, height: 900 })
  const editor = dialog.getByRole('textbox', { name: /Editor content/ })
  await editor.click()
  await page.keyboard.insertText('SELECT ? AS score')
  await expect(dialog.getByText('已识别 1 个有效 ? 占位符', { exact: true }))
    .toBeVisible()

  await dialog.locator('.query-param-type').click()
  await page.getByRole('option', { name: '数值', exact: true }).last().click()
  await dialog.getByLabel('参数 1 值').fill('88')
  await dialog.getByRole('button', { name: '执行查询', exact: true }).click()

  await expect(dialog.getByText('查询成功', { exact: true })).toBeVisible()
  await expect(dialog.getByRole('cell', { name: '88', exact: true })).toBeVisible()
  expect(queryPayload).toEqual({
    sql: 'SELECT ? AS score',
    params: [88],
    maxContentBytes: 0,
    maxRows: 1000,
    queryTimeoutSeconds: 0
  })
  assertClean()
})

test('模型测试明确参数来源、降级原因并只发送当前表单参数', async ({
  page
}) => {
  let executePayload
  const fixtures = workflowFixtures()
  const frozenSchema = {
    inputs: [{
      refId: 1,
      refType: 'VARIABLE',
      scriptName: 'age',
      label: '年龄',
      valueType: 'INTEGER'
    }],
    outputs: [],
    sampleParams: { age: 28 },
    sampleParamsJson: '{"age":28}'
  }
  fixtures.set('/api/rule/model/41', {
    ...fixtures.get('/api/rule/model/41'),
    modelConfig: '{invalid json'
  })
  const frozenModel = fixtures.get('/api/rule/model/41')
  fixtures.set(`/api/rule/model/version/41/${frozenModel.currentVersion}/test-context`, {
    modelId: 41,
    version: frozenModel.currentVersion,
    currentVersion: frozenModel.currentVersion,
    modelDigest: 'model-file-version-2',
    configurationDigest: 'model-configuration-version-2',
    model: frozenModel,
    schema: frozenSchema
  })
  fixtures.set('/api/rule/model/versions/41', [{ version: frozenModel.currentVersion }])
  fixtures.set('POST /api/rule/model/execute/41', async ({ request }) => {
    expect(new URL(request.url()).searchParams.get('version')).toBe(String(frozenModel.currentVersion))
    executePayload = request.postDataJSON()
    return {
      success: true,
      version: frozenModel.currentVersion,
      modelDigest: 'model-file-version-2',
      configurationDigest: 'model-configuration-version-2',
      outputs: { riskScore: executePayload.age * 2 },
      executeTimeMs: 12
    }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })

  await page.setViewportSize({ width: 1280, height: 720 })
  await page.goto('http://tianshu.local/index.html#/model/41')
  await page.getByRole('button', { name: '模型测试', exact: true }).click()

  const dialog = page.getByRole('dialog', { name: '模型测试' })
  await expect(dialog.getByText('测试配置已降级加载', { exact: true }))
    .toBeVisible()
  await expect(dialog.getByText(/参数来源：测试 Schema 样例/)).toBeVisible()
  await expect(dialog.getByText(/模型配置样例解析失败/)).toBeVisible()

  const versionSelect = dialog.getByTestId('model-test-version')
  await expect(versionSelect).toContainText('载入时现行版本')
  const versionLabel = versionSelect.locator('.el-select__selected-item').filter({ hasText: '载入时现行版本' })
  expect(await versionSelect.evaluate(element => element.getBoundingClientRect().width)).toBeGreaterThanOrEqual(300)
  expect(await versionLabel.evaluate(element => element.scrollWidth <= element.clientWidth)).toBe(true)

  const ageField = dialog.locator('.test-field-cell').filter({ hasText: '年龄' })
  await ageField.locator('input').fill('35')
  await dialog.getByRole('button', { name: '执行测试', exact: true }).click()

  await expect(dialog.getByText('执行成功', { exact: true })).toBeVisible()
  await expect(dialog.locator('.model-test-output')).toContainText('70')
  expect(executePayload).toEqual({ age: 35 })
  const dialogBox = await dialog.boundingBox()
  const viewport = page.viewportSize()
  expect(dialogBox.x).toBeGreaterThanOrEqual(0)
  expect(dialogBox.y).toBeGreaterThanOrEqual(0)
  expect(dialogBox.x + dialogBox.width).toBeLessThanOrEqual(viewport.width)
  expect(dialogBox.y + dialogBox.height).toBeLessThanOrEqual(viewport.height)
  await page.setViewportSize({ width: 560, height: 760 })
  const narrowSelect = await versionSelect.boundingBox()
  const narrowDialog = await dialog.locator('.el-dialog').boundingBox()
  expect(narrowSelect.x).toBeGreaterThanOrEqual(narrowDialog.x)
  expect(narrowSelect.x + narrowSelect.width).toBeLessThanOrEqual(narrowDialog.x + narrowDialog.width)
  assertClean()
})

test('项目范围的规则管理只移出共享规则，版本筛选和确认取消均不改变共享规则', async ({ page }) => {
  const fixtures = workflowFixtures()
  const row = { id: 30, ruleCode: 'Shared_limit', ruleName: '共享额度', projectBindingId: 65,
    projectId: 0, scope: 'GLOBAL', publishedVersion: 7, modelType: 'TABLE', status: 1 }
  const queries = []
  fixtures.set('/api/rule/definition/project-list/1', ({ request }) => {
    queries.push(new URL(request.url()).searchParams)
    return { records: [row], total: 1 }
  })
  const unlink = '/api/rule/governance/resources/RULE_PROJECT_BINDING/65/delete'
  fixtures.set('POST ' + unlink, { deleted: false, approvalRequestId: 912 })
  fixtures.set('/api/rule/governance/requests/912', { id: 912, resourceType: 'RULE_PROJECT_BINDING',
    action: 'DELETE', status: 'DRAFT', resourceId: 65, projectId: 1, dependencies: [] })
  const { requests, assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/index.html#/rule?projectId=1')
  const rule = page.getByRole('row').filter({ hasText: 'Shared_limit' })
  await expect(rule.getByRole('button', { name: '删除', exact: true })).toHaveCount(0)
  await expect(page.locator('.uiue-filter-toolbar').getByText('项目编码', { exact: true })).toHaveCount(0)
  await page.getByPlaceholder('发布版本').fill('7')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => queries.at(-1)?.get('publishedVersion')).toBe('7')
  expect(queries.at(-1).get('includeFields')).toBe('false')
  const remove = rule.getByRole('button', { name: '移出项目', exact: true })
  await remove.click()
  const confirm = page.locator('.el-message-box')
  await expect(confirm).toContainText('共享规则本身不会被删除')
  await confirm.getByRole('button', { name: '取消' }).click()
  await expect(confirm).toBeHidden()
  expect(requests.filter(item => item.url.endsWith(unlink))).toHaveLength(0)
  await remove.click()
  await confirm.getByRole('button', { name: '确定' }).click()
  await expect(page).toHaveURL(/#\/approval\/912$/)
  expect(requests.filter(item => item.url.endsWith(unlink))).toHaveLength(1)
  expect(requests.some(item => item.url.endsWith('/rules/30/delete'))).toBe(false)
  assertClean()
})

for (const [permission, allowed] of [
  ['variable:upload', ['导入 JSON 输入变量']],
  ['object:upload', ['导入 Java 实体类', '导入 JSON 对象', '导入 DDL 建表语句']],
  ['constant:upload', ['导入 Java 常量类', '导入 JSON 常量']],
]) {
  test(`批量导入菜单只显示已授权的格式 ${permission}`, async ({ page }) => {
    const fixtures = workflowFixtures()
    const permissions = ['variable:view', permission]
    fixtures.set('/api/auth/console/preferences/theme', null)
    fixtures.set('POST /api/rule/console/activity', null)
    fixtures.set('/api/auth/console/config', { loginEnabled: true })
    fixtures.set('/api/auth/console/me', { userId: 1, username: 'format-review', permissions, defaultPermissions: permissions })
    const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
    await page.goto('http://tianshu.local/index.html#/variable')
    await page.getByRole('button', { name: '批量导入' }).click()
    await expect(page.getByRole('menuitem').filter({ hasText: '导入' })).toHaveText(allowed)
    assertClean()
  })
}
