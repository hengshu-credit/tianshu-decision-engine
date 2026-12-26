const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)

async function openDialog(page, route, name) {
  await page.goto(origin + '/#/' + route)
  await page.getByRole('button', { name, exact: true }).first().click()
  const dialog = page.locator('.el-dialog:visible').last()
  await expect(dialog).toBeVisible()
  await expect(page.locator('.dialog-fade-enter-active')).toHaveCount(0)
  await expect(dialog.locator('.dialog-resize-handle')).toHaveCount(1)
  return dialog
}

async function palette(page) {
  return page.evaluate(() => {
    const probe = document.createElement('span')
    document.body.append(probe)
    const result = {}
    for (const key of ['bg-elevated', 'bg-surface', 'bg-active', 'primary-text', 'primary-soft-hover-bg', 'border', 'text-disabled']) {
      probe.style.background = 'var(--tianshu-' + key + ')'
      result[key] = getComputedStyle(probe).backgroundColor
    }
    probe.remove()
    return result
  })
}

test('模型范围切换不移动弹窗，手动调整后保持新尺寸，正文独立滚动', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 1060 })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: createManagementApiData() })
  const dialog = await openDialog(page, 'model?projectId=1', '上传模型')
  const start = await dialog.boundingBox()
  const project = dialog.getByText('所属项目', { exact: true })
  await expect(project).toBeVisible()
  await dialog.getByText('全局', { exact: true }).click()
  await expect(project).toBeHidden()
  expect(await dialog.boundingBox()).toEqual(start)

  const grip = dialog.locator('.dialog-resize-handle')
  await grip.hover()
  await page.mouse.down()
  const corner = await grip.boundingBox()
  await page.mouse.move(corner.x + corner.width / 2 + 32, corner.y + corner.height / 2 - 60, { steps: 6 })
  await page.mouse.up()
  const resized = await dialog.boundingBox()
  expect(resized.width).toBeGreaterThan(start.width + 50)
  expect(resized.height).toBeLessThan(start.height - 100)
  await dialog.getByText('项目级', { exact: true }).click()
  await expect(project).toBeVisible()
  expect(await dialog.boundingBox()).toEqual(resized)
  const body = dialog.locator('.el-dialog__body')
  expect(await body.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true)
  await body.hover()
  await page.mouse.wheel(0, 360)
  await expect.poll(() => body.evaluate(el => el.scrollTop)).toBeGreaterThan(0)
  await expect(grip).toBeInViewport()
  await expect(dialog.locator('.el-dialog__footer')).toBeInViewport()
  await dialog.locator('.el-dialog__headerbtn').click()
  await expect(dialog).toBeHidden()
  const reopened = await openDialog(page, 'model?projectId=1', '上传模型')
  await reopened.getByText('全局', { exact: true }).click()
  expect(await reopened.boundingBox()).toEqual(resized)
  assertClean()
})

function variableFixtures() {
  const apiData = createManagementApiData()
  apiData.set('/api/rule/variable/source-options', { apiOptions: [], dbOptions: [], listOptions: [] })
  apiData.set('/api/rule/dataobject/tree/1', { tree: [] })
  apiData.set('/api/rule/model/project/1/all', [])
  return apiData
}

