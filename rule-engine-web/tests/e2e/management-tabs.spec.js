const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')

async function activateTab(page, name) {
  const tab = page.getByRole('tab', { name, exact: true })
  await tab.click()
  await expect(tab).toHaveAttribute('aria-selected', 'true')
  const paneId = await tab.getAttribute('aria-controls')
  const pane = page.locator(`#${paneId}`)
  await expect(pane).toBeVisible()
  await expect(pane).toHaveAttribute('aria-hidden', 'false')
  await expect(pane).not.toHaveAttribute('inert', '')
  return pane
}

async function expectTextSelectable(locator, expectedText) {
  const selection = await locator.evaluate(element => {
    const range = document.createRange()
    range.selectNodeContents(element)
    const currentSelection = window.getSelection()
    currentSelection.removeAllRanges()
    currentSelection.addRange(range)
    return {
      text: currentSelection.toString(),
      inert: !!element.closest('[inert]')
    }
  })
  expect(selection).toEqual({ text: expectedText, inert: false })
}

async function expectNoRootOverflow(page) {
  const metrics = await page.evaluate(() => ({
    viewport: window.innerWidth,
    document: document.documentElement.scrollWidth,
    body: document.body.scrollWidth
  }))
  expect(metrics.document).toBeLessThanOrEqual(metrics.viewport + 1)
  expect(metrics.body).toBeLessThanOrEqual(metrics.viewport + 1)
}

async function expectDialogUsable(page, buttonName, title) {
  await page.getByRole('button', { name: buttonName, exact: true }).click()
  const dialog = page.locator('.el-dialog:visible').last()
  await expect(dialog).toBeVisible()
  await expect(dialog.getByText(title, { exact: true }).first()).toBeVisible()
  const viewport = page.viewportSize()
  await expect.poll(async () => {
    const box = await dialog.boundingBox()
    return Boolean(
      box &&
        box.x >= 0 &&
        box.y >= 0 &&
        box.x + box.width <= viewport.width + 1 &&
        box.y + box.height <= viewport.height + 1
    )
  }).toBe(true)
  await page.keyboard.press('Escape')
  await expect(dialog).toBeHidden()
}

