const { expect, test } = require('@playwright/test')
const { fillCodeInput, readCodeInput } = require('./support/codeInput.cjs')
const { pathToFileURL } = require('node:url')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')

test('Python 环境按设备和依赖独立构建，克隆保留版本，禁用不可用的 GPU', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const routes = new Map([...createManagementApiData(), ...createDetailApiData()])
  const api = '/api/rule/python-environment/'
  const permissions = ['model:view', 'model:python-code', 'model:upload']
  routes.set('/api/auth/console/me', { username: 'e2e', permissions, defaultPermissions: permissions })
  const full = { id: 'a'.repeat(64), name: '原全量环境', state: 'BUILT', profile: 'gpu', projectId: null,
    requirements: ['hscredit[all]==1.0', 'example==1.2'], dependencies: ['hscredit==1.0', 'example==1.2'] }
  const legacy = { ...full, id: 'b'.repeat(64), name: '旧通用环境', profile: 'general-cpu', requirements: ['numpy==2.2.6', 'pandas==2.3.3'] }
  let available = false
  const builds = []
  routes.set(api + 'list', [full, legacy])
  routes.set(api + 'profiles', () => [{ id: 'cpu', available: true }, { id: 'gpu', available, reason: available ? '' : '节点未挂载显卡' }])
  routes.set('POST ' + api + 'build', ({ request }) => {
    builds.push(request.postDataJSON())
    return { jobId: 'job', state: 'READY' }
  })
  const harness = await installDistRoutes(page, { apiData: routes, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/index.html#/model')
  await page.getByRole('tab', { name: 'Python 环境', exact: true }).click()
  const panel = page.getByRole('tabpanel', { name: 'Python 环境' })
  const dialog = page.getByRole('dialog', { name: '构建 Python 环境' })
  const deps = () => readCodeInput(dialog, '直接依赖')
  const submit = dialog.getByRole('button', { name: '开始构建' })
  const clone = row => panel.getByRole('row').filter({ hasText: row.name }).getByRole('button', { name: '克隆' }).click()
  await clone(legacy)
  await expect(dialog).toContainText('节点未挂载显卡')
  await expect(dialog.getByRole('radio', { name: 'GPU', exact: true })).toBeDisabled()
  await expect.poll(deps).toBe(legacy.requirements.join('\n'))
  await submit.click()
  await expect(dialog).toBeHidden()
  await clone(full)
  await expect(dialog).toContainText('hscredit[all]==1.0')
  await expect(submit).toBeDisabled()
  await dialog.getByRole('button', { name: '取消' }).click()
  available = true
  await clone(full)
  await expect(dialog.getByRole('radio', { name: 'GPU', exact: true })).toBeChecked()
  await expect.poll(deps).toBe('example==1.2')
  await dialog.getByRole('button', { name: '改用最新版' }).click()
  await fillCodeInput(page, dialog, '直接依赖', 'hscredit==0.9')
  await expect(submit).toBeDisabled()
  await fillCodeInput(page, dialog, '直接依赖', 'example==1.2')
  await dialog.getByText('轻量环境', { exact: true }).click()
  await dialog.getByText('HSCredit 全量', { exact: true }).click()
  await submit.click()
  await expect(dialog).toBeHidden()
  expect(builds).toEqual([
    { name: legacy.name + ' 副本', projectId: null, profile: 'cpu', requirements: legacy.requirements },
    { name: full.name + ' 副本', projectId: null, profile: 'gpu', requirements: ['hscredit[all]', 'example==1.2'] },
  ])
  harness.assertClean()
})

test('环境详情只迁移选定的现行执行版本，并展示成功与冲突的逐项回执', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const routes = new Map([...createManagementApiData(), ...createDetailApiData()])
  const source = { id: 'a'.repeat(64), name: '源测试环境', state: 'ACTIVE', projectId: null }
  const target = { id: 'b'.repeat(64), name: '目标测试环境', state: 'ACTIVE', projectId: null }
  const first = { modelId: '9007199254740993', modelName: '合成模型甲', modelCode: 'example_one', current: true, version: 2, scope: 'PROJECT', projectId: 7, executionDigest: 'c'.repeat(64) }
  const second = { ...first, modelId: '9007199254740995', modelName: '合成模型乙', modelCode: 'example_two', executionDigest: 'd'.repeat(64) }
  const historical = { ...first, version: 1, current: false, executionDigest: 'e'.repeat(64) }
  const api = '/api/rule/python-environment/'
  routes.set('/api/auth/console/me', { username: 'e2e', permissions: ['account:manage','role:manage','model:view','model:edit','model:replace','model:python-code','approval:view'] })
  routes.set(api + 'list', [source,target])
  routes.set(api + source.id, source)
  routes.set(api + source.id + '/models', { records: [first,second,historical], total: 3 })
  let submission
  routes.set('POST ' + api + source.id + '/migration-drafts', ({ request }) => {
    submission = request.postDataJSON()
    return { items: [
      { modelId: first.modelId, executionDigest: first.executionDigest, status: 'CREATED', draftId: '907' },
      { modelId: second.modelId, executionDigest: second.executionDigest, status: 'CONFLICT', message: '该模型已有编辑草稿' },
    ] }
  })
  const harness = await installDistRoutes(page, { apiData: routes, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/index.html#/model')
  await page.getByRole('tab', { name: 'Python 环境', exact: true }).click()
  await page.getByRole('row').filter({ hasText: source.name }).getByRole('button', { name: '详情' }).click()
  const dialog = page.getByRole('dialog', { name: 'Python 环境详情' })
  await dialog.getByRole('tab', { name: '关联模型' }).click()
  const models = dialog.getByRole('region', { name: '环境关联模型' })
  const currentRows = models.getByRole('row').filter({ hasText: '现行版本' })
  await expect(models.getByRole('row').filter({ hasText: '历史版本' }).getByRole('checkbox')).toBeDisabled()
  await currentRows.nth(0).locator('.el-checkbox').click()
  await currentRows.nth(1).locator('.el-checkbox').click()
  await models.getByRole('combobox', { name: '目标环境版本' }).click()
  await page.getByRole('option', { name: new RegExp(target.name) }).click()
  await models.getByRole('button', { name: '生成迁移草稿' }).click()
  await expect(models.getByRole('button', { name: '查看草稿 #907' })).toBeVisible()
  await expect(models.getByRole('row').filter({ hasText: '该模型已有编辑草稿' })).toContainText(second.modelName)
  expect(submission).toEqual({ targetEnvironmentVersionId: target.id, models: [
    { modelId: first.modelId, version: 2, executionDigest: first.executionDigest },
    { modelId: second.modelId, version: 2, executionDigest: second.executionDigest },
  ] })
  expect(harness.requests.some(request => /\/requests\/\d+\/(?:submit|approve)$/.test(new URL(request.url).pathname))).toBe(false)
  harness.assertClean()
})

test('新建分流实验的基本信息随可用宽度换行，状态开关和校验提示完整可见', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = new Map([['/api/rule/experiment/list', { records: [], total: 0 }]])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/experiment')
  await page.getByRole('button', { name: '新建实验', exact: true }).click()
  const form = page.locator('.experiment-detail-page .base-form')
  const status = form.getByRole('switch')
  await expect(status).toBeChecked()
  for (const width of [1600, 1601, 1920, 2560, 1024, 390]) {
    await page.setViewportSize({ width, height: 900 })
    await expect(async () => {
      const layout = await form.evaluate(element => {
        const fields = [...element.querySelectorAll('.el-row > .el-col > .el-form-item > .el-form-item__content')]
        return {
          fieldCount: fields.length,
          formOverflow: element.scrollWidth - element.clientWidth,
          fieldOverflow: Math.max(...fields.map(field => field.scrollWidth - field.clientWidth)),
          minWidth: Math.min(...fields.map(field => field.clientWidth)),
        }
      })
      expect(layout.fieldCount).toBe(6)
      expect(layout.formOverflow, `视口 ${width}px`).toBeLessThanOrEqual(1)
      expect(layout.fieldOverflow, `视口 ${width}px`).toBeLessThanOrEqual(1)
      expect(layout.minWidth, `视口 ${width}px`).toBeGreaterThanOrEqual(180)
    }).toPass({ timeout: 3000 })
  }
  await form.locator('.el-switch__core').click()
  await expect(status).not.toBeChecked()
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await expect(form.getByText('请选择项目', { exact: true })).toBeInViewport()
  await expect(form.getByText('请输入实验编码', { exact: true })).toBeVisible()
  await expect(form.getByText('请输入实验名称', { exact: true })).toBeVisible()
  harness.assertClean()
})

test('从实验管理创建全局实验、选择已发布全局规则并重新编辑同一草稿', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const permissions = ['experiment:view', 'experiment:create', 'experiment:edit', 'rule:view']
  let snapshot
  const rule = { id: 81, ruleCode: 'GLOBAL_APPROVED', ruleName: '已发布全局规则', projectId: 0,
    scope: 'GLOBAL', status: 1, publishedVersion: 1, modelType: 'SCRIPT' }
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 1, username: 'operator', permissions, defaultPermissions: permissions }],
    ['/api/auth/console/preferences/theme', {}], ['POST /api/rule/console/activity', null],
    ['/api/rule/experiment/list', { records: [], total: 0 }],
    ['/api/rule/definition/project-list/0', ({ url }) => {
      expect(url.searchParams.get('scope')).toBe('GLOBAL')
      expect(url.searchParams.get('status')).toBe('1')
      return { records: [rule, { ...rule, id: 82, scope: 'PROJECT', projectId: 1, ruleName: '项目私有规则' },
        { ...rule, id: 83, ruleName: '未发布规则', publishedVersion: 0 }], total: 3 }
    }],
    ['/api/rule/definition/81/published-versions', [{ version: 1, bindingId: 94 }]],
    ['/api/rule/field-validation/available', []],
    ['/api/rule/experiment/logs', { records: [], total: 0 }],
    ['/api/rule/experiment/21', () => ({ ...snapshot, id: 21 })],
    ['POST /api/rule/governance/drafts', ({ request }) => {
      const draft = request.postDataJSON()
      expect(draft).toMatchObject({ resourceType: 'EXPERIMENT', action: snapshot ? 'UPDATE' : 'CREATE', projectId: null })
      snapshot = JSON.parse(draft.snapshotJson)
      expect(snapshot).toMatchObject({ projectId: null, groups: [{ ruleId: 81, ruleCode: 'GLOBAL_APPROVED' }] })
      return { id: 52, resourceId: 21, status: 'EDITING' }
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/experiment')
  await page.getByRole('button', { name: '新建实验', exact: true }).click()
  await page.locator('.base-form .el-form-item').filter({ hasText: '作用范围' }).locator('.el-select').click()
  await page.getByRole('option', { name: '全局', exact: true }).click()
  await page.getByRole('textbox', { name: /实验编码$/ }).fill('EXP_GLOBAL')
  await page.getByRole('textbox', { name: /实验名称$/ }).fill('全局分流实验')
  await page.getByPlaceholder('选择要执行的规则').first().click()
  const picker = page.locator('.fp-panel:visible')
  await expect(picker.locator('.fp-row').filter({ hasText: '已发布全局规则' })).toBeVisible()
  await expect(picker.locator('.fp-row').filter({ hasText: /项目私有规则|未发布规则/ })).toHaveCount(0)
  await picker.locator('.fp-row').filter({ hasText: '已发布全局规则' }).dblclick()
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await expect(page).toHaveURL(/#\/experiment\/detail\/21/)
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '分流实验', exact: true }).click()
  await page.getByRole('button', { name: '新建实验', exact: true }).click()
  await expect(page.getByRole('textbox', { name: /实验名称$/ })).toHaveValue('')
  await expect(page.getByRole('combobox', { name: '实验作用范围' })).toBeEnabled()
  await page.goto(origin + '/#/experiment/detail/21')
  await expect(page.getByRole('combobox', { name: '实验作用范围' })).toBeDisabled()
  await expect(page.getByRole('textbox', { name: /实验名称$/ })).toHaveValue('全局分流实验')
  await page.getByRole('textbox', { name: /实验名称$/ }).fill('更新全局实验')
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await expect.poll(() => snapshot?.experimentName).toBe('更新全局实验')
  harness.assertClean()
})

