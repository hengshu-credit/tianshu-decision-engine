const { openRuleCaseTools, returnToRuleTest, reviewProductionRun, confirmProductionRun } = require('./support/ruleCaseTools.cjs')
const { selectLegacySummary } = require('./support/billingSource.cjs')
const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
const { withTestExecutionIdentity } = require('./support/testExecutionFixtures.cjs')
const { fillCodeInput, readCodeInput } = require('./support/codeInput.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

async function expectNoRootOverflow(page) {
  const metrics = await page.evaluate(() => ({
    viewport: window.innerWidth,
    document: document.documentElement.scrollWidth,
    body: document.body.scrollWidth
  }))
  expect(metrics.document).toBeLessThanOrEqual(metrics.viewport + 1)
  expect(metrics.body).toBeLessThanOrEqual(metrics.viewport + 1)
}

async function expectTextSelectable(locator, expectedText) {
  const selection = await locator.evaluate(element => {
    const range = document.createRange()
    range.selectNodeContents(element)
    const current = window.getSelection()
    current.removeAllRanges()
    current.addRange(range)
    return {
      text: current.toString(),
      userSelect: getComputedStyle(element).userSelect,
      inert: Boolean(element.closest('[inert]'))
    }
  })
  expect(selection).toEqual({
    text: expectedText,
    userSelect: selection.userSelect,
    inert: false
  })
  expect(selection.userSelect).not.toBe('none')
}

async function expectDialogInsideViewport(page, dialog) {
  const viewport = page.viewportSize()
  await expect(dialog).toBeVisible()
  await expect.poll(async () => {
    const box = await dialog.boundingBox()
    return box &&
      box.x >= 0 &&
      box.y >= 0 &&
      box.x + box.width <= viewport.width + 1 &&
      box.y + box.height <= viewport.height + 1
  }).toBe(true)
}

async function expectStyleUsesToken(locator, property, token) {
  await expect(locator).toBeVisible()
  const colors = await locator.evaluate((element, options) => {
    const probe = document.createElement('span')
    probe.style[options.property] = `var(${options.token})`
    document.body.appendChild(probe)
    const actual = getComputedStyle(element)[options.property]
    const expected = getComputedStyle(probe)[options.property]
    probe.remove()
    return { actual, expected }
  }, { property, token })
  expect(colors.actual).toBe(colors.expected)
}

async function activateTab(page, name) {
  const tab = page.getByRole('tab', { name, exact: true })
  await tab.click()
  await expect(tab).toHaveAttribute('aria-selected', 'true')
  const pane = page.locator(`#${await tab.getAttribute('aria-controls')}`)
  await expect(pane).toBeVisible()
  await expect(pane).toHaveAttribute('aria-hidden', 'false')
  await expect(pane).not.toHaveAttribute('inert', '')
  return pane
}

test('函数管理的筛选、函数测试和新建弹窗可用', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const { requests, assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/function')

  const code = page.getByText('calcRisk', { exact: true }).first()
  await expect(code).toBeVisible()
  await expectTextSelectable(code, 'calcRisk')

  const codeInput = page.locator('.el-form-item')
    .filter({ hasText: '函数编码' })
    .locator('input:visible')
    .first()
  await codeInput.fill('calcRisk')
  const before = requests.filter(request =>
    new URL(request.url).pathname === '/api/rule/function/list'
  ).length
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => requests.filter(request =>
    new URL(request.url).pathname === '/api/rule/function/list'
  ).length).toBeGreaterThan(before)
  expect(new URL(requests.filter(request =>
    new URL(request.url).pathname === '/api/rule/function/list'
  ).at(-1).url).searchParams.get('funcCode')).toBe('calcRisk')

  const row = page.getByRole('row').filter({ hasText: 'calcRisk' })
  await row.getByRole('button', { name: '测试', exact: true }).click()
  const testDialog = page.getByRole('dialog', { name: '函数测试' })
  await expectDialogInsideViewport(page, testDialog)
  await testDialog.getByRole('button', { name: '执行测试' }).click()
  await expect(testDialog.getByText('20', { exact: true })).toBeVisible()
  await testDialog.getByRole('button', { name: '关闭', exact: true }).click()

  await page.getByRole('button', { name: '新建函数' }).click()
  const createDialog = page.getByRole('dialog', { name: '新建函数' })
  await expectDialogInsideViewport(page, createDialog)
  await page.keyboard.press('Escape')
  await expect(createDialog).toBeHidden()
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

test('规则测试可选择规则、加载字段并展示执行结果', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/test')

  const ruleSelect = page.locator('.test-left .el-form-item')
    .filter({ hasText: '规则' })
    .locator('.el-select')
  await ruleSelect.click()
  await page.getByRole('option', { name: /age_rule/ }).click()

  await expect(page.getByText('测试输入已就绪', { exact: true })).toBeVisible()
  await expect(page.getByText(
    '已从统一测试结构加载 3 个参数；重新加载会保留已填写值。',
    { exact: true }
  )).toBeVisible()
  await expect(page.locator('.param-key input').nth(0)).toHaveValue('create_time')
  await expect(page.locator('.param-key input').nth(1)).toHaveValue('trace_id')
  await expect(page.locator('.param-key input').nth(2)).toHaveValue('age')
  await expect(page.getByText('(年龄)', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '执行测试' }).click()
  await expect(page.getByText('执行成功')).toBeVisible()
  const result = page.locator('.result-pre').filter({ hasText: 'approved' }).first()
  await expect(result).toBeVisible()
  await expectTextSelectable(result, await result.innerText())
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

test('规则测试长表单可滚动到底并点击执行，窄屏底部也可达', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { apiData: createOperationsApiData() })
  await page.setViewportSize({ width: 1440, height: 720 })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await expect(page.getByText('测试输入已就绪', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: '加载MOCK数据', exact: true }).click()
  await expect(page.locator('.param-value input').nth(2)).toHaveValue('36')
  for (let i = 0; i < 18; i++) await page.getByRole('button', { name: '添加参数' }).click()
  await expect(page.locator('.param-row')).toHaveCount(21)
  const left = page.locator('.test-left')
  const execute = page.getByRole('button', { name: '执行测试', exact: true })
  await expect(execute).toBeInViewport({ ratio: 1 })
  const actionTop = (await page.locator('.test-actions').boundingBox()).y
  await left.hover()
  await page.mouse.wheel(0, 10000)
  await expect(execute).toBeInViewport({ ratio: 1 })
  await expect.poll(async () => Math.abs((await page.locator('.test-actions').boundingBox()).y - actionTop)).toBeLessThanOrEqual(1)
  const bounds = await left.boundingBox()
  expect(bounds.y + bounds.height).toBeLessThanOrEqual(720)
  await execute.click()
  await expect(page.getByText('执行成功', { exact: true })).toBeVisible()
  await page.setViewportSize({ width: 800, height: 720 })
  await execute.scrollIntoViewIfNeeded()
  await expect(execute).toBeInViewport({ ratio: 1 })
  await execute.click()
  await expectNoRootOverflow(page)
  await page.setViewportSize({ width: 1440, height: 1400 })
  await page.getByRole('button', { name: '载入样例', exact: true }).click()
  const shortLayout = await page.locator('.test-actions').evaluate(element => ({
    top: element.getBoundingClientRect().top,
    previousBottom: element.previousElementSibling.getBoundingClientRect().bottom,
    bottom: element.getBoundingClientRect().bottom,
    parentBottom: element.parentElement.getBoundingClientRect().bottom,
  }))
  expect(shortLayout.top - shortLayout.previousBottom).toBeCloseTo(16, 0)
  expect(shortLayout.parentBottom - shortLayout.bottom).toBeGreaterThan(50)
  assertClean()
})

test('规则测试在表单与 JSON 间同步输入、生成样例并校验执行参数', async ({ page }, testInfo) => {
  const fixtures = createOperationsApiData()
  let submitted
  const execute = fixtures.get('POST /api/rule/test-runs/execute')
  fixtures.set('POST /api/rule/test-runs/execute', context => {
    submitted = context.request.postData()
    return execute(context)
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await expect(page.locator('.param-value input').nth(2)).toHaveValue('18')
  await page.locator('.param-value input').nth(2).fill('27')
  await page.getByText('JSON 编辑', { exact: true }).click()
  const editor = page.getByTestId('rule-test-input-json')
  await expect(editor.locator('.view-lines')).toContainText('27')
  const input = editor.locator('textarea')
  const editJson = async text => {
    await input.click()
    await input.press('ControlOrMeta+A')
    await input.press('Backspace')
    await input.pressSequentially(text)
    await input.press('Escape')
  }
  await editJson('{"create_time":"2026-12-18 00:00:00","trace_id":"001","age":21,"profile":{"vip":false},"ids":[9007199254740993],"empty":{}}')
  await page.getByText('表单填写', { exact: true }).click()
  await expect(page.locator('.param-row')).toHaveCount(6)
  await page.getByText('JSON 编辑', { exact: true }).click()
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  await expect(page.getByText('执行成功', { exact: true })).toBeVisible()
  expect(submitted).toContain('"rows":[{"create_time":"2026-12-18 00:00:00","trace_id":"001","age":21,"profile":{"vip":false},"ids":[9007199254740993],"empty":{}}]')
  submitted = null
  await editJson('[]')
  await expect(editor.getByRole('alert')).toHaveText('输入参数必须是 JSON 对象')
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  expect(submitted).toBeNull()
  await page.getByRole('button', { name: '载入样例', exact: true }).click()
  await expect(editor.getByRole('alert')).toHaveCount(0)
  await expect(editor.locator('.view-lines')).toContainText('24')
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  await expect(page.getByText('执行成功', { exact: true })).toBeVisible()
  expect(JSON.parse(submitted).request.rows).toEqual([{ age: 24, trace_id: expect.any(String), create_time: expect.any(String) }])
  await page.screenshot({ path: testInfo.outputPath('rule-test-json.png') })
  assertClean()
})

for (const batch of [false, true]) {
  test('生产调用审批 · ' + (batch ? '整批文件' : '单笔输入') + '确认、驳回、改值重审与一次性执行', async ({ page }) => {
    test.setTimeout(60000)
    const data = createOperationsApiData()
    const approvals = [], executions = []
    const root = '/api/rule/test-runs'
    const rows = batch ? [{ age: 18 }, { age: 42 }] : [{ age: 24 }]
    data.set('/api/rule/definition/101/api-scenarios', [{ id: 71, status: 1, scenarioName: '成年申请',
      requestJson: '{"params":{"age":24}}', expectationJson: '{"version":1,"mode":"NONE","checks":[]}', responseJson: '{}' }])
    const digest = 'a'.repeat(64)
    data.set('/api/rule/governance/requests/summary', {})
    data.set('/api/rule/governance/requests', { records: [], total: 0 })
    data.set('POST ' + root + '/parse', ({ request }) => {
      expect(request.headers()['content-type']).toContain('multipart/form-data')
      expect(request.postData()).toContain('approved.xlsx')
      return { rows, fileDigest: digest }
    })
    data.set('POST ' + root + '/submit', ({ request }) => {
      const input = request.postDataJSON()
      const task = { id: 'test-' + (approvals.length + 1), status: 'PENDING', batch, mode: 'PRODUCTION', targetId: 101, targetType: 'RULE',
        projectId: 1, applicant: '测试员', targetName: '年龄判断规则', rowCount: input.rows.length, request: input }
      approvals.push(task)
      return task
    })
    data.set('/api/rule/definition/101', data.get('/api/rule/definition/list').records[0])
    data.set(root + '/list', ({ url }) => {
      const records = approvals.filter(task => url.searchParams.get('review') !== 'true' || task.status === 'PENDING')
      return { records, total: records.length }
    })
    for (let n = 1; n <= 3; n++) {
      const path = root + '/test-' + n
      data.set(path, () => {
        const task = approvals[n - 1]
        const source = task.request.executionSource
        return { ...task, request: { ...task.request, executionSource: { ...source, lockVersion: String(source.lockVersion) } } }
      })
      data.set('POST ' + path + '/review', ({ request }) => {
        const { action, comment } = request.postDataJSON()
        const task = approvals[n - 1]
        task.comment = comment
        task.status = action === 'APPROVE' ? 'APPROVED' : 'REJECTED'
        return task
      })
    }
    data.set('POST ' + root + '/execute', ({ request }) => {
      const command = request.postDataJSON()
      executions.push(command)
      const task = approvals.find(entry => entry.id === command.approvalId)
      const result = { success: true, traceId: 'generated-001', executeTimeMs: 6, result: { accepted: true },
        executionIdentity: { ...command.request.executionSource, definitionId: '101' } }
      return Object.assign(task, { status: 'COMPLETED', results: task.request.rows.map(() => result),
        responseJson: JSON.stringify(result), summary: { success: task.rowCount, failed: 0 } })
    })
    const harness = await installDistRoutes(page, { apiData: data })
    await page.goto('http://tianshu.local/index.html#/test')
    await expect(page.locator('.test-page-tabs > .el-tabs__header [role="tab"]')).toHaveText(['单笔测试', '批量测试', '测试用例'])
    if (batch) await page.getByRole('tab', { name: '批量测试' }).click()
    await expect(page.getByRole('radio', { name: '离线测试' })).toBeChecked()
    await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
    await page.getByRole('option', { name: /age_rule/ }).click()
    await expect(page.getByText('选择历史', { exact: true })).toBeEnabled()
    if (!batch) {
      await openRuleCaseTools(page)
      await page.locator('.fixed-case-row').getByRole('button', { name: '载入', exact: true }).click()
      await returnToRuleTest(page)
      await expect(page.locator('.param-value input').nth(2)).toHaveValue('24')
    }
    await page.getByText('生产调用', { exact: true }).click()
    const button = name => page.getByRole('button', { name, exact: true })
    const execute = button('执行测试')
    await expect(execute).toBeDisabled()
    const upload = () => page.locator('input[type=file]').setInputFiles({ name: 'approved.xlsx',
      mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('fixture') })
    if (batch) await upload()
    else await expect(page.locator('.param-key input')).toHaveValue('age')
    await button('提交审批').click()
    await page.locator('.el-message-box:visible').getByRole('button', { name: '取消', exact: true }).click()
    expect(approvals).toHaveLength(0)
    await reviewProductionRun(page, '驳回')
    await reviewProductionRun(page)
    expect(approvals[1].request).toMatchObject({ targetType: 'RULE', mode: 'PRODUCTION', batch, rows })
    if (batch) await upload()
    else {
      expect(approvals[1].request).toMatchObject({ scenarioId: 71, expectedResponseJson: '{}', expectationJson: '{"version":1,"mode":"NONE","checks":[]}' })
      await page.locator('.param-value input').fill('29')
    }
    await expect(execute).toBeDisabled()
    const approved = await reviewProductionRun(page)
    await execute.click()
    await page.locator('.el-message-box:visible').getByRole('button', { name: '取消', exact: true }).click()
    expect(executions).toHaveLength(0)
    await confirmProductionRun(page)
    expect(executions).toHaveLength(1)
    expect(executions[0]).toMatchObject({ approvalId: approved.id, request: approved.request })
    expect(executions[0].request.rows).toEqual(batch ? rows : [{ age: 29 }])
    if (batch) {
      expect(executions[0].request.fileDigest).toBe(digest)
      await expect(page.locator('.run-summary')).toContainText('成功 2 · 失败 0')
      await expect(button('下载结果')).toBeVisible()
    } else await expect(page.locator('.test-result-content')).toContainText('generated-001')
    await expect(execute).toBeDisabled()
    await expectNoRootOverflow(page)
    harness.assertClean()
  })
}

test('规则测试按分流实验版本生成离线随机值和嵌套输入，生产调用清除随机值', async ({ page }) => {
  const apiData = createOperationsApiData()
  const submitted = []
  apiData.set('POST /api/rule/test-runs/execute', ({ request }) => {
    submitted.push(request.postDataJSON().request)
    const result = { success: true, result: { decision: 'PASS' }, executeTimeMs: 3, executionIdentity: { sourceType: 'LATEST' } }
    return { status: 'COMPLETED', responseJson: JSON.stringify(result), results: [result] }
  })
  const harness = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.locator('.test-left .el-radio-group').getByText('分流实验', { exact: true }).click()
  await page.getByRole('combobox', { name: '分流实验', exact: true }).click()
  await page.getByRole('option', { name: /risk_ab/ }).click()
  const keys = page.locator('.param-key input')
  await expect(keys).toHaveCount(6)
  await expect(keys.nth(2)).toHaveValue('profile.age')
  await expect(keys.last()).toHaveValue('__route_random')
  await page.locator('.param-row').last().locator('.param-value input').fill('0')
  const execute = page.getByRole('button', { name: '执行测试', exact: true })
  await execute.click()
  await expect(page.locator('.test-result-content')).toContainText('PASS')
  expect(submitted[0]).toMatchObject({ targetType: 'EXPERIMENT', mode: 'OFFLINE', targetId: 61, rows: [
    { __route_random: 0, profile: { age: 28, isVip: false, customerType: 'NEW' } },
  ] })
  await page.getByText('生产调用', { exact: true }).click()
  await expect(keys).toHaveCount(3)
  await expect(keys.first()).toHaveValue('profile.age')
  await expect(keys.last()).toHaveValue('profile.customerType')
  await expect(execute).toBeDisabled()
  expect(submitted).toHaveLength(1)
  harness.assertClean()
})

test('批量测试回填历史并查看真实路径层级、评分和结果明细，查询汇总不触发重跑', async ({ page }) => {
  const apiData = createOperationsApiData()
  const rows = [{ trace_id: '0091', create_time: '2026-12-01 08:00:00', age: 0 }, { trace_id: '0092', create_time: '2026-12-02 08:00:00', age: 19 }]
  let count = 0
  apiData.set('POST /api/rule/test-runs/history', ({ request }) => {
    expect(request.postDataJSON()).toMatchObject({ request: { batch: true, mode: 'OFFLINE', targetId: 101 }, limit: 20 })
    return { rows }
  })
  apiData.set('POST /api/rule/test-runs/execute', ({ request }) => {
    count++
    expect(request.postDataJSON()).toMatchObject({ request: { batch: true, mode: 'OFFLINE', targetId: 101, rows } })
    return { id: 'H1', status: 'RUNNING', rowCount: 2 }
  })
  const score = { pathId: 'b', kind: 'rule', name: '复核评分', modelType: 'SCORE_ADV', calls: 3, rootCount: 2, revisionId: 93,
    scoreCount: 3, avgScore: 0, scoreP95: 12, scoreMedian: 0, children: [
      { pathId: 'c', kind: 'dimension', name: '年龄维度', evaluated: 2, hit: 1, miss: 1, skip: 0, unknown: 1, avgScore: 0, children: [] },
    ] }
  apiData.set('/api/rule/test-runs/H1', {
    id: 'H1', status: 'COMPLETED', rowCount: 2, batch: true, summary: { success: 2, failed: 0 },
    traceSummary: { root: { executions: 2, success: 2, failed: 0, childCalls: 3, avgMs: 2, p95Ms: 4 },
      coverage: { ready: 2, noTrace: 0, truncated: 0, invalid: 0, pending: 0 },
      rootPaths: [{ pathId: 'a', kind: 'rule', name: '申请决策', modelType: 'FLOW', calls: 2, rootCount: 2, children: [score] }] },
    results: rows.map(row => ({ traceId: row.trace_id, result: false, success: true, executeTimeMs: 2 })),
  })
  const harness = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.getByRole('tab', { name: '批量测试' }).click()
  await page.getByRole('combobox', { name: '规则', exact: true }).click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await page.getByRole('button', { name: '选择历史' }).click()
  const picker = page.getByRole('dialog', { name: '选择历史' })
  await expect(picker.getByRole('row').filter({ hasText: '0091' })).toBeVisible()
  await picker.locator('thead .el-checkbox').click()
  await picker.getByRole('button', { name: /回填已选 2 笔/ }).click()
  await page.getByRole('button', { name: '执行测试' }).click()
  await expect(page.locator('.trace-overview')).toContainText('子规则调用 3 次')
  await page.locator('.node-select').filter({ hasText: '复核评分' }).click()
  const report = page.locator('.trace-detail')
  await expect(report).toContainText('复杂评分卡')
  await expect(report).toContainText('调用 3 次')
  await expect(report).toContainText('涉及 2 笔')
  await expect(report).toContainText('50%')
  await page.getByRole('textbox', { name: '搜索调用路径' }).fill('年龄维度')
  await expect(page.locator('.path-list .tree-row')).toHaveCount(3)
  await page.locator('.node-select').filter({ hasText: '年龄维度' }).click()
  await expect(report).toContainText('未记录 1')
  await page.getByRole('tab', { name: '结果明细' }).click()
  await expect(page.locator('.run-summary').getByRole('row').filter({ hasText: '0091' })).toContainText('false')
  await page.getByRole('tab', { name: '汇总统计' }).click()
  await page.setViewportSize({ width: 390, height: 900 })
  await expectNoRootOverflow(page)
  expect(count).toBe(1)
  harness.assertClean()
})

test('窄屏血缘起点在筛选面板内完整显示并可选择', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await installDistRoutes(page, { apiData: createOperationsApiData() })
  await page.goto('http://tianshu.local/index.html#/lineage')
  const form = page.locator('.lineage-page .query-panel')
  const select = form.locator('.el-select').nth(1)
  await expect(select).toBeVisible()
  const panel = await form.boundingBox(), field = await select.boundingBox()
  expect(field.x + field.width).toBeLessThanOrEqual(panel.x + panel.width)
  await select.click()
  await page.getByRole('option').first().click()
  await expect(page.getByRole('button', { name: '生成血缘图' })).toBeEnabled()
})

test('血缘默认隐藏小地图、使用直线且可独立调节背景透明度', async ({ page }, testInfo) => {
  const { assertClean } = await installDistRoutes(page, { apiData: createOperationsApiData() })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('http://tianshu.local/index.html#/lineage')
  await page.getByRole('combobox', { name: '起点', exact: true }).click()
  await page.getByRole('option', { name: '年龄 (age)', exact: true }).click()
  await page.getByRole('button', { name: '生成血缘图', exact: true }).click()
  await expect(page.locator('.current-node')).toBeVisible()
  await expect(page.locator('.toolbar-edge-select')).toContainText('直线')
  await expect(page.locator('.graph-canvas .lf-edge line')).toHaveCount(1)
  await expect(page.locator('.graph-canvas .lf-mini-map:visible')).toHaveCount(0)
  await page.getByRole('button', { name: '小地图', exact: true }).click()
  await expect(page.locator('.graph-canvas .lf-mini-map:visible')).toHaveCount(1)
  await page.getByRole('button', { name: '小地图', exact: true }).click()
  await expect(page.locator('.graph-canvas .lf-mini-map:visible')).toHaveCount(0)
  const node = page.locator('.current-node')
  const originalBox = await node.boundingBox()
  await page.getByRole('button', { name: '画布背景', exact: true }).click()
  const slider = page.getByRole('slider', { name: '背景透明度' })
  await expect(slider).toBeEnabled()
  await slider.press('Home')
  await expect(page.locator('.graph-canvas .lf-background-area')).toHaveCSS('opacity', '0')
  await slider.press('ArrowRight')
  await expect(page.locator('.graph-canvas .lf-background-area')).toHaveCSS('opacity', '0.05')
  await slider.press('End')
  await expect(page.locator('.graph-canvas .lf-background-area')).toHaveCSS('opacity', '1')
  expect(await node.boundingBox()).toEqual(originalBox)
  await page.screenshot({ path: testInfo.outputPath('lineage-default-settings.png') })
  assertClean()
})

test('血缘网格实时跟随主题色且夜间背景层不被遮挡', async ({ page }, testInfo) => {
  await page.addInitScript(() => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ schemaVersion: 1, colorScheme: 'LIGHT', accentPreset: 'THEME_BLUE', sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false })))
  const { assertClean } = await installDistRoutes(page, { apiData: createOperationsApiData() })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('http://tianshu.local/index.html#/lineage')
  await page.getByRole('combobox', { name: '起点', exact: true }).click()
  await page.getByRole('option', { name: '年龄 (age)', exact: true }).click()
  await page.getByRole('button', { name: '生成血缘图', exact: true }).click()
  const grid = page.locator('.graph-canvas .lf-grid pattern circle').first()
  const nodeCard = page.locator('.graph-canvas .lineage-lf-node').first()
  await expect(grid).toBeAttached()
  await expect(nodeCard).toBeVisible()
  const currentNodeBorder = await nodeCard.evaluate(element => {
    const style = getComputedStyle(element)
    return {
      colors: [style.borderTopColor, style.borderRightColor, style.borderBottomColor, style.borderLeftColor],
      widths: [style.borderTopWidth, style.borderRightWidth, style.borderBottomWidth, style.borderLeftWidth],
    }
  })
  expect(new Set(currentNodeBorder.colors).size).toBe(1)
  expect(new Set(currentNodeBorder.widths).size).toBe(1)
  const initialNodeBorder = await nodeCard.evaluate(element => getComputedStyle(element).borderTopColor)
  const expectThemeGrid = () => expect.poll(() => grid.evaluate(element =>
    element.parentElement.getAttribute('fill') === getComputedStyle(document.documentElement).getPropertyValue('--el-color-primary-light-7').trim()
  )).toBe(true)
  await expectThemeGrid()
  const oldColor = await grid.evaluate(element => getComputedStyle(element).fill)
  await page.getByRole('button', { name: '本地用户的账户菜单' }).click()
  await page.getByRole('menuitem', { name: '主题设置' }).click()
  await page.getByRole('button', { name: '凝液紫', exact: true }).click()
  await expect.poll(() => grid.evaluate(element => getComputedStyle(element).fill)).not.toBe(oldColor)
  await expect.poll(() => nodeCard.evaluate(element => getComputedStyle(element).borderTopColor)).not.toBe(initialNodeBorder)
  await page.getByRole('button', { name: '夜间模式', exact: true }).click()
  await page.getByRole('button', { name: '保存设置', exact: true }).click()
  await expectThemeGrid()
  await page.getByRole('button', { name: '画布背景', exact: true }).click()
  const slider = page.getByRole('slider', { name: '背景透明度' })
  await slider.press('Home')
  await expect(page.locator('.graph-canvas .lf-background-area')).toHaveCSS('opacity', '0')
  for (const selector of ['.lf-base', '.lf-canvas-overlay']) {
    await expect(page.locator('.graph-canvas ' + selector).first()).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)')
  }
  const settings = page.locator('.canvas-settings:visible')
  await settings.locator('label').filter({ hasText: '启用自定义背景' }).locator('.el-switch').click()
  await settings.locator('label').filter({ hasText: /^背景颜色/ }).getByRole('button').click()
  const colorPanel = page.getByRole('dialog').filter({ has: page.getByRole('button', { name: '清空', exact: true }) })
  await colorPanel.getByRole('textbox').fill('#FF6600')
  await colorPanel.getByRole('button', { name: '确定', exact: true }).click()
  await expect(colorPanel).toBeHidden()
  await page.getByRole('button', { name: '画布背景', exact: true }).click()
  await expect(settings).toBeVisible()
  await slider.press('ArrowRight')
  const background = page.locator('.graph-canvas .lf-background-area')
  await expect(background).toHaveCSS('opacity', '0.05')
  await expect(background).toHaveCSS('background-color', 'rgb(255, 102, 0)')
  await slider.press('End')
  await expect(background).toHaveCSS('opacity', '1')
  await slider.press('Home')
  for (let step = 0; step < 7; step++) await slider.press('ArrowRight')
  await expect(background).toHaveCSS('opacity', '0.35')
  await page.screenshot({ path: testInfo.outputPath('lineage-theme-settings.png') })
  assertClean()
})