test('账户和角色页签分别筛选并把字段、新增按钮排在工具栏右侧', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData: {
    '/api/rule/console/accounts': [
      { id: 1, username: 'writer', displayName: '策略员', status: 1, roleIds: [11], roleCodes: ['EDITOR'] },
      { id: 2, username: 'reviewer', email: 'risk@example.com', status: 0, roleIds: [12], roleCodes: ['REVIEWER'] },
    ],
    '/api/rule/console/roles': [
      { id: 11, roleCode: 'EDITOR', roleName: '策略配置', status: 1 },
      { id: 12, roleCode: 'REVIEWER', roleName: '风险审核', status: 0 },
    ],
    '/api/rule/console/permissions': [],
  } })
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(origin + '/#/account')
  const accounts = await activateTab(page, '账户')
  async function checkToolbar(pane, addLabel) {
    const toolbar = pane.locator('.uiue-filter-toolbar')
    const query = toolbar.getByRole('button', { name: '查询' })
    const fields = toolbar.getByRole('button', { name: '设置表格显示字段' })
    const add = toolbar.getByRole('button', { name: addLabel })
    const [left, first, last, bar] = await Promise.all([query, fields, add, toolbar].map(el => el.boundingBox()))
    expect(Math.abs(left.y - last.y)).toBeLessThanOrEqual(2)
    expect(left.x + left.width).toBeLessThan(first.x)
    expect(last.x - first.x - first.width).toBeGreaterThanOrEqual(0)
    expect(last.x - first.x - first.width).toBeLessThanOrEqual(12)
    expect(Math.abs(bar.x + bar.width - last.x - last.width)).toBeLessThanOrEqual(2)
    expect(bar.y + bar.height - last.y - last.height).toBeGreaterThan(4)
    await fields.click()
    await expect(page.getByText('显示字段', { exact: true })).toBeVisible()
    await page.getByRole('button', { name: '取消', exact: true }).click()
    await expectDialogUsable(page, addLabel, addLabel)
  }
  const rows = pane => pane.locator('.el-table__body .el-table__row')
  await expect(rows(accounts)).toHaveCount(2)
  await checkToolbar(accounts, '新增账户')
  const keyword = accounts.getByPlaceholder('用户名、显示名称或邮箱')
  await keyword.fill('EXAMPLE.COM')
  await keyword.press('Enter')
  await expect(rows(accounts)).toHaveCount(1)
  await expect(rows(accounts)).toContainText('reviewer')
  await accounts.getByRole('combobox', { name: '角色', exact: true }).click()
  await page.getByRole('option', { name: '策略配置' }).click()
  await expect(rows(accounts)).toHaveCount(0)
  await accounts.getByRole('combobox', { name: '角色', exact: true }).click()
  await page.getByRole('option', { name: '风险审核' }).click()
  await expect(rows(accounts)).toHaveCount(1)

  const roles = await activateTab(page, '角色')
  await expect(rows(roles)).toHaveCount(2)
  await checkToolbar(roles, '新增角色')
  await roles.getByPlaceholder('角色名称或编码').fill('review')
  await roles.getByRole('button', { name: '查询' }).click()
  await expect(rows(roles)).toHaveCount(1)
  await expect(rows(roles)).toContainText('风险审核')
  const statusSelect = roles.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '状态' }) })
  await statusSelect.click()
  await page.getByRole('option', { name: '已启用' }).click()
  await expect(rows(roles)).toHaveCount(0)
  await statusSelect.click()
  await page.getByRole('option', { name: '已停用' }).click()
  await expect(rows(roles)).toHaveCount(1)
  await roles.getByRole('button', { name: '重置' }).click()
  await expect(rows(roles)).toHaveCount(2)
  await activateTab(page, '账户')
  await expect(keyword).toHaveValue('EXAMPLE.COM')
  await expect(rows(accounts)).toHaveCount(1)
  await accounts.getByRole('button', { name: '重置', exact: true }).click()
  await expect(rows(accounts)).toHaveCount(2)

  await page.setViewportSize({ width: 390, height: 844 })
  for (const label of ['账户', '角色']) {
    const pane = await activateTab(page, label)
    const toolbar = pane.locator('.uiue-filter-toolbar')
    const add = toolbar.getByRole('button', { name: '新增' + label })
    await expect(add).toBeInViewport()
    const [bar, button] = await Promise.all([toolbar.boundingBox(), add.boundingBox()])
    expect(button.x + button.width).toBeLessThanOrEqual(bar.x + bar.width + 1)
    expect(bar.y + bar.height - button.y - button.height).toBeGreaterThan(4)
    await expectNoRootOverflow(page)
  }
  assertClean()
})

test('变量管理四类业务页签的数据、复制、按钮和弹框均可用', async ({ page }) => {
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1280, height: 720 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createManagementApiData()
  })
  await page.goto('http://tianshu.local/index.html#/variable')

  const cases = [
    {
      tab: '变量列表',
      text: 'age',
      button: '新建字段',
      dialogTitle: '新建字段'
    },
    {
      tab: '数据对象',
      text: 'TaxRequest',
      button: '新建对象',
      dialogTitle: '新建数据对象'
    },
    {
      tab: '常量列表',
      text: 'MAX_AGE',
      button: '新建常量',
      dialogTitle: '新建常量'
    },
    {
      tab: '字段校验',
      text: 'mobile_required',
      button: '新建校验规则',
      dialogTitle: '新建字段校验'
    }
  ]

  for (const item of cases) {
    const pane = await activateTab(page, item.tab)
    const text = pane.getByText(item.text, { exact: true }).first()
    await expect(text).toBeVisible()
    await expectTextSelectable(text, item.text)
    await expectDialogUsable(page, item.button, item.dialogTitle)
    await expectNoRootOverflow(page)
  }

  expect(pageErrors).toEqual([])
  assertClean()
})

