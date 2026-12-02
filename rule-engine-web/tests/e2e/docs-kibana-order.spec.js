const path = require('node:path')
const { expect, test } = require('@playwright/test')
const { screenshotRoot, screenshotViewport } = require('../../../scripts/docs/screenshot-files.cjs')
const { recordCapture } = require('../../../scripts/docs/capture-manifest.cjs')

// This opt-in capture uses the retained synthetic CREDIT_ADMISSION order in the local demo archive.
const order = '21fddad4-401b-4aab-8c89-bf5dd000cd1d'
const trace = 'DFP000220261128162431738338LAGJK0U0D'
const base = process.env.KIBANA_DOCS_URL
test.use({ viewport: screenshotViewport, locale: 'zh-CN', timezoneId: 'UTC' })

test('从 Kibana 登录直接查看已留存的授信订单和主策略执行', async ({ page }) => {
  test.skip(!base, '设置 KIBANA_DOCS_URL 和个人读者凭据后采集真实演示订单')
  test.setTimeout(120000)
  await page.goto(base.replace(/\/$/, '') + '/')
  await page.locator('input[name="username"]').fill(process.env.KIBANA_DOCS_USERNAME)
  await page.locator('input[type="password"]').fill(process.env.KIBANA_DOCS_PASSWORD)
  await page.locator('button[type="submit"]').click()
  await expect(page).toHaveURL(/\/app\/discover#\/view\/tianshu-order-history/, { timeout: 60000 })
  const grid = page.locator('[data-test-subj="discoverDocTable"]')
  const query = page.locator('[data-test-subj="queryInput"]')
  await expect(grid).toBeVisible({ timeout: 60000 })
  const images = []
  async function capture(kql, hits, name) {
    await query.fill(kql)
    await page.locator('[data-test-subj="querySubmitButton"]').click()
    await expect(grid).toHaveAttribute('data-document-number', String(hits), { timeout: 30000 })
    const hideChart = page.getByRole('button', { name: '隐藏图表', exact: true })
    if (await hideChart.isVisible()) await hideChart.click()
    await query.blur()
    const filename = 'project-usage-credit-kibana-' + name + '.png'
    await page.screenshot({ path: path.join(screenshotRoot, filename), animations: 'disabled' })
    images.push(filename)
  }
  const byOrder = `order_no: "${order}"`
  await capture(byOrder, 56, 'order')
  await capture(`${byOrder} and root_trace_id: "${trace}"`, 48, 'execution')
  recordCapture('kibanaOrder', 'Kibana 8.17.3 Discover，个人只读账号查询真实演示库历史投递', images,
    { rule: 'CREDIT_ADMISSION', order, trace, orderDocuments: 56, executionDocuments: 48 })
})