test('血缘分析可生成关系图、拖动节点、缩放并恢复最佳分布', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/lineage')

  const startSelect = page.locator('.query-panel .el-form-item')
    .filter({ hasText: '起点' })
    .locator('.el-select')
  await startSelect.click()
  await page.getByRole('option', { name: '年龄 (age)' }).click()
  await page.getByRole('button', { name: '生成血缘图' }).click()

  const current = page.locator('.current-node .content-ref__code')
  const downstream = page.locator('.branch-node .content-ref__code')
  await expect(current).toHaveText('age')
  await expect(downstream).toHaveText('age_rule')
  await expectTextSelectable(downstream, 'age_rule')

  await expect(page.getByRole('button', { name: '放大血缘图' })).toBeVisible()
  const zoomPercent = page.locator('.zoom-percent')
  const initialZoom = await zoomPercent.innerText()
  await page.getByRole('button', { name: '放大血缘图' }).click()
  await expect(zoomPercent).not.toHaveText(initialZoom)

  const branchNode = page.locator('.branch-node').first()
  const initialBox = await branchNode.boundingBox()
  const box = initialBox
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
  await page.mouse.down()
  await page.mouse.move(box.x + box.width / 2 + 80, box.y + box.height / 2 + 30)
  await page.mouse.up()
  await expect.poll(async () => (await branchNode.boundingBox()).x).not.toBe(initialBox.x)

  const movedBox = await branchNode.boundingBox()
  await page.mouse.move(movedBox.x + movedBox.width / 2, movedBox.y + movedBox.height / 2)
  await page.mouse.down()
  await page.mouse.move(movedBox.x + movedBox.width / 2 - 60, movedBox.y + movedBox.height / 2 + 28)
  await page.mouse.up()
  await expect.poll(async () => (await branchNode.boundingBox()).x).not.toBe(movedBox.x)

  await page.getByRole('button', { name: '一键美化' }).click()
  await expect(branchNode).toBeVisible()
  await page.setViewportSize({ width: 1920, height: 1200 })
  const graphWrap = page.locator('.graph-wrap')
  await expect.poll(async () => {
    const graphBox = await graphWrap.boundingBox()
    const footerBox = await page.locator('.layout-footer').boundingBox()
    return footerBox.y - graphBox.y - graphBox.height
  }).toBeLessThanOrEqual(40)

  await expect(page.locator('.graph-canvas .lf-graph').first()).toBeVisible()
  await expect(page.locator('.edge-path')).not.toHaveCount(0)
  await expect(graphWrap).toHaveCSS('overflow', 'hidden')
  await page.getByRole('button', { name: '一键美化' }).click()
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

test('血缘共享依赖在部分规则收起及对象展开后保持层级和连线', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1920, height: 1080 })
  const apiData = createOperationsApiData()
  const startNode = { id: 'VARIABLE:311', refId: 311, type: 'VARIABLE', code: 'credit_apply_count_1m', label: '近1个月授信申请次数' }
  const object = { id: 'DATA_OBJECT:12', refId: 12, type: 'DATA_OBJECT', code: 'request', label: '申请数据' }
  const ruleIds = [30, 31, 32, 33, 34, 35]
  apiData.set('/api/rule/lineage/options', [{ ...startNode, id: 311, displayName: '近1个月授信申请次数 (credit_apply_count_1m)' }])
  apiData.set('/api/rule/lineage/graph', {
    startNode,
    nodes: [startNode,
      { id: 'PROJECT:4', refId: 4, type: 'PROJECT', code: 'project', label: '共享项目' },
      ...ruleIds.map(id => ({ id: `RULE:${id}`, refId: id, type: 'RULE', code: `rule${id}`, hasUpstream: true })),
      { id: 'DATA_FIELD:125', refId: 125, type: 'DATA_FIELD', code: 'gaid', dataObject: object }
    ],
    edges: [
      { from: 'PROJECT:4', to: startNode.id, label: '项目包含' },
      ...ruleIds.flatMap(id => [
        { from: 'PROJECT:4', to: `RULE:${id}`, label: '项目包含' },
        { from: 'DATA_FIELD:125', to: `RULE:${id}`, label: '规则输入' },
        { from: `RULE:${id}`, to: startNode.id, label: '规则输出' }
      ])
    ]
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/lineage')
  await page.getByRole('combobox', { name: '起点', exact: true }).click()
  await page.getByRole('option', { name: '近1个月授信申请次数 (credit_apply_count_1m)', exact: true }).click()
  await page.getByRole('button', { name: '生成血缘图', exact: true }).click()
  await expect(page.locator('.current-node .content-ref__code')).toHaveText('credit_apply_count_1m')
  const node = id => page.locator(`[data-node-id="${id}"]`)
  const assertLayers = async expanded => {
    const currentX = (await page.locator('.current-node').boundingBox()).x
    const projectX = (await node('PROJECT:4').boundingBox()).x
    const objectX = (await node('DATA_OBJECT:12').boundingBox()).x
    const ruleXs = []
    for (const id of ruleIds) ruleXs.push((await node(`RULE:${id}`).boundingBox()).x)
    expect(Math.max(...ruleXs) - Math.min(...ruleXs)).toBeLessThan(1)
    expect(projectX).toBeLessThan(ruleXs[0])
    expect(objectX).toBeLessThan(ruleXs[0])
    expect(ruleXs[0]).toBeLessThan(currentX)
    if (expanded) {
      const fieldX = (await node('DATA_FIELD:125').boundingBox()).x
      expect(fieldX).toBeLessThan(objectX)
    }
  }
  await assertLayers(false)
  await expect(page.locator('.edge-path')).toHaveCount(19)
  const edgeSelect = page.locator('.toolbar-edge-select')
  for (const [label, shape] of [['直线', 'line'], ['弧线', 'path[d*="C"]'], ['折线', 'polyline']]) {
    if (label !== '直线') {
      await edgeSelect.click()
      await page.getByRole('option', { name: label, exact: true }).click()
    }
    await page.getByRole('button', { name: '一键美化' }).click()
    await expect(edgeSelect).toContainText(label)
    await expect(page.locator(`.graph-canvas .lf-edge:has(${shape})`)).toHaveCount(19)
  }
  for (const id of ruleIds.slice(0, -1)) {
    await node(`RULE:${id}`).getByRole('button', { name: '收起节点' }).click()
    await expect(page.locator('.edge-path')).toHaveCount(19)
    await assertLayers(false)
  }
  await node('DATA_OBJECT:12').getByRole('button', { name: '展开字段' }).click()
  await expect(node('DATA_FIELD:125')).toHaveCount(1)
  await expect(page.locator('.edge-path')).toHaveCount(20)
  await assertLayers(true)
  await node('RULE:35').getByRole('button', { name: '收起节点' }).click()
  await expect(node('DATA_OBJECT:12')).toHaveCount(0)
  await expect(node('DATA_FIELD:125')).toHaveCount(0)
  await expect(page.locator('.edge-path')).toHaveCount(13)
  await node('RULE:30').getByRole('button', { name: '展开节点' }).click()
  await expect(page.locator('.edge-path')).toHaveCount(20)
  await assertLayers(true)
  await node('DATA_OBJECT:12').getByRole('button', { name: '收起字段' }).click()
  await expect(page.locator('.edge-path')).toHaveCount(19)
  await assertLayers(false)
  expect(pageErrors).toEqual([])
  assertClean()
})