test('变量批量导入悬停预览格式，填入示例后保护手工编辑的 JSON', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, {
    origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData: createManagementApiData()
  })
  await page.goto(origin + '/#/variable')
  await page.getByRole('button', { name: '批量导入' }).click()
  await page.getByRole('menuitem', { name: '导入 JSON 输入变量' }).click()
  const dialog = page.getByRole('dialog', { name: '导入 JSON 输入变量', exact: true })
  const trigger = dialog.getByRole('button', { name: '格式说明与示例', exact: true })
  const panel = dialog.locator('.help-popover__panel[role="dialog"]')
  const useExample = panel.getByRole('button', { name: '填入示例', exact: true })
  const editor = dialog.locator('.monaco-editor .view-lines')
  await editor.click()
  await expect(panel).toBeHidden()
  const top = (await editor.boundingBox()).y
  await trigger.hover()
  await expect(panel).toBeVisible()
  await expect(panel.locator('pre')).toContainText('"Applicant_ID": "A001"')
  expect(Math.abs((await editor.boundingBox()).y - top)).toBeLessThanOrEqual(1)
  await useExample.click()
  await expect(panel).toBeHidden()
  await expect(editor).toContainText('Applicant_ID')

  const custom = '{"CustomerID":"C002"}'
  await editor.click()
  await page.keyboard.press('ControlOrMeta+Home')
  await page.keyboard.press('ControlOrMeta+Shift+End')
  await page.keyboard.press('Backspace')
  await page.keyboard.insertText(custom)
  await expect(editor).toHaveText(custom)
  await trigger.hover()
  await expect(useExample).toBeVisible()
  await expect(useExample).toBeDisabled()
  await expect(panel).toContainText('不覆盖当前输入')
  await page.keyboard.press('Escape')
  await expect(panel).toBeHidden()
  await expect(dialog).toBeVisible()
  await expect(editor).toHaveText(custom)
  assertClean()
})

test('变量新建和编辑弹窗的高级设置居中且数字输入框无加减控件', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const apiData = createManagementApiData()
  apiData.set('/api/rule/variable/source-options', {
    apiOptions: [{ id: 22, name: '征信查询', code: 'credit_query' }],
    dbOptions: [],
    listOptions: []
  })
  apiData.set('/api/rule/datasource/api-config/22/binding-contract', {
    requestFields: [
      {
        id: 'body.userId',
        location: 'body',
        path: 'userId',
        value: { kind: 'LITERAL', value: 'u-1', label: 'u-1' },
        overridable: true
      }
    ],
    resultFields: [{ value: 'body.risk', label: '风险结果' }]
  })
  apiData.set('/api/rule/project/1', {
    id: 1,
    projectCode: 'e2e_project',
    projectName: 'E2E 项目',
    status: 1
  })
  apiData.set('/api/rule/dataobject/tree/1', { tree: [] })
  apiData.set('/api/rule/function/project/1/all', [])
  apiData.set('/api/rule/model/project/1/all', [])
  const { assertClean } = await installDistRoutes(page, {
    apiData
  })
  await page.goto('http://tianshu.local/index.html#/variable?projectId=1')

  for (const action of ['新建字段', '编辑']) {
    await page.getByRole('button', { name: action, exact: true }).first().click()
    const dialog = page.locator('.el-dialog:visible').last()
    const form = dialog.locator('form').first()
    const collapse = dialog.locator('.variable-advanced-section')
    await expect(collapse).toBeVisible()

    const gaps = await Promise.all([
      form.boundingBox(),
      collapse.boundingBox(),
    ]).then(([formBox, collapseBox]) => ({
      left: collapseBox.x - formBox.x,
      right: formBox.x + formBox.width - collapseBox.x - collapseBox.width,
    }))
    expect(Math.abs(gaps.left - gaps.right)).toBeLessThanOrEqual(1)

    await expect(collapse.getByRole('button', { name: /更多说明与发布设置/ })).toHaveCount(0)
    await expect(collapse.locator('.el-input-number').first()).toBeVisible()
    await expect(collapse.locator('.el-input-number__decrease:visible')).toHaveCount(0)
    await expect(collapse.locator('.el-input-number__increase:visible')).toHaveCount(0)

    await dialog.getByRole('button', { name: /外数接口/ }).click()
    await dialog.locator('.el-form-item').filter({ hasText: '接口配置' }).first().getByRole('textbox').click()
    await page.locator('.fp-panel:visible .fp-row').filter({ hasText: 'credit_query' }).dblclick()
    const binding = dialog.locator('.api-source-binding')
    await expect(binding).toBeVisible()
    const [bindingBox, tableBox, formBox, previewBox] = await Promise.all([
      binding.boundingBox(),
      binding.locator('.api-binding-table-wrap').boundingBox(),
      form.boundingBox(),
      dialog.locator('.draft-preview-panel').boundingBox()
    ])
    expect(bindingBox.width).toBeGreaterThan(400)
    expect(tableBox.width).toBeGreaterThan(400)
    expect(Math.abs(formBox.width - previewBox.width)).toBeLessThanOrEqual(2)
    await expect.poll(() => dialog.evaluate(element => {
      const preview = element.querySelector('.draft-preview-panel').getBoundingClientRect()
      const advanced = element.querySelector('.variable-advanced-section').getBoundingClientRect()
      return preview.top - advanced.bottom
    })).toBeGreaterThan(0)

    const positions = await form.locator('.el-form-item').evaluateAll(items => items.map(item => ({
      label: item.querySelector('.el-form-item__label')?.textContent?.trim(),
      top: item.getBoundingClientRect().top
    })))
    const defaultTop = positions.find(item => item.label === '默认值')?.top
    const sourceTop = positions.find(item => item.label === '取值方式')?.top
    expect(defaultTop).toBeLessThan(sourceTop)

    await dialog.locator('.el-dialog__headerbtn').click()
    await page.getByRole('dialog', { name: '未保存提醒', exact: true }).getByRole('button', { name: '继续离开', exact: true }).click()
    await expect(dialog).toBeHidden()
  }

  assertClean()
})

