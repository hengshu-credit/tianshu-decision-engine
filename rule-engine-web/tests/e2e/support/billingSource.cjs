const { expect } = require('@playwright/test')

async function selectLegacySummary(page) {
  const panel = page.getByRole('tabpanel', { name: '计费汇总' })
  const field = panel.locator('.uiue-filter-toolbar .billing-source-filter')
  await expect(field).toContainText('客户计费汇总')
  await field.locator('.el-select__wrapper').click()
  await page.getByRole('option', { name: '历史计费与成本', exact: true }).click()
  await expect(field).toContainText('历史计费与成本')
}

module.exports = { selectLegacySummary }