for (const direction of ['UPSTREAM', 'DOWNSTREAM']) {
  test(`血缘对象在 ${direction} 按对象、子字段、子子字段向外展开`, async ({ page }) => {
    await page.setViewportSize({ width: 1920, height: 1080 })
    const apiData = createOperationsApiData()
    const startNode = { id: 'RULE:99', refId: 99, type: 'RULE', code: 'credit_rule', label: '授信规则' }
    const object = { id: 'DATA_OBJECT:2', refId: 2, type: 'DATA_OBJECT', code: 'request', label: '申请数据' }
    const parent = { id: 'DATA_FIELD:3', refId: 3, type: 'DATA_FIELD', code: 'profile', dataObject: object, parentNodeId: object.id, hasFieldChildren: true }
    const child = { id: 'DATA_FIELD:4', refId: 4, type: 'DATA_FIELD', code: 'credit', dataObject: object, parentNodeId: parent.id, ancestorFields: [parent], hasFieldChildren: true }
    const leaf = { id: 'DATA_FIELD:5', refId: 5, type: 'DATA_FIELD', code: 'score', dataObject: object, parentNodeId: child.id, ancestorFields: [parent, child] }
    apiData.set('/api/rule/lineage/options', [{ ...startNode, id: 99, displayName: '授信规则 (credit_rule)' }])
    apiData.set('/api/rule/lineage/graph', ({ url }) => url.searchParams.get('nodeId') === '4'
      ? { startNode: child, nodes: [child, leaf], edges: [{ from: child.id, to: leaf.id, label: '包含字段' }] }
      : { startNode, nodes: [startNode, child], edges: [{
        from: direction === 'UPSTREAM' ? child.id : startNode.id,
        to: direction === 'UPSTREAM' ? startNode.id : child.id, label: '规则字段'
      }] })
    const { assertClean, requests } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/index.html#/lineage')
    await page.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '节点类型', exact: true }) }).click()
    await page.getByRole('option', { name: '规则', exact: true }).click()
    await page.getByRole('combobox', { name: '起点', exact: true }).click()
    await page.getByRole('option', { name: '授信规则 (credit_rule)', exact: true }).click()
    await page.locator('.el-radio-button').filter({ hasText: direction === 'UPSTREAM' ? '上游' : '下游' }).click()
    await page.getByRole('button', { name: '生成血缘图', exact: true }).click()
    const node = id => page.locator(`[data-node-id="${id}"]`)
    await expect(node(object.id)).toBeVisible()
    await expect(node(parent.id)).toHaveCount(0)
    await node(object.id).getByRole('button', { name: '展开字段' }).click()
    await expect(node(parent.id)).toBeVisible()
    await expect(node(child.id)).toHaveCount(0)
    await node(parent.id).getByRole('button', { name: '展开节点' }).click()
    await node(child.id).getByRole('button', { name: '展开节点' }).click()
    await expect(node(leaf.id)).toBeVisible()
    const positions = [await page.locator('.current-node').boundingBox()]
    for (const id of [object.id, parent.id, child.id, leaf.id]) positions.push(await node(id).boundingBox())
    if (direction === 'UPSTREAM') positions.reverse()
    for (let i = 1; i < positions.length; i++) expect(positions[i - 1].x).toBeLessThan(positions[i].x)
    await expect(page.locator('.edge-path')).toHaveCount(4)
    await node(parent.id).getByRole('button', { name: '收起节点' }).click()
    await expect(node(child.id)).toHaveCount(0)
    await expect(node(leaf.id)).toHaveCount(0)
    await node(parent.id).getByRole('button', { name: '展开节点' }).click()
    await expect(node(leaf.id)).toBeVisible()
    expect(requests.filter(request => new URL(request.url).searchParams.get('nodeId') === '4')).toHaveLength(1)
    assertClean()
  })
}

