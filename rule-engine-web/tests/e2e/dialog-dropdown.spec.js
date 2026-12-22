const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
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

test('新建字段切换取值方式时外框稳定，保留专用手柄和最小尺寸', async ({ page }) => {
  const apiData = createManagementApiData()
  apiData.set('/api/rule/variable/source-options', { apiOptions: [], dbOptions: [], listOptions: [] })
  apiData.set('/api/rule/dataobject/tree/1', { tree: [] })
  apiData.set('/api/rule/model/project/1/all', [])
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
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
