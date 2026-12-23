const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')

for (const colorScheme of ['LIGHT', 'DARK']) test(`${colorScheme} 指定版本、修改版本、已选定位与搜索保留`, async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.addInitScript(scheme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ schemaVersion: 1, colorScheme: scheme, accentPreset: 'THEME_BLUE', sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false })), colorScheme)
  const data = createDesignerApiData()
  data.get('/api/rule/variable/project/1').find(variable => variable.id === 1).displayVersion = 3
  const business = { versionSource: 'BUSINESS_VERSION', versionOwnerId: '1' }
  data.set('/api/rule/variable/picker-versions/1', [
    { ...business, versionId: '204', version: 4, displayVersion: 4, latest: false },
    { ...business, versionId: '203', version: 3, displayVersion: 3, latest: true },
    { ...business, versionId: '9007199254740993', version: 7, displayVersion: 2 },
    { versionId: '9007199254740993', version: 7, displayVersion: 2 }, { versionId: '201', version: 1, displayVersion: 1 },
  ])
  data.set('/api/rule/variable/picker-version/9007199254740993', ({ url }) => {
    expect(url.searchParams.get('versionSource')).toBe('BUSINESS_VERSION')
    return { ...business, versionId: '9007199254740993', version: 7, displayVersion: 2,
      refId: '1', refType: 'VARIABLE', code: 'age_before', label: '历史年龄', valueType: 'INTEGER', varSource: 'INPUT' }
  })
  const { requests, assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/designer/table/101')
  await page.getByRole('button', { name: '添加行', exact: true }).click()
  const field = page.getByPlaceholder('选择左操作数...')
  await field.click()
  const panel = page.locator('.fp-panel:visible')
  await expect(panel.getByRole('toolbar', { name: '配置面板' })).toBeVisible()
  expect(requests.some(request => request.url.includes('picker-versions'))).toBe(false)
  const row = panel.getByRole('row').filter({ has: page.getByRole('gridcell', { name: '年龄', exact: true }) })
  await expect(row.locator('.fp-version-select')).toContainText('最新版 · v3')
  await row.locator('.fp-version-select .el-select__wrapper').click()
  const options = page.locator('#' + await row.getByRole('combobox', { name: '选择字段版本' }).getAttribute('aria-controls'))
  await expect(options).toContainText('指定业务版本')
  await expect(options.getByRole('option')).toHaveText(['最新版 · v3', 'v4', 'v3', 'v2'])
  await expect(options).not.toContainText(/记录|修订|快照/)
  await page.getByRole('option', { name: 'v2', exact: true }).click()
  const historical = panel.getByRole('row').filter({ hasText: '历史年龄' })
  await historical.locator('.content-ref__name').dblclick()
  await expect(panel).toHaveCount(0)
  await expect(field).toHaveValue('历史年龄 age_before v2')
  await expect(page.locator('.vp-reference .content-ref__version')).toHaveText('v2')
  await expect(page.locator('.content-ref__type').first()).toHaveText('123')
  await field.click()
  await expect(panel.getByRole('row', { selected: true })).toContainText('历史年龄')
  await panel.getByRole('textbox', { name: '搜索内容名称或编码' }).fill('age')
  await panel.getByRole('button', { name: /^常量/ }).click()
  await expect(panel.getByRole('textbox', { name: '搜索内容名称或编码' })).toHaveValue('age')
  await panel.getByRole('button', { name: /^变量/ }).click()
  await panel.getByRole('row').filter({ hasText: '历史年龄' }).locator('.fp-version-select .el-select__wrapper').click()
  await page.getByRole('option', { name: '最新版 · v3', exact: true }).click()
  await expect(field).toHaveValue('年龄 age 最新·v3')
  const preview = panel.locator('.fp-preview')
  await panel.getByRole('row').filter({ has: page.getByRole('gridcell', { name: '年龄', exact: true }) }).locator('.content-ref__name').click()
  await expect(preview).toContainText('年龄 · age · Integer (Integer) · 分类：普通变量 · 版本：最新 · v3')
  await preview.hover()
  await expect(page.locator('.field-picker-preview-tooltip:visible')).toContainText('年龄 · age · Integer (Integer) · 分类：普通变量 · 版本：最新 · v3')
  expect(await preview.evaluate(element => getComputedStyle(element).whiteSpace)).toBe('nowrap')
  await expect(page.getByRole('listbox', { name: '选择字段版本' })).toBeHidden()
  await page.screenshot({ path: testInfo.outputPath(`field-version-${colorScheme.toLowerCase()}.png`) })
  assertClean()
})