test('登录鉴权开启后隐藏无编辑权限的名单操作', async ({ page }) => {
  const fixtures = createOperationsApiData()
  fixtures.set('/api/auth/console/config', { loginEnabled: true })
  fixtures.set('/api/auth/console/me', {
    username: 'field-viewer',
    permissions: ['variable:view', 'list:view']
  })
  fixtures.set('/api/auth/console/preferences/theme', null)
  fixtures.set('POST /api/rule/console/activity', true)
  fixtures.set('/api/rule/project/options', [{ id: 1, projectCode: 'e2e_project', projectName: 'E2E 项目', status: 1 }])
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })

  await page.goto('http://tianshu.local/index.html#/list')

  await expect(page.getByText('名单管理', { exact: true }).last()).toBeVisible()
  await expect(page.getByRole('button', { name: '新建名单库' })).toHaveCount(0)

  await page.goto('http://tianshu.local/index.html#/designer/table/99')
  await expect(page).toHaveURL(/#\/dashboard$/)
  await page.locator('[data-menu-path="/variable"]').click()
  await expect(page).toHaveURL(/#\/variable$/)
  await expect(page.getByText('变量管理', { exact: true }).last()).toBeVisible()
  await expect(page.getByRole('button', { name: '批量导入' })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '新建字段' })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '验证规则' })).toHaveCount(0)
  assertClean()
})

test('分流实验列表、筛选与新建详情页可用', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const { requests, assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/experiment')

  const code = page.getByText('risk_ab', { exact: true })
  await expect(code).toBeVisible()
  await expectTextSelectable(code, 'risk_ab')
  const keyword = page.locator('.el-form-item')
    .filter({ hasText: '关键字' })
    .locator('input')
  await keyword.fill('risk')
  await page.getByRole('button', { name: '查询' }).click()
  expect(new URL(requests.filter(request =>
    new URL(request.url).pathname === '/api/rule/experiment/list'
  ).at(-1).url).searchParams.get('keyword')).toBe('risk')

  await page.getByRole('button', { name: '新建实验' }).click()
  await expect(page).toHaveURL(/#\/experiment\/new$/)
  const main = page.getByRole('main')
  await expect(main.getByText('新建分流实验', { exact: true }).first()).toBeVisible()
  await expect(main.getByRole('button', { name: '保存' })).toBeVisible()
  await expect(main.getByRole('button', { name: '返回' })).toBeVisible()
  const title = main.locator('.detail-title')
  const trigger = main.locator('.uiue-detail-header__title').getByRole('button', { name: '使用说明' })
  const panel = main.locator('.page-help .help-popover__panel[role="dialog"]')
  await page.evaluate(() => document.fonts.ready)
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 })
    if (width === 390) await expect(page.locator('.mobile-menu-toggle')).toBeVisible()
    await expect(trigger).toBeInViewport({ ratio: 1 })
    const [heading, help, form] = await Promise.all([title, trigger, main.locator('.base-form')].map(el => el.boundingBox()))
    expect(help.x).toBeGreaterThanOrEqual(heading.x + heading.width)
    expect(Math.abs(heading.y + heading.height / 2 - help.y - help.height / 2)).toBeLessThan(2)
    await trigger.hover()
    await expect(panel).toBeInViewport({ ratio: 1 })
    await expect(panel.getByRole('listitem')).toHaveCount(3)
    await expect(panel).toContainText('随机分流时冠军组和挑战组比例合计必须为 100%')
    expect(await main.locator('.base-form').boundingBox()).toEqual(form)
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    await page.mouse.move(1, 1)
  }
  await expectNoRootOverflow(page)
  await main.getByRole('button', { name: '返回' }).click()
  await expect(code).toBeVisible()
  expect(pageErrors).toEqual([])
  assertClean()
})