test('字段首屏可配置来源，底部提交能看见首个校验错误', async ({ page }) => {
  await page.setViewportSize({ width: 1366, height: 768 })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: variableFixtures() })
  const dialog = await openDialog(page, 'variable?projectId=1', '新建字段')
  const body = dialog.locator('.el-dialog__body')
  const code = dialog.getByPlaceholder('英文标识，如 taxAmount')
  await expect(dialog.getByRole('button', { name: /请求输入/ })).toBeInViewport({ ratio: 1 })
  const closeNote = dialog.getByRole('button', { name: '关闭新建资源检查说明' })
  await closeNote.click()
  await expect(dialog.getByText('配置预检', { exact: true })).toHaveCount(0)
  await page.setViewportSize({ width: 390, height: 740 })
  await expect(code).toBeInViewport({ ratio: 1 })
  const name = dialog.getByPlaceholder('中文名称，如 应纳税额')
  await name.fill('税额')
  await body.hover()
  await page.mouse.wheel(0, 2400)
  await expect(code).not.toBeInViewport()
  await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
  const error = dialog.locator('.el-form-item.is-error .el-form-item__error').first()
  await expect(error).toContainText('编码')
  await expect(error).toBeInViewport({ ratio: 1 })
  await expect(code).toBeInViewport({ ratio: 1 })
  await expect(name).toHaveValue('税额')
  await code.fill('taxAmount')
  await code.press('Tab')
  await expect(error).toHaveCount(0)
  expect(await body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  assertClean()
})

test('新建字段逐项提示作用范围和项目，修正后保留编码和名称', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: variableFixtures() })
  const dialog = await openDialog(page, 'variable', '新建字段')
  const code = dialog.getByPlaceholder('英文标识，如 taxAmount')
  const name = dialog.getByPlaceholder('中文名称，如 应纳税额')
  await code.fill('Tax_Amount')
  await name.fill('应纳税额')
  const save = dialog.getByRole('button', { name: '保存草稿', exact: true })
  const error = dialog.locator('.el-form-item__error')
  await save.click()
  await expect(error).toHaveText(['请选择作用范围'])
  await dialog.locator('.scope-project-fields .el-select__wrapper').first().click()
  await page.getByRole('option', { name: /项目级/ }).click()
  await save.click()
  await expect(error).toHaveText(['请选择所属项目'])
  await dialog.locator('.scope-project-fields .el-select__wrapper').last().click()
  await page.getByRole('option', { name: /e2e_project/ }).click()
  await expect(error).toHaveCount(0)
  await expect(code).toHaveValue('Tax_Amount')
  await expect(name).toHaveValue('应纳税额')
  assertClean()
})

test('桌面拖窄新建函数弹窗仍能连续编辑、删除参数', async ({ page }) => {
  await page.setViewportSize({ width: 1400, height: 960 })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: createDetailApiData() })
  const dialog = await openDialog(page, 'function?projectId=1', '新建函数')
  await dialog.getByRole('button', { name: '添加参数' }).click()
  const grip = dialog.locator('.dialog-resize-handle')
  await grip.hover()
  const corner = await grip.boundingBox()
  await page.mouse.down()
  await page.mouse.move(corner.x + corner.width / 2 - 208, corner.y + corner.height / 2, { steps: 5 })
  await page.mouse.up()
  expect((await dialog.boundingBox()).width).toBeLessThan(360)
  const input = dialog.getByLabel('参数 2 名称')
  await input.fill('score')
  await expect(dialog.getByRole('button', { name: '删除参数 2' })).toBeInViewport({ ratio: 1 })
  expect(await dialog.locator('.el-dialog__body').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  await dialog.getByRole('button', { name: '删除参数 1' }).click()
  await expect(dialog.getByLabel('参数 1 名称')).toHaveValue('score')
  await expect(input).toHaveCount(0)
  assertClean()
})

test('对象的接口、数据库来源未配置时不显示全部就绪，切回手动保留定义', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: variableFixtures() })
  await page.goto(origin + '/#/variable?projectId=1')
  await page.getByRole('tab', { name: '数据对象', exact: true }).click()
  await page.getByRole('button', { name: '新建对象', exact: true }).click()
  const dialog = page.locator('.el-dialog:visible').last()
  const code = dialog.getByPlaceholder('英文标识，如 TaxRequest')
  await code.fill('Client_Report')
  await dialog.getByPlaceholder('中文名称，如 税务请求').fill('客户报告')
  const progress = dialog.locator('.object-config-guide [role="status"]')
  await expect(progress).toHaveText('3 / 3 已就绪')
  for (const source of ['API 外数', '数据库查询', '手动']) {
    await dialog.locator('.el-form-item').filter({ hasText: /^来源类型/ }).locator('.el-select').click()
    await page.getByRole('option', { name: source, exact: true }).click()
    await expect(progress).toHaveText(source === '手动' ? '3 / 3 已就绪' : '2 / 3 已就绪')
    await expect(code).toHaveValue('Client_Report')
  }
  assertClean()
})