test('外数的数据源、API、调用日志和质量看板均正常', async ({ page }) => {
  const pageErrors = []
  const statsRequests = []
  const logRequests = []
  page.on('request', request => {
    const url = new URL(request.url())
    if (url.pathname === '/api/rule/runtime-log/external-api-stats') statsRequests.push(url)
    if (url.pathname === '/api/rule/runtime-log/list') logRequests.push(url)
  })
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1280, height: 720 })
  const { assertClean } = await installDistRoutes(page, {
    apiData: createManagementApiData()
  })
  await page.goto('http://tianshu.local/index.html#/datasource')

  const apiPane = await activateTab(page, 'API 接口')
  const apiCode = apiPane.getByText('credit_query', { exact: true }).first()
  await expect(apiCode).toBeVisible()
  await expectTextSelectable(apiCode, 'credit_query')
  await expect(page.getByRole('button', { name: '新建接口' })).toBeVisible()
  expect(statsRequests).toHaveLength(0)
  expect(logRequests).toHaveLength(0)

  const monitorPane = await activateTab(page, '监控看板')
  await expect(monitorPane.getByText('外数供应商质量看板', { exact: true })).toHaveCount(0)
  await expect(monitorPane.getByText(/缓存命中只计算缓存期内命中的数据/)).toBeVisible()
  await expect(monitorPane.locator('.datasource-stat-cell')).toHaveCount(8)
  await expect(monitorPane.getByText('credit_query', { exact: true })).toBeVisible()
  await expect(monitorPane.locator('.module-call-log')).toHaveCount(0)
  expect(statsRequests).toHaveLength(1)
  expect(logRequests).toHaveLength(0)
  await monitorPane.getByRole('button', { name: '刷新指标', exact: true }).click()
  await expect.poll(() => statsRequests.length).toBe(2)

  const logPane = await activateTab(page, '调用日志')
  await expect(logPane.getByRole('region', { name: '外数调用日志' })).toBeVisible()
  await expect(logPane.getByText('外数调用日志', { exact: true })).toHaveCount(0)
  await expect(logPane.getByText('credit_query', { exact: true }).first()).toBeVisible()
  await expect(logPane.locator('.datasource-stat-cell')).toHaveCount(0)
  expect(logRequests).toHaveLength(1)
  await logPane.getByRole('button', { name: '刷新', exact: true }).click()
  await expect.poll(() => logRequests.length).toBe(2)
  expect(statsRequests).toHaveLength(2)
  await logPane.getByRole('textbox', { name: 'Trace ID', exact: true }).fill('trace_datasource')
  await logPane.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => logRequests.at(-1)?.searchParams.get('traceId')).toBe('trace_datasource')
  await activateTab(page, '监控看板')
  await activateTab(page, '调用日志')
  await expect(logPane.getByRole('textbox', { name: 'Trace ID', exact: true })).toHaveValue('trace_datasource')
  await logPane.getByRole('button', { name: '详情', exact: true }).click()
  const apiLogDialog = page.getByRole('dialog', { name: 'API外数调用详情' })
  await expect(apiLogDialog).toBeVisible()
  await expect(apiLogDialog.getByText('外数调用链', { exact: true })).toBeVisible()
  await expect(apiLogDialog.getByText('规则入参', { exact: true })).toBeVisible()
  await expect(apiLogDialog.getByText('鉴权（已脱敏）', { exact: true })).toBeVisible()
  await expect(apiLogDialog.getByText('外数结果赋值到引擎变量/对象', { exact: true })).toBeVisible()
  await expect(apiLogDialog.getByText('分析请求报文（按配置留存）', { exact: true })).toBeVisible()
  await page.keyboard.press('Escape')
  await expectNoRootOverflow(page)
  expect(pageErrors).toEqual([])
  assertClean()
})