test('分流实验验证执行加载 Schema 表单并提交嵌套参数，生产组与测试组须经审批', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const data = createOperationsApiData()
  const sub = '/api/rule/test-runs'
  let task, executed
  data.set('/api/rule/governance/requests/summary', {})
  data.set('/api/rule/governance/requests', { records: [], total: 0 })
  data.set('POST ' + sub + '/submit', ({ request }) => {
    const input = request.postDataJSON()
    task = { ...input, request: input, id: 'group-check', rowCount: 1, applicant: '验收', status: 'PENDING', targetName: '风险策略实验' }
    return task
  })
  data.set(sub + '/list', ({ url }) => {
    const records = url.searchParams.get('review') !== 'true' || task.status === 'PENDING' ? [task] : []
    return { total: records.length, records }
  })
  data.set(sub + '/group-check', () => task)
  data.set('POST ' + sub + '/group-check/review', ({ request }) => {
    expect(request.postDataJSON().action).toBe('APPROVE')
    task.status = 'APPROVED'
    return task
  })
  data.set('POST ' + sub + '/execute', ({ request }) => {
    const body = request.postDataJSON()
    const execution = { success: true, result: false, executeTimeMs: 17, traceId: 'exp_trace_e2e_001' }
    const response = { status: 'COMPLETED', results: [execution], responseJson: JSON.stringify(execution) }
    if (body.request.mode === 'OFFLINE') return response
    executed = body
    return { ...response, experimentResult: {
      success: true, experimentTraceId: execution.traceId, executeTimeMs: 17, tags: ['E2E', 'EXPERIMENT'],
      productionGroup: { groupCode: 'champion', groupName: '冠军组', success: true, result: false },
      testGroups: [{ groupCode: 'challenger', matched: true, success: true, ruleVersion: 1, result: 0 },
        { groupCode: 'shadow', skipped: true, success: true }],
    } }
  })
  const { assertClean, requests } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/experiment')
  const experimentRow = page.getByRole('row').filter({ hasText: 'risk_ab' })
  const schemaRequestPromise = page.waitForRequest(request => request.method() === 'POST' &&
    new URL(request.url()).pathname === sub + '/schema')
  await experimentRow.getByRole('button', { name: '验证执行', exact: true }).click()
  const schemaRequest = await schemaRequestPromise
  expect(schemaRequest.postDataJSON()).toEqual({
    targetType: 'EXPERIMENT', targetId: 61, projectId: 1, mode: 'OFFLINE', batch: false, rows: [],
  })
  await expect(page).toHaveURL(/#\/test\?/)
  await expect(page.getByRole('radio', { name: '分流实验', exact: true })).toBeChecked()
  await expect(page.getByRole('radio', { name: '离线测试', exact: true })).toBeChecked()
  await expect(page.getByRole('tab', { name: '单笔测试' })).toHaveAttribute('aria-selected', 'true')
  await expect(page.locator('.execution-identity')).toContainText('风险策略实验')
  await expect(page.locator('.resource-version-select')).toContainText('最新版')
  const field = label => page.locator('.param-row').filter({ hasText: label }).locator('.param-value input')
  await expect(field('申请年龄')).toHaveValue('28')
  await expect(page.locator('.param-row').filter({ hasText: '是否会员' })).toContainText('false')
  await expect(page.locator('.param-row').filter({ hasText: '客户类型' })).toContainText('NEW')
  await field('申请年龄').fill('35')
  await field('全局追踪 ID').fill('REQ-E2E-20260804')
  await field('进件时间').fill('2026-08-04 10:30:00')
  await field('分流随机值').fill('20')
  const executeRequestPromise = page.waitForRequest(request => request.method() === 'POST' &&
    new URL(request.url()).pathname === sub + '/execute')
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  const executeRequest = await executeRequestPromise
  const profile = { age: 35, isVip: false, customerType: 'NEW' }
  expect(executeRequest.postDataJSON()).toEqual({ request: {
    targetType: 'EXPERIMENT', targetId: 61, projectId: 1, mode: 'OFFLINE', batch: false,
    rows: [{ profile, trace_id: 'REQ-E2E-20260804', create_time: '2026-08-04 10:30:00', __route_random: 20 }],
  } })
  await expect(page.locator('.test-result-content')).toContainText('执行成功')
  await page.getByText('生产调用', { exact: true }).click()
  await reviewProductionRun(page)
  expect(executed).toBeUndefined()
  await confirmProductionRun(page)
  expect(executed).toMatchObject({ approvalId: task.id, confirmed: true, request: { targetType: 'EXPERIMENT', targetId: 61, rows: [{ profile }] } })
  expect(executed.request.rows).toEqual([{ profile }])
  const result = page.getByRole('region', { name: '分流执行结果' })
  await expect(result.getByText('冠军组', { exact: true })).toBeVisible()
  await expect(result.getByText('challenger', { exact: true })).toBeVisible()
  await expect(result.locator('.execution-trace')).toContainText('exp_trace_e2e_001')
  await expect(result.locator('.execution-trace')).toContainText('耗时：17 ms')
  await expect(result.locator('.execution-production-card pre')).toHaveText('false')
  await expect(result.locator('.execution-test-group pre')).toHaveText('0')
  expect(requests.some(request => request.url.includes('/experiment/execute/'))).toBe(false)
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

function executionFilterData() {
  const apiData = createOperationsApiData()
  const rules = [
    { id: 101, ruleCode: 'age_rule', ruleName: '年龄判断规则', modelType: 'TABLE' },
    { id: 102, ruleCode: 'amount_rule', ruleName: '金额规则集', modelType: 'RULE_SET' },
  ]
  apiData.set('/api/rule/definition/list', ({ url }) => {
    const type = url.searchParams.get('modelType')
    // 保留两个候选，覆盖没有先输入字符、直接点另一条建议的路径。
    const records = rules.filter(row => !type || type === row.modelType)
    return { records, total: records.length }
  })
  apiData.set('/api/rule/definition/versions/101', [{ businessVersion: 3, version: 18 }])
  apiData.set('/api/rule/definition/versions/102', [{ businessVersion: 5, version: 20 }])
  return apiData
}

async function chooseExecutionVersion(page, scope, code, version) {
  await scope.getByLabel('执行版本范围').click()
  const menu = page.locator('.execution-version-menu:visible')
  await menu.locator('.execution-rule-option').filter({ hasText: code }).hover()
  await menu.locator('.execution-version-option').filter({ hasText: version }).click()
  await expect(menu).toBeHidden()
}

test('执行日志在规则、规则集和版本之间切换后查询与缓存都不带原规则条件', async ({ page }) => {
  const apiData = executionFilterData()
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/log')
  const input = page.getByPlaceholder('全部规则', { exact: true })
  const version = page.getByLabel('执行版本范围')
  const query = async (expected, trigger = () => page.getByRole('button', { name: '查询', exact: true }).click()) => {
    const outgoing = page.waitForRequest('**/api/rule/log/list?*')
    await trigger()
    const params = Object.fromEntries(new URL((await outgoing).url()).searchParams)
    expect(params).toMatchObject(expected)
    expect(params).not.toHaveProperty('ruleName')
    if (!expected.ruleId) expect(params).not.toHaveProperty('ruleId')
    if (!expected.ruleVersion) expect(params).not.toHaveProperty('ruleVersion')
  }
  const amount = { ruleCode: 'amount_rule', versionMode: 'ALL' }
  const age = { ruleId: '101', ruleCode: 'age_rule', versionMode: 'FIXED', ruleVersion: '3' }
  await chooseExecutionVersion(page, page, 'age_rule', 'v3')
  await expect(input).toHaveValue('age_rule')
  await query(age)
  await query(age, () => page.reload())
  await expect(version).toHaveValue('年龄判断规则 · v3')
  await input.click()
  await page.getByRole('option', { name: '金额规则集', exact: true }).click()
  await expect(input).toHaveValue('amount_rule')
  await expect(version).toHaveValue('选择规则及版本')
  await query(amount)
  await query(amount, () => page.reload())
  await expect(version).toHaveValue('选择规则及版本')
  await chooseExecutionVersion(page, page, 'age_rule', 'v3')
  await input.fill('custom_input')
  await query({ ruleCode: 'custom_input', versionMode: 'ALL' }, () => input.press('Enter'))
  await chooseExecutionVersion(page, page, 'age_rule', 'v3')
  await chooseExecutionVersion(page, page, 'amount_rule', '最新版')
  await expect(input).toHaveValue('amount_rule')
  await expect(version).toHaveValue('金额规则集 · 最新版')
  await query({ ruleCode: 'amount_rule', ruleId: '102', versionMode: 'LATEST' })
  await input.hover()
  await page.locator('.remote-filter-input:has(input[placeholder="全部规则"]) .el-input__clear').click()
  await expect(version).toHaveValue('选择规则及版本')
  await query({ ruleCode: '', versionMode: 'ALL' })
  await chooseExecutionVersion(page, page, 'age_rule', 'v3')
  await page.getByRole('tab', { name: '规则集命中统计' }).click()
  await page.getByPlaceholder('全部规则集').fill('amount')
  await page.getByRole('option', { name: '金额规则集', exact: true }).click()
  await page.getByRole('tab', { name: '执行明细' }).click()
  await query(amount)
  await chooseExecutionVersion(page, page, 'amount_rule', 'v5')
  await page.getByRole('button', { name: '清除规则及版本' }).click()
  await expect(input).toHaveValue('')
  await query({ ruleCode: '', versionMode: 'ALL' })
  assertClean()
})

test('计费明细和汇总共用版本筛选，清除后不再携带规则限制', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { apiData: executionFilterData() })
  await page.goto('http://tianshu.local/index.html#/billing')
  for (const [tab, path] of [['计费明细', 'record'], ['计费汇总', 'summary']]) {
    const scope = await activateTab(page, tab)
    if (path === 'summary') await selectLegacySummary(page)
    await chooseExecutionVersion(page, scope, 'age_rule', 'v3')
    const query = async () => {
      const request = page.waitForRequest('**/api/rule/billing/' + path + '/list?*')
      await scope.getByRole('button', { name: '查询', exact: true }).click()
      return Object.fromEntries(new URL((await request).url()).searchParams)
    }
    expect(await query()).toMatchObject({ ruleId: '101', ruleVersion: '3', versionMode: 'FIXED' })
    await scope.getByRole('button', { name: '清除规则及版本' }).click()
    const cleared = await query()
    expect(cleared.versionMode).toBe('ALL')
    for (const field of ['ruleId', 'ruleCode', 'ruleName', 'ruleVersion']) expect(cleared).not.toHaveProperty(field)
  }
  assertClean()
})

test('执行日志详情和规则集命中统计可用', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 900 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/log')

  const trace = page.getByText('trace_rule_001', { exact: true })
  await expect(trace).toBeVisible()
  await expectTextSelectable(trace, 'trace_rule_001')
  const row = page.getByRole('row').filter({ hasText: 'trace_rule_001' })
  await row.getByRole('button', { name: '详情' }).click()
  const drawer = page.getByRole('dialog', { name: '日志详情' })
  await expect(drawer).toBeVisible()
  await expect(drawer.getByText('trace_rule_001', { exact: true })).toBeVisible()
  await drawer.getByRole('button', { name: '关闭' }).click()
  await expect(drawer).toBeHidden()

  const statsTab = page.getByRole('tab', { name: '规则集命中统计' })
  await statsTab.click()
  await expect(statsTab).toHaveAttribute('aria-selected', 'true')
  const statsPane = page.locator('.rule-set-stats')
  await expect(statsPane.getByText('风险规则集', { exact: true })).toBeVisible()
  await expect(statsPane.getByText('80.00%', { exact: true }).first()).toBeVisible()
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

test('账单配置、明细、汇总及新建弹窗可用', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1280, height: 720 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createOperationsApiData()
  })
  await page.goto('http://tianshu.local/index.html#/billing')

  const configCode = page.getByText('engine_call', { exact: true }).first()
  await expect(configCode).toBeVisible()
  await expectTextSelectable(configCode, 'engine_call')
  await page.getByRole('button', { name: '新建计费项' }).click()
  const dialog = page.getByRole('dialog', { name: '新建计费配置' })
  await expectDialogInsideViewport(page, dialog)
  await page.keyboard.press('Escape')
  await expect(dialog).toBeHidden()

  const recordPane = await activateTab(page, '计费明细')
  await expect(recordPane.getByText('age_rule', { exact: true })).toBeVisible()
  await expectTextSelectable(recordPane.getByText('TOKEN_E2E', { exact: true }), 'TOKEN_E2E')

  const summaryPane = await activateTab(page, '计费汇总')
  await selectLegacySummary(page)
  await expect(summaryPane.getByText('2026-07-23', { exact: true })).toBeVisible()
  await expect(summaryPane.getByText('CNY 0.1', { exact: true })).toBeVisible()
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