for (const route of ['list', 'datasource']) {
  test((route === 'list' ? '名单库' : '外数数据源') + '从全局切回项目级时明确要求选择项目', async ({ page }) => {
    const apiData = new Map([...createManagementApiData(), ...createDetailApiData()])
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
    await page.goto(origin + '/#/' + route)
    await page.getByRole('button', { name: route === 'list' ? '新建名单库' : '新建数据源', exact: true }).click()
    const form = page.locator('.configuration-form:visible')
    const select = label => form.locator('.el-select__wrapper').filter({ has: page.getByLabel(label) })
    for (const scope of ['全局', '项目级']) {
      await select('作用范围').click()
      await page.getByRole('option', { name: scope, exact: true }).click()
    }
    await page.getByRole('button', { name: route === 'list' ? '保存草稿' : '保存', exact: true }).click()
    const error = form.getByText('请选择所属项目', { exact: true })
    await expect(error).toBeInViewport({ ratio: 1 })
    await select('所属项目').click()
    await page.getByRole('option', { name: /e2e_project/ }).click()
    await expect(error).toHaveCount(0)
    if (route === 'datasource') {
      const url = form.getByLabel('基础地址')
      await url.fill('https://example.test')
      await url.clear()
      await expect(form.getByText('请输入基础地址', { exact: true })).toBeVisible()
      await select('协议').click()
      await page.getByRole('option', { name: '内部规则引擎' }).click()
      await expect(form.getByText('请输入基础地址', { exact: true })).toHaveCount(0)
    }
    assertClean()
  })
}

test('窄屏上传模型完整展示所有支持的文件类型', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 740 })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: createManagementApiData() })
  const dialog = await openDialog(page, 'model?projectId=1', '上传模型')
  const prompt = dialog.locator('.model-file-prompt small')
  await expect(prompt).toContainText('.onnx')
  await expect(prompt).toBeInViewport({ ratio: 1 })
  expect(await prompt.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  assertClean()
})

test('新建字段切换取值方式时外框稳定，保留专用手柄和最小尺寸', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: variableFixtures() })
  const dialog = await openDialog(page, 'variable?projectId=1', '新建字段')
  const start = await dialog.boundingBox()
  for (const name of [/名单匹配/, /外数接口/, /请求输入/]) {
    const choice = dialog.getByRole('button', { name }).first()
    await choice.click()
    await expect(choice).toHaveAttribute('aria-pressed', 'true')
    expect(await dialog.boundingBox()).toEqual(start)
  }
  const grip = dialog.locator('.dialog-resize-handle')
  await grip.hover()
  await page.mouse.down()
  await page.mouse.move(300, 220)
  await page.mouse.up()
  expect(await dialog.boundingBox()).toMatchObject({ width: 720, height: 520 })
  assertClean()
})