for (const moduleCase of [
  {
    name: '数据库',
    path: '/database',
    tab: '调用日志',
    title: '数据库调用日志',
    rowText: 'risk_mysql'
  },
  {
    name: '模型',
    path: '/model',
    tab: '模型执行日志',
    title: '模型执行日志',
    rowText: 'credit_score'
  }
]) {
  test(`${moduleCase.name}调用日志页签可进入、可复制且不会失去交互`, async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 720 })
    const { assertClean } = await installDistRoutes(page, {
      apiData: createManagementApiData()
    })
    await page.goto(`http://tianshu.local/index.html#${moduleCase.path}`)

    const pane = await activateTab(page, moduleCase.tab)
    await expect(pane.getByRole('region', { name: moduleCase.title })).toBeVisible()
    await expect(pane.getByText(moduleCase.title, { exact: true })).toHaveCount(0)
    const rowText = pane.getByText(moduleCase.rowText, { exact: true }).first()
    await expect(rowText).toBeVisible()
    await expectTextSelectable(rowText, moduleCase.rowText)
    await expectNoRootOverflow(page)
    assertClean()
  })
}

test('台账切换子页签只初始化新面板一次，返回时间线只重新读取一次', async ({ page }) => {
  const data = new Map([
    ['/api/rule/ledger/timeline', { records: [], total: 0 }],
    ['/api/rule/ledger/articles', { records: [], total: 0 }],
    ['/api/rule/ledger/assets', { records: [], total: 0 }],
    ['/api/rule/ledger/events', []],
    ['/api/rule/ledger/events/manage', { records: [], total: 0 }],
  ])
  const { requests, assertClean } = await installDistRoutes(page, { apiData: data })
  const calls = name => requests.filter(r => new URL(r.url).pathname === '/api/rule/ledger/' + name).length
  await page.goto('http://tianshu.local/#/ledger')
  await expect.poll(() => calls('timeline')).toBe(1)
  await expect(page.getByRole('tab', { name: '文章管理' }).locator('a')).toHaveAttribute('href', '#/ledger?tab=articles')
  for (const [title, endpoint] of [['文章管理', 'articles'], ['素材库', 'assets'], ['事件与类型', 'events/manage']]) {
    await activateTab(page, title)
    await expect.poll(() => calls(endpoint)).toBe(1)
  }
  await activateTab(page, '时间线')
  await expect.poll(() => calls('timeline')).toBe(2)
  expect(calls('events')).toBe(2)
  expect(calls('types')).toBe(3)
  await expect(page.locator('.workspace-tab__main').filter({ hasText: '台账记录' })).toHaveCount(1)
  assertClean()
})