test('夜间模式下运行页面的提示区、代码块和血缘画布使用主题色', async ({
  page
}) => {
  await page.addInitScript(() => {
    localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({
      schemaVersion: 1,
      colorScheme: 'DARK',
      accentPreset: 'LIQUID_PURPLE',
      sidebarTheme: 'DARK',
      contentWidth: 'FLUID',
      fixedSidebar: true,
      colorWeak: false
    }))
  })
  const fixtures = createDetailApiData()
  fixtures.set('POST /api/rule/definition/execute', withTestExecutionIdentity({
    success: false,
    errorMessage: '规则执行失败：测试异常',
    executeTimeMs: 6,
    traces: []
  }))
  const logList = fixtures.get('/api/rule/log/list')
  fixtures.set('/api/rule/log/list', {
    ...logList,
    records: logList.records.map(row => ({
      ...row,
      success: 0,
      inputParams: { age: 18 },
      outputResult: null,
      errorMessage: '日志执行失败：测试异常'
    }))
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })

  await page.goto('http://tianshu.local/index.html#/list')
  const listHelp = page.locator('.list-library-page .page-help')
  await listHelp.getByRole('button', { name: '使用说明' }).hover()
  await expectStyleUsesToken(listHelp.getByRole('dialog'), 'backgroundColor', '--tianshu-bg-elevated')
  await expectStyleUsesToken(
    listHelp.locator('.approval-guide'),
    'backgroundColor',
    '--tianshu-info-bg'
  )
  await expectStyleUsesToken(
    listHelp.locator('.approval-guide .guidance-heading'),
    'color',
    '--tianshu-info-text'
  )
  await page.keyboard.press('Escape')
  await expect(listHelp.getByRole('dialog')).toBeHidden()

  await page.goto('http://tianshu.local/index.html#/test')
  const ruleSelect = page.locator('.test-left .el-form-item')
    .filter({ hasText: '规则' })
    .locator('.el-select')
  await ruleSelect.click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await page.locator('.expected-output-editor summary').click()
  const inputReady = page.locator('.input-load-state.is-ready')
  await expectStyleUsesToken(
    page.locator('.expected-output-editor .el-radio-button:not(.is-active) .el-radio-button__inner').first(),
    'color',
    '--tianshu-primary-text'
  )
  await expectStyleUsesToken(
    inputReady,
    'backgroundColor',
    '--tianshu-success-bg'
  )
  await expectStyleUsesToken(
    inputReady,
    'borderTopColor',
    '--tianshu-success-border'
  )
  await page.getByRole('button', { name: '执行测试' }).click()
  const ruleError = page.locator('.result-pre').filter({ hasText: '规则执行失败' })
  await expectStyleUsesToken(ruleError, 'backgroundColor', '--tianshu-danger-bg')
  await expectStyleUsesToken(ruleError, 'color', '--tianshu-danger-text')

  await page.goto('http://tianshu.local/index.html#/lineage')
  await expectStyleUsesToken(
    page.locator('.query-panel'),
    'borderTopColor',
    '--tianshu-border-subtle'
  )
  const startSelect = page.locator('.query-panel .el-form-item')
    .filter({ hasText: '起点' })
    .locator('.el-select')
  await startSelect.click()
  await page.getByRole('option', { name: '年龄 (age)' }).click()
  await page.getByRole('button', { name: '生成血缘图' }).click()
  await expect(page.locator('.current-node')).toBeVisible()
  const gridLayers = await page.evaluate(() => ({
    wrap: getComputedStyle(document.querySelector('.graph-wrap')).backgroundImage,
    canvas: getComputedStyle(document.querySelector('.graph-canvas .lf-grid')).backgroundImage
  }))
  expect(gridLayers.wrap).toBe('none')
  expect(await page.locator('.graph-canvas .lf-grid').count()).toBeGreaterThan(0)
  await expectStyleUsesToken(
    page.locator('.current-node .content-ref__name'),
    'color',
    '--tianshu-text-primary'
  )
  await expect(page.locator('.current-node .content-ref__name')).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)')
  await expectStyleUsesToken(page.locator('.graph-toolbar'), 'backgroundColor', '--tianshu-bg-surface')

  await page.goto('http://tianshu.local/index.html#/experiment')
  const experimentHelp = page.locator('.experiment-page .page-help')
  await experimentHelp.getByRole('button', { name: '使用说明' }).hover()
  await expectStyleUsesToken(experimentHelp.getByRole('dialog'), 'backgroundColor', '--tianshu-bg-elevated')
  await expectStyleUsesToken(
    experimentHelp.locator('.guidance-heading').first(),
    'color',
    '--tianshu-info-text'
  )
  await page.keyboard.press('Escape')
  await expect(experimentHelp.getByRole('dialog')).toBeHidden()
  const experimentRow = page.getByRole('row').filter({ hasText: 'risk_ab' })
  await experimentRow.getByRole('button', { name: '验证执行', exact: true }).click()
  const executionDialog = page.locator('.rule-test-page')
  await expectStyleUsesToken(
    executionDialog.locator('.execution-identity'),
    'backgroundColor',
    '--tianshu-info-bg'
  )
  await expectStyleUsesToken(
    executionDialog.locator('.input-load-state.is-ready'),
    'backgroundColor',
    '--tianshu-success-bg'
  )

  await page.goto('http://tianshu.local/index.html#/experiment/detail/61')
  await expectStyleUsesToken(
    page.locator('.detail-title'),
    'color',
    '--tianshu-text-primary'
  )
  await expectStyleUsesToken(
    page.locator('.base-form'),
    'borderTopColor',
    '--tianshu-border-subtle'
  )
  await expectStyleUsesToken(
    page.locator('.ratio-config-panel').first(),
    'backgroundColor',
    '--tianshu-info-bg'
  )
  await expectStyleUsesToken(
    page.locator('.ratio-config-title').first(),
    'color',
    '--tianshu-text-primary'
  )

  await page.goto('http://tianshu.local/index.html#/log')
  const logRow = page.getByRole('row').filter({ hasText: 'trace_rule_001' })
  await logRow.getByRole('button', { name: '详情' }).click()
  const logDrawer = page.getByRole('dialog', { name: '日志详情' })
  const logBlocks = logDrawer.locator('.log-pre')
  await expectStyleUsesToken(
    logBlocks.nth(0),
    'backgroundColor',
    '--tianshu-bg-muted'
  )
  await expectStyleUsesToken(
    logBlocks.nth(1),
    'color',
    '--tianshu-text-primary'
  )
  await expectStyleUsesToken(
    logBlocks.filter({ hasText: '日志执行失败' }),
    'backgroundColor',
    '--tianshu-danger-bg'
  )

  await page.goto('http://tianshu.local/index.html#/database')
  const databaseRow = page.getByRole('row').filter({ hasText: 'risk_mysql' })
  await databaseRow.getByRole('button', { name: '查询', exact: true }).click()
  const queryDialog = page.locator('.el-dialog:visible').last()
  const editorBackground = queryDialog.locator(
    '.monaco-editor .monaco-editor-background'
  ).first()
  await expectStyleUsesToken(
    editorBackground,
    'backgroundColor',
    '--tianshu-bg-soft'
  )
  assertClean()
})

for (const colorScheme of ['LIGHT', 'DARK']) {
  test(`${colorScheme} 审批字段差异卡片与新增删除提示随主题切换`, async ({ page }, testInfo) => {
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)), { ...DEFAULT_THEME_CONFIG, colorScheme, accentPreset: 'PEACH_PINK_GRADIENT' })
    const fixtures = createDetailApiData()
    fixtures.set('/api/rule/governance/requests/91', {
      request: { id: 91, requestNo: 'GOV-THEME-91', resourceType: 'UNKNOWN', resourceId: 7, action: 'UPDATE', status: 'PENDING', applicant: 'e2e-applicant', baseVersionId: 100, baseVersionNo: 1, submittedSnapshotJson: '{"timeout":60,"sourceConfig":{"source":"DERIVED"}}' },
      diff: { summary: '共 3 项变更', fields: [
        { key: '$.timeout', leftValue: 30, rightValue: 60, changeType: 'MODIFIED', changed: true },
        { key: '$.sourceConfig', leftValue: null, rightValue: { source: 'DERIVED' }, changeType: 'ADDED', changed: true },
        { key: '$.options', leftValue: ['A'], rightValue: null, changeType: 'REMOVED', changed: true },
      ] },
      events: [{ id: 1, action: 'SUBMIT', actor: 'e2e-applicant', comment: '提交主题检查', createTime: '2026-11-10T19:00:00' }],
      dependencies: [], versions: [{ id: 100, versionNo: 1, snapshotJson: '{"timeout":30,"options":["A"]}' }],
    })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: fixtures })
    await page.goto(`${origin}/#/approval/91`)
    await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
    const rows = page.locator('.diff-list .diff-row')
    await expect(rows).toHaveCount(0)
    await page.getByRole('button', { name: '字段变更明细（3 项）' }).click()
    await expect(rows).toHaveCount(3)
    const inspect = async () => {
      for (const row of await rows.all()) {
        await expectStyleUsesToken(row, 'borderTopColor', '--tianshu-border-subtle')
        await expectStyleUsesToken(row.locator('header'), 'backgroundColor', '--tianshu-bg-soft')
        await expectStyleUsesToken(row.locator('code'), 'color', '--tianshu-text-secondary')
        await expectStyleUsesToken(row.locator('pre').first(), 'backgroundColor', '--tianshu-danger-bg')
        await expectStyleUsesToken(row.locator('pre').last(), 'backgroundColor', '--tianshu-success-bg')
        await expectStyleUsesToken(row.locator('pre').first(), 'color', '--tianshu-text-primary')
      }
      for (const [type, tone] of [['modified', 'warning'], ['added', 'success'], ['removed', 'danger']]) {
        await expectStyleUsesToken(page.locator(`.diff-row.is-${type} .change-badge`), 'backgroundColor', `--tianshu-${tone}-bg`)
        await expectStyleUsesToken(page.locator(`.diff-row.is-${type} .change-badge`), 'color', `--tianshu-${tone}-text`)
      }
    }
    await inspect()
    await page.locator('.diff-list').screenshot({ path: testInfo.outputPath(`approval-diff-${colorScheme}.png`) })
    await page.getByRole('button', { name: '本地用户的账户菜单' }).click()
    await page.getByRole('menuitem', { name: '主题设置' }).click()
    const drawer = page.getByRole('dialog', { name: '主题设置', exact: true })
    await drawer.locator(`[data-theme-scheme="${colorScheme === 'DARK' ? 'LIGHT' : 'DARK'}"]`).click()
    await inspect()
    await drawer.getByRole('button', { name: '取消', exact: true }).click()
    await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
    await inspect()
    assertClean()
  })
}

test('夜间模式下审批与修订字段区域使用主题表面色', async ({ page }) => {
  await page.addInitScript(() => {
    localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({
      schemaVersion: 1,
      colorScheme: 'DARK',
      accentPreset: 'THEME_BLUE',
      sidebarTheme: 'DARK',
      contentWidth: 'FLUID',
      fixedSidebar: true,
      colorWeak: false
    }))
  })
  const fixtures = createDetailApiData()
  fixtures.set('/api/rule/definition/101/revisions/41/fields', { definitionId: '101', revisionId: '41', status: 'AVAILABLE', source: 'FROZEN_ARTIFACT', readOnly: true,
    referenceNamespace: 'ARTIFACT_SOURCE', validationSource: 'FROZEN_REFERENCE_IDS', inputFields: [{ varId: '1', refType: 'VARIABLE', fieldLabel: '年龄', scriptName: 'age', fieldType: 'INTEGER' }], outputFields: [], diagnostics: [], localOutputNames: [] })
  fixtures.set('/api/rule/governance/requests/summary', {
    pendingCount: 2,
    myDraftCount: 2,
    myRequestCount: 3,
    completedCount: 23
  })
  fixtures.set('/api/rule/governance/requests', {
    records: [{
      id: 91,
      requestNo: 'GOV-E2E-91',
      resourceType: 'RULE',
      resourceId: 101,
      resourceName: '年龄判断规则',
      action: 'PUBLISH',
      status: 'PENDING',
      applicant: 'admin',
      submitTime: '2026-08-04T08:30:00'
    }],
    total: 1
  })
  fixtures.set('/api/rule/definition/versions/101', [
    {
      id: 80,
      definitionId: 101,
      version: 1,
      publishBy: 'admin',
      publishTime: '2026-07-27 06:10:33',
      changeLog: '无变更说明'
    },
    {
      id: 81,
      definitionId: 101,
      version: 2,
      publishBy: 'admin',
      publishTime: '2026-08-04 01:49:04',
      changeLog: '统一审批已确认 Schema 与依赖影响'
    }
  ])
  fixtures.set('/api/rule/definition/versionCompare/101', {
    left: {
      version: 1,
      publishBy: 'admin',
      publishTime: '2026-07-27 06:10:33',
      changeLog: '无变更说明',
      modelJson: JSON.stringify({ script: 'result = age;' })
    },
    right: {
      version: 2,
      publishBy: 'admin',
      publishTime: '2026-08-04 01:49:04',
      changeLog: '统一审批已确认 Schema 与依赖影响',
      modelJson: JSON.stringify({ script: 'result = age + 1;' })
    }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })

  await page.goto('http://tianshu.local/index.html#/approval')
  await expectStyleUsesToken(
    page.getByRole('tab', { selected: true }),
    'color',
    '--tianshu-primary-text'
  )
  await expectStyleUsesToken(
    page.locator('.scope-count').first(),
    'color',
    '--tianshu-text-tertiary'
  )
  await expectStyleUsesToken(
    page.locator('.approval-page .uiue-filter-toolbar'),
    'borderBottomColor',
    '--tianshu-border-subtle'
  )

  await page.goto('http://tianshu.local/index.html#/rule/101')
  await page.getByRole('tab', { name: /输入字段/ }).click()
  const revisionPanel = page.locator('.el-tab-pane:visible').getByTestId('revision-fields-panel')
  await expectStyleUsesToken(revisionPanel, 'color', '--tianshu-text-primary')
  await expectStyleUsesToken(revisionPanel.getByTestId('field-revision-select').locator('.el-select__wrapper'), 'backgroundColor', '--tianshu-bg-surface')
  assertClean()
})