test('SFTP 配置弹窗可用方向键调整宽高，缩小视口后表单不横向溢出', async ({ page }) => {
  const permissions = ['sftp:view', 'sftp:create', 'sftp:edit', 'project:view']
  const apiData = {
    '/api/rule/sftp/list': { records: [], total: 0 },
    '/api/auth/console/config': { loginEnabled: true },
    '/api/auth/console/me': { userId: 7, username: 'limited', permissions, defaultPermissions: permissions, globalEditable: false },
    '/api/auth/console/preferences/theme': { ...DEFAULT_THEME_CONFIG, colorScheme: 'DARK' },
    'POST /api/rule/console/activity': true,
  }
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
  const dialog = await openDialog(page, 'sftp?projectId=1', '新建 SFTP 数据源')
  await dialog.locator('.el-select__wrapper').first().click()
  const disabled = page.getByRole('option', { name: /全局/ })
  await expect(disabled).toBeDisabled()
  await disabled.hover()
  await expect(disabled).toHaveCSS('color', (await palette(page))['text-disabled'])
  await expect(disabled).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)')
  await page.keyboard.press('Escape')
  await expect(disabled).toBeHidden()
  const start = await dialog.boundingBox()
  const grip = dialog.getByRole('separator', { name: '拖拽调整弹窗大小' })
  await grip.press('ArrowLeft')
  await grip.press('ArrowUp')
  expect(await dialog.boundingBox()).toMatchObject({ width: start.width - 20, height: start.height - 20 })
  await page.setViewportSize({ width: 390, height: 680 })
  await expect(grip).toBeInViewport()
  const body = dialog.locator('.el-dialog__body')
  expect(await body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  await expect(dialog.locator('.el-dialog__footer')).toBeInViewport()
  assertClean()
})

for (const colorScheme of ['LIGHT', 'DARK']) {
  test('弹窗及挂在 body 的下拉框使用主题色，支持鼠标和键盘选择 ' + colorScheme, async ({ page }) => {
    await page.addInitScript(config => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(config)),
      { ...DEFAULT_THEME_CONFIG, colorScheme, accentMode: 'CUSTOM_SOLID', customSolidColor: '#107C71' })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: createManagementApiData() })
    const dialog = await openDialog(page, 'model?projectId=1', '上传模型')
    await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
    const colors = await palette(page)
    await expect(dialog).toHaveCSS('background-color', colors['bg-elevated'])
    const select = dialog.locator('.el-select__wrapper').filter({ hasText: '自动识别' })
    await expect(select).toHaveCSS('background-color', colors['bg-surface'])
    await select.click()
    const panel = page.locator('body > div > .el-select__popper:visible')
    await expect(panel).toHaveCSS('border-top-color', colors.border)
    await expect(panel).toHaveCSS('background-color', colors['bg-elevated'])
    const option = panel.getByRole('option', { name: 'XGBoost' })
    await option.hover()
    await expect(option).toHaveCSS('background-color', colors['primary-soft-hover-bg'])
    await option.click()
    const chosen = dialog.locator('.el-select__wrapper').filter({ hasText: 'XGBoost' })
    await chosen.click()
    await page.mouse.move(0, 0)
    await page.keyboard.press('ArrowDown')
    await expect(panel.getByRole('option', { name: 'LightGBM' })).toHaveCSS('background-color', colors['primary-soft-hover-bg'])
    await expect(option).toHaveCSS('color', colors['primary-text'])
    await expect(option).toHaveCSS('background-color', colors['bg-active'])
    await page.keyboard.press('Escape')
    await expect(panel).toBeHidden()
    await expect(chosen).toBeVisible()
    assertClean()
  })
}

test('执行日志的版本菜单重新展开后显示已选版本，悬停其他选项不改选中值', async ({ page }) => {
  const apiData = createOperationsApiData()
  apiData.set('/api/rule/definition/versions/101', [{ businessVersion: 3, version: 18 }])
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.goto(origin + '/#/log')
  const input = page.getByLabel('执行版本范围')
  await input.click()
  await page.locator('.execution-rule-option').filter({ hasText: 'age_rule' }).hover()
  const option = page.locator('.execution-version-option').filter({ hasText: 'v3' })
  await option.click()
  await expect(input).toHaveValue(/v3/)
  await input.click()
  await page.locator('.execution-version-option').filter({ hasText: '最新版' }).hover()
  await expect(option).toHaveAttribute('aria-pressed', 'true')
  await expect(option).toHaveCSS('background-color', (await palette(page))['bg-active'])
  assertClean()
})