for (const [path, logTab] of [['/list', '名单日志'], ['/database', '调用日志'], ['/model', '模型执行日志']]) {
  test(path + ' 首屏不读取隐藏的日志，打开后正常加载', async ({ page }) => {
    const { requests } = await installDistRoutes(page, { apiData: createManagementApiData() })
    const calls = () => requests.filter(r => new URL(r.url).pathname === '/api/rule/runtime-log/list').length
    await page.goto('http://tianshu.local/#' + path)
    await expect(page.getByRole('tab', { name: logTab, exact: true })).toBeVisible()
    expect(calls()).toBe(0)
    const pane = await activateTab(page, logTab)
    await expect(pane.getByText('仅展示本人及明确授权的调用记录。')).toBeVisible()
    await expect(pane.locator('.log-title')).toHaveCount(0)
    await expect.poll(calls).toBe(1)
  })
}

test('分流实验说明与查询重置同排，窄屏展开和逐条关闭不挤动工具栏', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createManagementApiData()
  apiData.set('/api/rule/experiment/list', { records: [], total: 0 })
  const { assertClean, requests } = await installDistRoutes(page, { apiData, origin, liveStatic: !!process.env.E2E_DEV_BASE_URL })
  await page.setViewportSize({ width: 3000, height: 900 })
  await page.goto(origin + '/index.html#/experiment')
  const toolbar = page.locator('.experiment-page .uiue-filter-toolbar')
  const query = toolbar.getByRole('button', { name: '查询', exact: true })
  const reset = toolbar.getByRole('button', { name: '重置', exact: true })
  const trigger = toolbar.getByRole('button', { name: '使用说明', exact: true })
  const panel = toolbar.locator('.page-help .help-popover__panel[role="dialog"]')
  const hints = panel.getByRole('region', { name: '分流实验说明' })
  const cards = hints.getByRole('listitem')
  await expect(trigger).toBeVisible()
  await page.evaluate(() => document.fonts.ready)
  for (const width of [3000, 390, 320, 1440]) {
    await page.mouse.move(1, 1)
    await page.setViewportSize({ width, height: 900 })
    await expect(page.locator('.mobile-menu-toggle:visible')).toHaveCount(width < 768 ? 1 : 0)
    await expect(toolbar.locator('.help-popover__trigger:visible')).toHaveCount(1)
    await expect(toolbar.locator('.guidance-close:visible')).toHaveCount(0)
    await expect(toolbar.locator('.btn-right button:visible').first()).toHaveAccessibleName('设置表格显示字段')
    const [area, search, clear, help] = await Promise.all([toolbar, query, reset, trigger].map(el => el.boundingBox()))
    expect(search.x + search.width).toBeLessThanOrEqual(clear.x)
    expect(clear.x + clear.width).toBeLessThanOrEqual(help.x)
    expect(help.x + help.width).toBeLessThanOrEqual(area.x + area.width + 1)
    const centers = [search, clear, help].map(box => box.y + box.height / 2)
    expect(Math.max(...centers) - Math.min(...centers)).toBeLessThan(2)
    await trigger.hover()
    await expect(panel).toBeInViewport({ ratio: 1 })
    await expect(cards).toHaveCount(2)
    await expect(cards.first()).toContainText('写入实验明细日志')
    await expect(cards.last()).toContainText('冠军组和挑战组参与生产分流')
    expect(await panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    const [first, last] = await Promise.all([cards.first().boundingBox(), cards.last().boundingBox()])
    expect(last.y).toBeGreaterThanOrEqual(first.y + first.height)
    expect(Math.abs(first.width - last.width)).toBeLessThan(2)
    expect(await toolbar.boundingBox()).toEqual(area)
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    expect(await trigger.boundingBox()).toEqual(help)
    await expectNoRootOverflow(page)
  }
  const queries = () => requests.filter(request => new URL(request.url).pathname === '/api/rule/experiment/list').length
  const before = queries()
  await trigger.press('Enter')
  await expect(panel).toBeVisible()
  await hints.getByRole('button', { name: '关闭分流实验说明' }).click()
  await expect(cards).toHaveCount(1)
  await expect(panel).toBeVisible()
  await expect(cards.first()).toContainText('生产分流与空跑')
  await hints.getByRole('button', { name: '关闭生产分流与空跑' }).click()
  await expect(hints).toHaveCount(0)
  await expect(trigger).toBeHidden()
  await expect(panel).toBeHidden()
  await expect(query).toBeVisible()
  expect(queries()).toBe(before)
  assertClean()
})