test('输入参数的两组操作在桌面和窄屏内完整可见', async ({ page }) => {
  const fixtures = createOperationsApiData()
  fixtures.set('/api/rule/definition/101/api-scenarios', [{ id: 71, scenarioName: '标题布局用例', requestJson: '{"params":{"age":18}}', responseJson: '{}', expectationJson: '{"version":1,"mode":"NONE"}' }])
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  const card = page.locator('.input-parameters-card')
  await expect(page.locator('.test-left .fixed-cases-card')).toHaveCount(0)
  await expect(page.getByRole('button', { name: '回归报告', exact: true })).toHaveCount(0)
  for (const width of [1440, 768, 390]) {
    await page.setViewportSize({ width, height: 1000 })
    await expect(card.locator('.input-parameters-title button')).toHaveText(['重新加载字段', '加载MOCK数据'])
    await expect(card.locator('.input-mode-toolbar button')).toHaveText(['选择历史', '载入样例', ' 添加参数'])
    const bounds = await card.boundingBox()
    for (const name of ['重新加载字段', '加载MOCK数据', '选择历史', '载入样例', '添加参数']) {
      const box = await card.getByRole('button', { name, exact: true }).boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(bounds.x)
      expect(box.x + box.width).toBeLessThanOrEqual(bounds.x + bounds.width)
    }
  }
  assertClean()
})

test('预期模式按钮在明暗实时预览后仍使用可读文字色', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { apiData: createOperationsApiData() })
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await page.locator('.expected-output-editor summary').click()
  await page.getByTestId('expectation-mode').getByText('按输出字段校验', { exact: true }).click()
  await page.locator('.layout-account-trigger').click()
  await page.locator('[data-account-command="theme"]').click()
  const drawer = page.locator('.theme-settings-drawer')
  for (const scheme of ['DARK', 'LIGHT']) {
    await drawer.locator(`[data-theme-scheme="${scheme}"]`).click()
    await expect.poll(() => page.locator('.expected-output-editor .el-radio-button:not(.is-active) .el-radio-button__inner').first().evaluate(element => {
      const probe = document.createElement('span'); probe.style.color = 'var(--tianshu-primary-text)'
      element.appendChild(probe)
      const matches = getComputedStyle(element).color === getComputedStyle(probe).color
      probe.remove(); return matches
    })).toBe(true)
  }
  await drawer.getByRole('button', { name: '取消', exact: true }).click()
  assertClean()
})

test('规则测试刷新恢复管理页签，默认跨类型展示用例并保留筛选栏底部间距', async ({ page }) => {
  const fixtures = createOperationsApiData()
  fixtures.set('GET /api/rule/test-data/cases', { total: 2, records: [
    { type: 'VARIABLE', source: 'CASE', ownerId: 8, id: '1', name: '低收入申请', resourceName: '收入', code: 'income' },
    { type: 'API', source: 'API_NAMED', ownerId: 9, id: 'high', name: '高分响应', resourceName: '风险评分', code: 'score' },
  ] })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/index.html#/test')
  const cases = page.getByRole('tab', { name: '测试用例', exact: true })
  await cases.click()
  await page.reload()
  await expect(cases).toHaveAttribute('aria-selected', 'true')
  await expect(page.getByText('低收入申请', { exact: true })).toBeVisible()
  await expect(page.getByText('高分响应', { exact: true })).toBeVisible()
  const toolbar = page.locator('.test-management:visible .uiue-filter-toolbar')
  for (const width of [1440, 680]) {
    await page.setViewportSize({ width, height: 800 })
    const gap = await toolbar.evaluate(el => el.getBoundingClientRect().bottom -
      Math.max(...Array.from(el.querySelectorAll('button')).map(b => b.getBoundingClientRect().bottom)))
    expect(gap).toBeGreaterThanOrEqual(8)
  }
  assertClean()
})

test('Mock 规则按项目范围排列，可按 Faker 类别和方法查询、预览并重置筛选', async ({ page }) => {
  const apiData = createManagementApiData()
  const person = { id: 39, name: '全名', valueType: 'STRING', generator: 'FAKER', configJson: '"person.fullName"', builtin: true, matchNames: '' }
  apiData.set('GET /api/rule/test-data/rules', [
    person, { ...person, id: 40, name: '作者', configJson: '"book.author"' },
    { ...person, id: 41, projectId: 1, projectName: 'E2E 项目', name: '订单编号', generator: 'UUID', configJson: 'null' },
  ])
  apiData.set('POST /api/rule/test-data/rules/preview', ({ request }) => {
    expect(request.postDataJSON()).toMatchObject({ id: 39, generator: 'FAKER', configJson: '"person.fullName"' })
    return { valueJson: '"陈明"' }
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/#/variable')
  await expect(page.locator('.var-tabs > .el-tabs__header').getByRole('tab')).toHaveText([
    '变量列表', '数据对象', '常量列表', '字段校验', 'MOCK 规则',
  ])
  const mockTab = page.getByRole('tab', { name: 'MOCK 规则', exact: true })
  await mockTab.click()
  await page.reload()
  await expect(mockTab).toHaveAttribute('aria-selected', 'true')
  const pane = page.getByRole('tabpanel', { name: 'MOCK 规则' })
  const headers = pane.locator('.el-table__header th:not(.gutter)')
  await expect(headers).toHaveText(['作用范围', '项目名称', '规则名称', 'MOCK 分类', '实际规则', '字段类型', '自动匹配字段', '操作'])
  await pane.getByRole('combobox', { name: 'MOCK 分类', exact: true }).click()
  await page.getByRole('option', { name: '个人资料 · person', exact: true }).click()
  await pane.getByPlaceholder('规则名称、方法或匹配字段').fill('fullName')
  await pane.getByPlaceholder('规则名称、方法或匹配字段').press('Enter')
  await expect(pane.locator('.el-table__body tr')).toHaveCount(1)
  await pane.getByRole('row').filter({ hasText: 'person.fullName' }).getByRole('button', { name: '编辑' }).click()
  const dialog = page.getByRole('dialog', { name: 'Mock 规则详情' })
  await dialog.getByRole('button', { name: '试生成' }).click()
  await expect(dialog.getByLabel('生成预览')).toHaveText('"陈明"')
  await dialog.getByRole('button', { name: '关闭', exact: true }).click()
  await pane.getByRole('button', { name: '重置', exact: true }).click()
  await expect(pane.locator('.el-table__body tr')).toHaveCount(3)
  assertClean()
})

test('Mock 数值上下界可依次输入并与 JSON 参数同步', async ({ page }) => {
  const apiData = createManagementApiData()
  const row = { id: 7, name: '整数', valueType: 'NUMBER', generator: 'FAKER', configJson: '"number.int"', builtin: true, matchNames: '' }
  apiData.set('GET /api/rule/test-data/rules', [row])
  apiData.set('POST /api/rule/test-data/rules/preview', ({ request }) => {
    expect(JSON.parse(request.postDataJSON().configJson)).toEqual({ method: 'number.int', args: [{ min: 42, max: 42 }] })
    return { valueJson: '42' }
  })
  await page.addInitScript(() => localStorage.setItem('tianshu:table-columns:test-mock',
    JSON.stringify({ version: 2, visibleKeys: ['scope','name','category','generator'] })))
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/#/variable')
  await page.getByRole('tab', { name: 'MOCK 规则', exact: true }).click()
  const pane = page.getByRole('tabpanel', { name: 'MOCK 规则' })
  await expect(pane.locator('.el-table__header th:not(.gutter)')).toHaveText(['作用范围', '规则名称', 'MOCK 分类', '实际规则', '操作'])
  await pane.getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: 'Mock 规则详情' })
  await dialog.getByLabel('最小值', { exact: true }).fill('42')
  await dialog.getByLabel('最大值', { exact: true }).fill('42')
  await dialog.getByRole('button', { name: '试生成' }).click()
  await expect(dialog.getByLabel('生成预览')).toHaveText('42')
  assertClean()
})