test('模型字段数按实际数量显示数字进出，旧列表缺少汇总时读取对应详情', async ({ page }) => {
  const apiData = createManagementApiData()
  const list = apiData.get('/api/rule/model/list')
  const current = list.records[0]
  const legacy = { ...current, id: 42, modelCode: 'legacy_model', inputFieldCount: null, outputFieldCount: null }
  const empty = { ...legacy, id: 43, modelCode: 'empty_model', inputFields: [], outputFields: [] }
  list.records.push(legacy, empty)
  list.total = list.records.length
  apiData.set('/api/rule/model/42', { ...legacy, inputFields: [{ fieldName: 'image' }], outputFields: [{ fieldName: 'boxes' }] })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean, requests } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(`${origin}/#/model`)
  for (const [code, count] of [['credit_score', '5进 / 2出'], ['legacy_model', '1进 / 1出'], ['empty_model', '0进 / 0出']]) {
    await expect(page.getByRole('row').filter({ hasText: code }).getByRole('cell', { name: count, exact: true })).toBeVisible()
  }
  expect(requests.filter(r => /\/model\/\d+$/.test(new URL(r.url).pathname)).map(r => new URL(r.url).pathname)).toEqual(['/api/rule/model/42'])
  assertClean()
})

test('项目 API 导出目录的说明、规则和实验等高，类型标识等大且相邻状态清晰', async ({ page }, testInfo) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createManagementApiData()
  const project = apiData.get('/api/rule/project/list').records[0]
  const longName = '授信准入评估与贷中风险监测的长名称接口'
  apiData.set(`/api/rule/project/${project.id}/api-doc`, {
    project,
    authentications: [{ authType: 'API_KEY', parameterName: 'X-Test-Key' }],
    rules: [{ id: 8, ruleName: longName, ruleCode: 'CREDIT_CHECK_LONG_RULE_CODE', openApiEnabled: true,
      openApiContract: { requestMappings: [{ sourceType: 'BODY', sourcePath: '$.amount', targetType: 'INTEGER', defaultValue: 25 }] } }],
    experiments: [{ experimentName: '策略分流', experimentCode: 'SPLIT' }]
  })
  const harness = await installDistRoutes(page, { apiData, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/index.html#/project')
  const download = page.waitForEvent('download')
  await page.getByRole('row').filter({ hasText: project.projectName }).getByRole('button', { name: 'API', exact: true }).click()
  const file = testInfo.outputPath('project-api.html')
  await (await download).saveAs(file)
  await page.goto(pathToFileURL(file).href)
  await page.evaluate(() => document.fonts.ready)
  const rows = page.locator('.nav-items .nav-link')
  await expect(rows).toHaveCount(9)
  await expect(rows.first()).toHaveText('接入说明')
  await expect(rows.nth(1)).toContainText('健康检查')
  await expect(rows.nth(2)).toContainText('认证鉴权')
  await expect(rows.nth(3)).toHaveAttribute('title', new RegExp(longName))
  await expect(rows.nth(4)).toContainText('策略分流')
  for (const [index, title] of ['查询执行状态', '读取最终结果', '从断点继续执行', '读取一次外数调用的报文'].entries()) {
    await expect(rows.nth(5 + index)).toContainText(title)
  }
  const runner = page.locator('#online-runner')
  const close = runner.getByRole('button', { name: '关闭', exact: true })
  const state = page.locator('#runner-connection-state')
  await expect(state).toBeVisible()
  expect((await state.boundingBox()).height).toBe((await close.boundingBox()).height)
  await runner.getByRole('button', { name: '本地联调' }).click()
  await expect(page.locator('#runner-base-url')).toHaveValue('http://localhost:9090')
  const endpoint = page.locator('#runner-endpoint')
  await endpoint.click()
  await expect(endpoint.locator('option:checked')).toBeVisible()
  const layout = await endpoint.evaluate(select => {
    const selected = select.selectedOptions[0]
    return {
      overflow: select.scrollWidth - select.clientWidth,
      menuWidth: selected.getBoundingClientRect().width,
      width: select.getBoundingClientRect().width,
      color: getComputedStyle(selected).color,
      accent: getComputedStyle(document.querySelector('.nav-link.active')).color,
    }
  })
  expect(layout.overflow).toBeLessThanOrEqual(1)
  expect(layout.menuWidth).toBeGreaterThan(0)
  expect(layout.menuWidth).toBeLessThanOrEqual(layout.width)
  expect(layout.color).toBe(layout.accent)
  await page.keyboard.press('Escape')
  await runner.locator('#runner-mock summary').click()
  await expect(runner.locator('#runner-mock-response')).toContainText('"success": true')
  await runner.locator('#runner-mock-scenario').selectOption({ label: 'HTTP 401 · Token 已过期或失效' })
  await expect(runner.locator('#runner-mock-response')).toContainText('"code": "300001"')
  await close.click()
  await expect(runner).toBeHidden()
  const debug = page.locator('.endpoint-panel.active .endpoint-head [data-debug-entry="open"]')
  await debug.click()
  await expect(runner).toBeVisible()
  await expect(page.locator('#runner-path')).toHaveText('/api/rule/openapi/CREDIT_CHECK_LONG_RULE_CODE')
  expect(JSON.parse(await page.locator('#runner-body').inputValue())).toEqual({ amount: 25 })
  await close.click()
  await rows.nth(3).click()
  for (const width of [1440, 1024, 320]) {
    await page.setViewportSize({ width, height: 800 })
    await rows.nth(4).hover()
    const layout = await rows.evaluateAll(items => items.map(row => {
      const type = row.firstElementChild.getBoundingClientRect()
      const style = getComputedStyle(row)
      return { height: row.getBoundingClientRect().height, typeWidth: type.width, typeHeight: type.height,
        divider: style.borderBottomWidth, background: style.backgroundColor, overflow: row.scrollWidth - row.clientWidth }
    }))
    expect(layout[0].typeWidth).toBeGreaterThan(0)
    for (const row of layout) {
      expect(row.height).toBe(layout[0].height)
      expect(row.typeHeight).toBe(layout[0].typeWidth)
      expect(row.typeWidth).toBe(layout[0].typeWidth)
      expect(row.divider).not.toBe('0px')
      expect(row.overflow).toBeLessThanOrEqual(1)
    }
    expect(layout[3].background).not.toBe(layout[4].background)
  }
  await rows.nth(1).click()
  await page.locator('.endpoint-panel.active').getByRole('button', { name: '调试' }).click()
  await expect(page.locator('#runner-method')).toHaveText('GET')
  await expect(page.locator('#runner-path')).toHaveText('/actuator/health/readiness')
  await expect(page.locator('#runner-auth')).toBeHidden()
  await close.click()
  await rows.nth(2).click()
  await page.locator('.endpoint-panel.active').getByRole('button', { name: '调试' }).click()
  await expect(page.locator('#runner-method')).toHaveText('POST')
  await expect(page.locator('#runner-path')).toHaveText('/api/rule/auth/token')
  await expect(page.locator('#runner-auth')).toBeVisible()
  await close.click()
  await rows.first().click()
  await expect(page.locator('#overview')).toBeVisible()
  harness.assertClean()
})

const pages = [
  {
    name: '项目管理',
    path: '/project',
    rowText: 'e2e_project',
    createButton: '新建项目',
    dialogTitle: '新建项目',
    listApi: '/api/rule/project/list'
  },
  {
    name: '规则管理',
    path: '/rule',
    rowText: 'age_rule',
    createButton: '新建规则',
    dialogTitle: '新建规则',
    listApi: '/api/rule/definition/list'
  },
  {
    name: '变量管理',
    path: '/variable',
    rowText: 'age',
    createButton: '新建字段',
    dialogTitle: '新建字段',
    listApi: '/api/rule/variable/list',
    projectSelectIndex: 1
  },
  {
    name: '名单管理',
    path: '/list',
    rowText: 'mobile_black',
    createButton: '新建名单库',
    dialogTitle: '新建名单库',
    listApi: '/api/rule/list/library'
  },
  {
    name: '外数管理',
    path: '/datasource',
    rowText: 'credit_vendor',
    createButton: '新建数据源',
    dialogTitle: '新建外数数据源',
    createRoute: '/datasource/source/new',
    listApi: '/api/rule/datasource/list'
  },
  {
    name: '数据库管理',
    path: '/database',
    rowText: 'risk_mysql',
    createButton: '新建数据库',
    dialogTitle: '新建数据库数据源',
    createRoute: '/database/new',
    listApi: '/api/rule/database/list'
  },
  {
    name: '模型管理',
    path: '/model',
    rowText: 'credit_score',
    createButton: '上传模型',
    dialogTitle: '上传模型',
    listApi: '/api/rule/model/list'
  }
]

function visibleFilterArea(page) {
  return page.locator('.uiue-search-container:visible, .tab-filter-row:visible').first()
}

async function projectCodeInput(page, pageCase) {
  if (pageCase.projectSelectIndex != null) {
    return visibleFilterArea(page)
      .locator('.remote-filter-input input:visible')
      .first()
  }
  return page
    .locator('.el-form-item')
    .filter({ hasText: '项目编码' })
    .locator('input:visible')
    .first()
}

async function expectTextSelectable(locator, expectedText) {
  const selection = await locator.evaluate(element => {
    const range = document.createRange()
    range.selectNodeContents(element)
    const rangeText = range.toString()
    const currentSelection = window.getSelection()
    currentSelection.removeAllRanges()
    currentSelection.addRange(range)
    return {
      text: currentSelection.toString(),
      rangeText,
      userSelect: window.getComputedStyle(element).userSelect,
      inertAncestor: element.closest('[inert]')?.outerHTML.slice(0, 300)
    }
  })
  expect(selection.text, JSON.stringify(selection)).toBe(expectedText)
  expect(selection.userSelect).not.toBe('none')
}

for (const pageCase of pages) {
  test(`${pageCase.name}的数据、筛选、复制和弹框均可用`, async ({ page }) => {
    const pageErrors = []
    const consoleErrors = []
    page.on('pageerror', error => pageErrors.push(error.message))
    page.on('console', message => {
      if (message.type() === 'error') consoleErrors.push(message.text())
    })

    await page.setViewportSize({ width: 1440, height: 900 })
    const { requests, assertClean } = await installDistRoutes(page, {
      apiData: createManagementApiData()
    })
    await page.goto(`http://tianshu.local/index.html#${pageCase.path}`)

    const rowText = page.getByText(pageCase.rowText, { exact: true }).first()
    await expect(rowText).toBeVisible()
    await expect(visibleFilterArea(page)).toBeVisible()
    await expect(page.getByRole('button', { name: pageCase.createButton })).toBeVisible()

    const viewportMetrics = await page.evaluate(() => ({
      viewportWidth: window.innerWidth,
      documentWidth: document.documentElement.scrollWidth,
      bodyWidth: document.body.scrollWidth
    }))
    expect(viewportMetrics.documentWidth).toBeLessThanOrEqual(viewportMetrics.viewportWidth + 1)
    expect(viewportMetrics.bodyWidth).toBeLessThanOrEqual(viewportMetrics.viewportWidth + 1)

    await expectTextSelectable(rowText, pageCase.rowText)

    const projectInput = await projectCodeInput(page, pageCase)
    await expect(projectInput).toBeVisible()
    await projectInput.fill('e2e_project')
    const requestCount = requests.filter(request =>
      new URL(request.url).pathname === pageCase.listApi
    ).length
    await visibleFilterArea(page).getByRole('button', { name: '查询' }).first().click()
    await expect.poll(() => requests.filter(request =>
      new URL(request.url).pathname === pageCase.listApi
    ).length).toBeGreaterThan(requestCount)
    const lastListRequest = requests
      .filter(request => new URL(request.url).pathname === pageCase.listApi)
      .at(-1)
    expect(new URL(lastListRequest.url).searchParams.get('projectCode')).toBe('e2e_project')

    await visibleFilterArea(page).getByRole('button', { name: '重置' }).first().click()
    await expect(projectInput).toHaveValue('')

    await page.getByRole('button', { name: pageCase.createButton }).click()
    if (pageCase.createRoute) {
      await expect(page).toHaveURL(new RegExp(`#${pageCase.createRoute}$`))
      await expect(
        page.getByText(pageCase.dialogTitle, { exact: true }).first()
      ).toBeVisible()
      await expect(page.getByRole('button', { name: '保存', exact: true })).toBeVisible()
      await expect(page.getByRole('button', { name: '返回' })).toBeVisible()
      const createPageMetrics = await page.evaluate(() => ({
        viewportWidth: window.innerWidth,
        documentWidth: document.documentElement.scrollWidth,
        bodyWidth: document.body.scrollWidth
      }))
      expect(createPageMetrics.documentWidth).toBeLessThanOrEqual(
        createPageMetrics.viewportWidth + 1
      )
      expect(createPageMetrics.bodyWidth).toBeLessThanOrEqual(
        createPageMetrics.viewportWidth + 1
      )
      await page.getByRole('button', { name: '返回' }).click()
      await expect(rowText).toBeVisible()
      expect(pageErrors).toEqual([])
      expect(consoleErrors).toEqual([])
      assertClean()
      return
    }
    const dialog = page.locator('.el-dialog:visible').last()
    await expect(dialog).toBeVisible()
    await expect(dialog.getByText(pageCase.dialogTitle, { exact: true }).first()).toBeVisible()
    const viewport = page.viewportSize()
    // 弹窗可见时入场位移动画可能尚未结束，等待最终布局但保持原视口边界断言。
    await expect(async () => {
      const box = await dialog.boundingBox()
      expect(box).not.toBeNull()
      expect(box.x).toBeGreaterThanOrEqual(0)
      expect(box.y).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width).toBeLessThanOrEqual(viewport.width + 1)
      expect(box.y + box.height).toBeLessThanOrEqual(viewport.height + 1)
    }).toPass()

    const handle = dialog.getByRole('separator', { name: '拖拽调整弹窗大小' })
    await expect(handle).toHaveCount(1)
    const body = dialog.locator(':scope > .el-dialog__body')
    expect(await body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    expect(await body.evaluate(el => parseFloat(getComputedStyle(el).paddingTop))).toBeGreaterThanOrEqual(8)
    const before = await dialog.boundingBox()
    await handle.focus()
    await page.keyboard.press('ArrowRight')
    await page.keyboard.press('ArrowUp')
    await expect.poll(async () => (await dialog.boundingBox()).width).toBeGreaterThan(before.width)
    await expect.poll(async () => (await dialog.boundingBox()).height).toBeLessThan(before.height)

    await page.keyboard.press('Escape')
    await expect(dialog).toBeHidden()
    expect(pageErrors).toEqual([])
    expect(consoleErrors).toEqual([])
    assertClean()
  })
}

test('从上传模型到草稿执行、保存参数，再由列表进入同一未发布模型', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const routes = new Map([...createManagementApiData(), ...createDetailApiData()])
  const model = {
    ...routes.get('/api/rule/model/41'), modelCode: 'before_publish', modelName: '发布前测试模型',
    scope: 'GLOBAL', projectId: 0, currentVersion: 0, publishedVersion: null, status: 0
  }
  const draft = { id: '91', resourceId: '41', action: 'CREATE', status: 'EDITING', applicant: 'e2e', resourceType: 'MODEL' }
  const target = '/api/rule/model/draft/41/91'
  let uploaded = false
  let revision = 1
  let sample = '{"age":19}'
  const identity = () => ({ modelId: '41', draftId: '91', executionSource: 'DRAFT', modelDigest: 'file', configurationDigest: 'config-' + revision, snapshotDigest: 'snapshot-' + revision })
  routes.set('/api/rule/model/list', () => ({ records: uploaded ? [model] : [], total: uploaded ? 1 : 0 }))
  routes.set('/api/rule/model/checkCode', false)
  routes.set('POST /api/rule/model/upload', ({ request }) => {
    expect(request.postDataBuffer().toString()).toContain('candidate.pmml')
    uploaded = true
    return draft
  })
  routes.set('/api/rule/model/41', model)
  routes.set('/api/rule/governance/workspaces/MODEL/41', () => ({ ...draft, draftSnapshotJson: JSON.stringify(model) }))
  routes.set('/api/rule/resource-versions/MODEL/41', { drafts: [draft], actor: 'e2e', history: [], versions: [] })
  routes.set('/api/rule/model/versions/41', [])
  routes.set(target + '/test-context', () => ({
    ...identity(), model,
    schema: { inputs: [{ scriptName: 'age', label: '年龄', valueType: 'INTEGER' }], outputs: [], sampleParamsJson: sample }
  }))
  routes.set('POST ' + target + '/testParams', ({ request }) => {
    const body = request.postDataJSON()
    expect(body).toEqual({ expectedSnapshotDigest: 'snapshot-1', testParams: '{"age":35}' })
    sample = body.testParams
    revision++
    return draft
  })
  routes.set('POST ' + target + '/execute', ({ request, url }) => {
    expect(url.searchParams.get('configurationDigest')).toBe('config-' + revision)
    return { ...identity(), success: true, outputs: { result: request.postDataJSON().age * 2 } }
  })
  const harness = await installDistRoutes(page, { apiData: routes, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/index.html#/model')
  await page.getByRole('button', { name: '上传模型' }).click()
  const upload = page.getByRole('dialog', { name: '上传模型' })
  await upload.getByText('全局', { exact: true }).click()
  await upload.getByPlaceholder('英文编码，如 credit_score_model').fill(model.modelCode)
  await upload.getByPlaceholder('中文名称，如 信用评分模型').fill(model.modelName)
  await upload.locator('input[type=file]').setInputFiles({ name: 'candidate.pmml', mimeType: 'application/xml', buffer: Buffer.from('<PMML/>') })
  await upload.getByRole('button', { name: '上传', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '模型测试' })
  await expect(page).toHaveURL(/#\/model\/41$/)
  await expect(page.getByTestId('model-open-test')).toBeEnabled()
  await expect(dialog).not.toBeVisible()
  expect(harness.requests.some(req => req.url.includes(target + '/test-context'))).toBe(false)
  await page.getByTestId('model-open-test').click()
  await expect(dialog.getByTestId('model-test-version')).toContainText('发布前草稿 #91')
  const age = dialog.locator('.test-field-cell').filter({ hasText: '年龄' }).locator('input')
  await age.fill('35')
  await dialog.getByRole('button', { name: '保存测试参数' }).click()
  await expect.poll(() => revision).toBe(2)
  await expect(age).toHaveValue('35')
  await dialog.getByRole('button', { name: '执行测试' }).click()
  await expect(dialog.locator('.model-test-output')).toContainText('70')
  await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()
  await page.getByRole('button', { name: '返回', exact: true }).click()
  await page.getByRole('row').filter({ hasText: model.modelName }).getByRole('button', { name: '详情' }).click()
  await page.getByTestId('model-open-test').click()
  await expect(dialog.getByTestId('model-test-version')).toContainText('发布前草稿 #91')
  await expect(age).toHaveValue('35')
  harness.assertClean()
})