test('变量示例可在内容选择器绑定规则，也可组合生成固定示例', async ({ page }) => {
  const apiData = createManagementApiData()
  apiData.set('/api/rule/variable/source-options', { apiOptions: [], databaseOptions: [], listOptions: [], sftpOptions: [] })
  let savedVariable
  apiData.set('POST /api/rule/governance/drafts', ({ request }) => {
    const body = request.postDataJSON()
    savedVariable = JSON.parse(body.snapshotJson)
    return { ...body, id: 991, resourceId: 301, status: 'EDITING', draftSnapshotJson: body.snapshotJson }
  })
  const fullName = { id: 39, name: '全名', valueType: 'STRING', generator: 'FAKER', configJson: '"person.fullName"', matchNames: '' }
  const projectCode = { id: 40, name: '项目标记', projectId: 1, valueType: 'STRING', generator: 'FIXED', configJson: '"P01"', matchNames: '' }
  apiData.set('GET /api/rule/test-data/rules', [
    fullName, projectCode,
    { ...projectCode, id: 41, name: '其他项目规则', projectId: 2 },
    { ...projectCode, id: 42, name: '数值规则', valueType: 'NUMBER', configJson: '42' },
  ])
  const requested = []
  apiData.set('POST /api/rule/test-data/rules/preview', ({ request }) => {
    const { id, configJson } = request.postDataJSON()
    requested.push(id)
    return { valueJson: id === fullName.id ? '"陈明"' : configJson }
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/#/variable?projectId=1')
  await page.getByRole('button', { name: '新建字段', exact: true }).click()
  const field = page.getByRole('dialog', { name: '新建字段', exact: true })
  await field.getByRole('textbox', { name: '固定示例值' }).fill('手工示例')
  await field.getByText('固定值', { exact: true }).click()
  await page.getByRole('option', { name: '绑定 MOCK 规则', exact: true }).click()
  await field.getByRole('button', { name: '打开内容选择器选择 MOCK 规则' }).click()
  const bind = page.getByRole('dialog', { name: '内容选择器 · 绑定 MOCK 规则' })
  await expect(bind.getByRole('columnheader', { name: 'MOCK 分类' })).toBeVisible()
  await expect(bind.getByRole('columnheader', { name: '实际规则' })).toBeVisible()
  await expect(bind.getByRole('row').filter({ hasText: '其他项目规则' })).toHaveCount(0)
  await expect(bind.getByRole('row').filter({ hasText: '数值规则' })).toHaveCount(0)
  const person = bind.getByRole('row').filter({ hasText: 'person.fullName' })
  await expect(person.getByRole('gridcell', { name: '个人资料' })).toBeVisible()
  await person.dblclick()
  await expect(field.getByRole('button', { name: '打开内容选择器选择 MOCK 规则' })).toHaveText('全名')
  expect(requested).toEqual([])

  await field.getByText('绑定 MOCK 规则', { exact: true }).click()
  await page.getByRole('option', { name: '固定值', exact: true }).click()
  await page.setViewportSize({ width: 620, height: 820 })
  await field.getByRole('button', { name: '从 MOCK 生成' }).click()
  const generate = page.getByRole('dialog', { name: '内容选择器 · 生成示例值' })
  await generate.getByRole('row').filter({ hasText: 'person.fullName' }).press('Enter')
  await generate.getByRole('button', { name: '添加固定文本' }).click()
  await generate.getByRole('textbox', { name: '固定文本 2' }).fill('-')
  await generate.getByRole('row').filter({ hasText: '项目标记' }).press('Enter')
  await generate.getByRole('row').filter({ hasText: '数值规则' }).press('Enter')
  await expectNoRootOverflow(page)
  await generate.getByRole('button', { name: '生成并填入' }).click()
  await expect(field.getByRole('textbox', { name: '固定示例值' })).toHaveValue('陈明-P0142')
  expect(requested).toEqual([39, 40, 42])
  await field.getByPlaceholder('英文标识，如 taxAmount').fill('mockExample')
  await field.getByPlaceholder('中文名称，如 应纳税额').fill('组合示例')
  await field.getByRole('button', { name: '保存草稿', exact: true }).click()
  await expect(field).toBeHidden()
  expect(savedVariable).toMatchObject({ exampleMode: 'FIXED', exampleValue: '陈明-P0142', mockRuleId: null })
  assertClean()
})

for (const source of ['手动填写', 'MOCK 自动生成', '从 MOCK 填入']) {
  test(`数据对象可保存整体 JSON 示例 · ${source}`, async ({ page }) => {
    const apiData = createManagementApiData()
    apiData.set('/api/rule/variable/source-options', { apiOptions: [], databaseOptions: [], listOptions: [], sftpOptions: [] })
    const tree = apiData.get('/api/rule/dataobject/tree')
    const node = tree.tree[0]
    apiData.set('/api/rule/dataobject/tree/1', tree)
    apiData.set('/api/rule/dataobject/' + node.object.id, node)
    apiData.set('/api/rule/dataobject/field/' + node.variables[0].id + '/options', [])
    apiData.set('/api/rule/function/project/1/all', [])
    apiData.set('/api/rule/model/project/1/all', [])
    const json = '{"scores":[0],"approved":false}'
    const objectRule = { id: 43, name: '申请信息示例', valueType: 'OBJECT', generator: 'FIXED', configJson: json }
    apiData.set('GET /api/rule/test-data/rules', [objectRule])
    apiData.set('POST /api/rule/test-data/rules/preview', ({ request }) => {
      expect(request.postDataJSON()).toMatchObject(objectRule)
      return { valueJson: json }
    })
    let savedObject
    apiData.set('/api/rule/governance/workspaces/DATA_OBJECT/' + node.object.id, () =>
      savedObject ? { draftSnapshotJson: JSON.stringify(savedObject) } : null)
    apiData.set('POST /api/rule/governance/drafts', ({ request }) => {
      const body = request.postDataJSON()
      expect(body.resourceType).toBe('DATA_OBJECT')
      savedObject = JSON.parse(body.snapshotJson)
      return { ...body, id: 992, status: 'EDITING', draftSnapshotJson: body.snapshotJson }
    })
    const { assertClean } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/#/variable?projectId=1')
    await page.getByRole('tab', { name: '数据对象', exact: true }).click()
    const edit = page.getByRole('row').filter({ hasText: node.object.objectLabel }).getByRole('button', { name: '编辑', exact: true })
    await edit.click()
    const dialog = page.getByRole('dialog', { name: '编辑数据对象' })
    const input = () => readCodeInput(dialog, '固定示例值')
    await expect(dialog.getByText('MOCK 自动生成', { exact: true })).toBeVisible()
    if (source === '从 MOCK 填入') {
      await dialog.getByRole('button', { name: '从 MOCK 生成' }).click()
      const picker = page.getByRole('dialog', { name: '内容选择器 · 生成示例值' })
      await picker.getByRole('row').filter({ hasText: objectRule.name }).press('Enter')
      await picker.getByRole('button', { name: '生成并填入' }).click()
    } else {
      await fillCodeInput(page, dialog, '固定示例值', json)
    }
    await expect.poll(input).toBe(json)
    const auto = source === 'MOCK 自动生成'
    if (auto) {
      await dialog.getByText('固定值', { exact: true }).click()
      await page.getByRole('option', { name: 'MOCK 自动生成' }).click()
      await expect.poll(input).toBe('')
    }
    await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
    await expect(dialog).toBeHidden()
    expect(savedObject).toMatchObject({ exampleMode: auto ? 'AUTO' : 'FIXED', exampleValue: auto ? '' : json, mockRuleId: null })
    await edit.click()
    await expect(dialog.getByText(auto ? 'MOCK 自动生成' : '固定值', { exact: true })).toBeVisible()
    await expect.poll(input).toBe(auto ? '' : json)
    assertClean()
  })
}
test('根流水串起缓存、重试、模型、名单、实验和按币种计费，并按 ID 打开配置', async ({ page }) => {
  const fixtures = new Map([...createDetailApiData(), ...createOperationsApiData()])
  const traceId = 'trace_rule_001'
  const logRows = [
    { moduleType: 'DATASOURCE', actionType: 'API_INVOKE', targetName: '供应商评分', targetRefId: '9007199254740993', cacheStatus: 'HIT', attemptNo: 2, success: 1 },
    { moduleType: 'MODEL', targetName: '评估模型', targetRefId: 31, attemptNo: 1, success: 1 },
    { moduleType: 'LIST', targetName: '申请人名单', targetRefId: 17, attemptNo: 1, success: 1 },
    { moduleType: 'DATABASE', targetName: '超时查询', datasourceId: 22, attemptNo: 1, success: 0 },
  ]
  const match = (rows, queryKey = 'traceId', extra = {}) => ({ url }) => {
    expect(url.searchParams.get(queryKey)).toBe(traceId)
    return { records: rows, total: rows.length, ...extra }
  }
  fixtures.set('/api/rule/runtime-log/list', match(logRows))
  fixtures.set('/api/rule/experiment/logs', match([{ experimentId: 14, experimentCode: '风控实验', groupName: '空跑分组', childTraceId: 'child-001' }]))
  fixtures.set('/api/rule/billing/record/by-trace', match([
    { billingName: '试运行费用', billingBasis: 'DRAFT_TRIAL', amount: '0.00', currency: 'CNY', billingTarget: 'API', targetRefId: 7 },
    { billingName: '线上费用', amount: '12.30', currency: 'USD', billingTarget: 'ENGINE', ruleId: 101 },
  ], 'rootTraceId', { subtotals: [{ amount: '0.00', currency: 'CNY' }, { amount: '12.30', currency: 'USD' }] }))
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/index.html#/log')
  await page.getByRole('row').filter({ hasText: traceId }).getByRole('button', { name: '详情' }).click()
  await page.getByRole('tab', { name: '调用与费用' }).click()
  const panel = page.getByRole('region', { name: '按执行流水查看调用与费用' })
  const row = text => panel.getByRole('row').filter({ hasText: text })
  await expect(row('供应商评分')).toContainText('命中缓存')
  await expect(row('供应商评分').getByRole('link')).toHaveAttribute('href', /datasource\/api\/9007199254740993/)
  await expect(row('评估模型').getByRole('link')).toHaveAttribute('href', /model\/31/)
  await expect(row('申请人名单').getByRole('link')).toHaveAttribute('href', /list\/17/)
  await expect(row('超时查询')).toContainText('失败')
  await panel.getByText('实验分流', { exact: true }).click()
  await expect(row('空跑分组').getByRole('link')).toHaveAttribute('href', /experiment\/detail\/14/)
  await panel.getByText('计费明细', { exact: true }).click()
  await expect(row('试运行费用')).toContainText('草稿试运行')
  await expect(panel.getByText('已入账合计 12.30 USD')).toBeVisible()
  await expect(panel.getByText('已入账合计 0.00 CNY')).toBeVisible()
  await row('线上费用').getByRole('link').click()
  await expect(page).toHaveURL(/#\/rule\/101/)
  assertClean()
})

test('审批可识别缺失基准，优先展示业务字段及目标身份', async ({ page }) => {
  const fixtures = createDetailApiData()
  fixtures.set('/api/rule/governance/requests/92', {
    request: { id: 92, requestNo: 'GOV-92', resourceType: 'UNKNOWN', projectId: 12, resourceId: 9, status: 'PENDING',
      action: 'UPDATE', baseVersionId: 192, targetVersionId: 22, submittedSnapshotJson: '{"timeoutMs":800}' },
    diff: { fields: ['compileTime', 'id', 'updateTime', 'timeoutMs'].map(key => ({ key, changed: true, changeType: 'MODIFIED' })) },
    versions: [], events: [], dependencies: [],
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/#/approval/92')
  const area = page.getByTestId('release-explanation')
  await expect(area).toContainText('项目 #12')
  await expect(area).toContainText('目标版本记录 #22')
  await expect(area).toContainText('超时（毫秒）')
  await expect(page.locator('.diff-summary')).toContainText('基准快照不可用')
  await page.setViewportSize({ width: 520, height: 768 })
  await expect(page.getByTestId('approval-scope')).toBeInViewport()
  await expectNoRootOverflow(page)
  assertClean()
})

test('迁移回执将缺项与计划版本差异单列，用户可过滤待核对项', async ({ page }) => {
  const fixtures = createDetailApiData()
  fixtures.set('/api/rule/governance/requests/93', {
    request: { id: 93, resourceType: 'TRANSFER_PLAN', status: 'APPROVED', action: 'CREATE', submittedSnapshotJson: '{"id":11}' },
    versions: [], events: [], dependencies: [],
  })
  fixtures.set('/api/rule/transfer/plans/11', {
    planStatus: 'APPLIED', resources: ['a', 'b', 'c'].map(key => ({ key, resourceName: '核验资源' + key, plannedVersion: 3 })),
    execution: { resources: [{ sourceKey: 'a', businessVersion: 3, status: 'PUBLISHED', targetId: 10 },
      { sourceKey: 'c', businessVersion: 5, status: 'PUBLISHED', targetId: 11 }] },
  })
  const { assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/#/approval/93')
  const receipt = page.locator('.plan-receipt')
  await expect(receipt).toContainText('2 项待核对')
  await expect(receipt).toContainText('缺少资源回执')
  await expect(receipt).toContainText('实际版本与计划不符')
  await receipt.getByText('仅看待核对项').click()
  await expect(receipt.getByText('核验资源a')).toHaveCount(0)
  await expect(receipt.getByText('核验资源b')).toBeVisible()
  assertClean()
})

test('计费汇总分币核对且明细可定位到执行流水的耗时调用', async ({ page }) => {
  const fixtures = createOperationsApiData()
  const records = fixtures.get('/api/rule/billing/summary/list').records
  records.push({ ...records[0], id: 85, currency: 'USD', totalAmount: '0.123456', totalCount: 12 })
  fixtures.get('/api/rule/billing/record/list').records[0].rootTraceId = 'trace_rule_001'
  fixtures.get('/api/rule/log/list').records[0].traceInfo = JSON.stringify([{ type: 'MODULE_CALL', moduleType: 'DB', durationMs: 12 }])
  const { requests, assertClean } = await installDistRoutes(page, { apiData: fixtures })
  await page.goto('http://tianshu.local/#/billing')
  await activateTab(page, '计费汇总')
  await selectLegacySummary(page)
  const review = page.getByTestId('billing-reconcile')
  await expect(review).toContainText('CNY 0.10')
  await expect(review).toContainText('USD 0.123456')
  await expect(review).toContainText('第 2 行')
  const pane = await activateTab(page, '计费明细')
  await pane.getByRole('button', { name: 'trace_rule_001' }).click()
  await expect(page).toHaveURL(/log\?traceId=trace_rule_001/)
  const row = page.getByRole('row').filter({ hasText: 'trace_rule_001' })
  await row.getByRole('button', { name: '详情' }).click()
  await expect(page.getByTestId('slowest-module')).toContainText('12 ms')
  expect(requests.some(item => item.url.includes('/log/list?') && new URL(item.url).searchParams.get('traceId') === 'trace_rule_001')).toBe(true)
  assertClean()
})
