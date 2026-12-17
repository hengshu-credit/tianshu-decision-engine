const { selectLegacySummary } = require('./support/billingSource.cjs')
const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')

function deferred() {
  let resolve
  const promise = new Promise(yes => { resolve = yes })
  return { promise, resolve }
}

function pageOf(records, query) {
  const size = Number(query.get('pageSize'))
  const start = (Number(query.get('pageNum')) - 1) * size
  return { records: records.slice(start, start + size), total: records.length }
}

function field(page, container, label) {
  return container.locator('.el-form-item').filter({
    has: page.locator('.el-form-item__label').filter({ hasText: new RegExp(`^${label}$`) }),
  })
}

async function select(page, container, label, option) {
  await field(page, container, label).locator('.el-select').click()
  await page.getByRole('option', { name: option, exact: true }).click()
}

test('审批列表首屏、筛选和翻页失败后按当前条件重试，旧记录不可操作', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const data = createDocsApiData()
  const row = data.get('/api/rule/governance/requests').records[0]
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: data })
  let failing = true
  const calls = []
  await page.route('**/api/rule/governance/requests?**', async route => {
    const query = new URL(route.request().url()).searchParams
    const type = query.get('resourceType') || 'ALL'
    const pageNum = query.get('pageNum')
    calls.push([type, pageNum])
    const records = Array.from({ length: 31 }, (_, i) => ({
      ...row, id: i + 1, requestNo: type + '-' + String(i + 1).padStart(2, '0'),
    }))
    const response = failing ? platformResponse(null, 'SYSTEM_ERROR', '审批查询暂不可用') :
      platformResponse(pageOf(records, query))
    await route.fulfill({ status: failing ? 500 : 200, json: response })
  })
  await page.goto(origin + '/#/approval')
  const pane = page.locator('.approval-page')
  const retry = pane.getByRole('button', { name: '重新加载' })
  async function expectUnavailable() {
    await expect(retry).toBeVisible()
    await expect(pane).toContainText('审批查询暂不可用')
    await expect(pane.getByText('当前没有等待处理的审批')).toHaveCount(0)
    await expect(pane.getByRole('button', { name: /^(查看|通过|驳回)$/ })).toHaveCount(0)
    await expect(pane.locator('.el-pagination')).toHaveCount(0)
  }
  await expectUnavailable()
  failing = false
  await retry.click()
  await expect(pane.getByRole('row').filter({ hasText: 'ALL-01' })).toBeVisible()
  await select(page, pane, '资源类型', '规则')
  failing = true
  await pane.getByRole('button', { name: '查询', exact: true }).click()
  await expectUnavailable()
  failing = false
  await retry.click()
  await expect(pane.getByRole('row').filter({ hasText: 'RULE-01' })).toBeVisible()
  failing = true
  await pane.locator('.el-pagination .btn-next').click()
  await expectUnavailable()
  failing = false
  await retry.click()
  await expect(pane.getByRole('row').filter({ hasText: 'RULE-31' }).getByRole('button', { name: '查看' })).toBeVisible()
  await expect(pane.locator('.el-pager .is-active')).toHaveText('2')
  expect(calls.slice(-4)).toEqual([['RULE', '1'], ['RULE', '1'], ['RULE', '2'], ['RULE', '2']])
  expect(harness.unmatchedRequests).toEqual([])
  expect(harness.pageErrors).toEqual([])
  expect(harness.consoleErrors).toEqual(Array(3).fill(expect.stringMatching(/Failed to load resource:.*\b500\b/)))
})

test('变量列表真实超时后自动恢复，查询失败时可原地重试', async ({ page }) => {
  test.setTimeout(55000)
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const data = createDocsApiData()
  const record = data.get('/api/rule/variable/project/1')[0]
  const retry = deferred()
  let attempts = 0
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: data })
  await page.route('**/api/rule/variable/list?**', async route => {
    if (new URL(route.request().url()).searchParams.get('standaloneOnly') !== 'true') return route.fallback()
    attempts++
    if (attempts === 1) return // 挂起首个响应，让浏览器触发实际的 XHR 超时。
    if (attempts === 2) await retry.promise
    const response = attempts === 3 ? platformResponse(null, 'SYSTEM_ERROR', '验收查询失败')
      : platformResponse({ records: [record], total: 194 })
    await route.fulfill({ status: attempts === 3 ? 500 : 200, contentType: 'application/json', body: JSON.stringify(response) })
  })
  try {
    await page.goto(origin + '/#/variable')
    const pane = page.locator('#pane-list')
    const total = pane.locator('.el-pagination__total')
    await expect(pane.getByText('变量列表查询超时，正在重试…', { exact: true })).toBeVisible({ timeout: 22000 })
    await expect(total).toHaveCount(0)
    await expect(pane.getByText(/暂无字段/)).toHaveCount(0)
    expect(harness.requests.some(r => new URL(r.url).pathname === '/api/rule/dataobject/tree')).toBe(false)
    await expect(page.locator('.el-message--error')).toHaveCount(0)
    retry.resolve()
    await expect(total).toHaveText('共 194 条')
    await expect(pane.getByRole('cell', { name: record.varCode, exact: true }).first()).toBeVisible()
    await pane.getByRole('button', { name: '查询', exact: true }).click()
    await expect(pane.getByRole('alert')).toContainText('验收查询失败')
    await expect(pane.getByText(/暂无字段/)).toHaveCount(0)
    await expect(total).toHaveCount(0)
    await expect(page.locator('.el-message--error')).toHaveCount(0)
    await pane.getByRole('button', { name: '重新加载' }).click()
    await expect(total).toHaveText('共 194 条')
    await expect(pane.getByRole('alert')).toHaveCount(0)
    expect(attempts).toBe(4)
    expect(harness.unmatchedRequests).toEqual([])
    expect(harness.pageErrors).toEqual([])
    expect(harness.consoleErrors).toEqual([expect.stringMatching(/Failed to load resource:.*\b500\b/)])
  } finally { retry.resolve() }
})

for (const theme of ['LIGHT', 'DARK']) {
  test.describe(theme, () => {
    test.beforeEach(async ({ page }) => {
      await page.addInitScript(colorScheme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({
        schemaVersion: 1, colorScheme, accentPreset: 'THEME_BLUE', sidebarTheme: 'DARK',
        contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false,
      })), theme)
    })

    for (const entry of [
      { route: '/billing', tab: '计费配置', path: '/api/rule/billing/config/list', label: '计费编码', key: 'billingCode' },
      { route: '/billing', tab: '计费明细', path: '/api/rule/billing/record/list', label: '计费编码', key: 'billingCode' },
      { route: '/billing', tab: '计费汇总', path: '/api/rule/billing/summary/list', label: '计费编码', key: 'billingCode' },
      { route: '/log', tab: '执行明细', path: '/api/rule/log/list', label: 'Trace ID', key: 'traceId' },
    ]) {
      test(`${entry.tab} 翻页查询保持所选页码`, async ({ page }) => {
        const data = createDocsApiData()
        const record = data.get(entry.path).records[0]
        const records = Array.from({ length: 31 }, (_, i) => ({
          ...record, id: i + 1, [entry.key]: 'ROW_' + String(i + 1).padStart(2, '0'),
        }))
        data.set(entry.path, ({ url }) => pageOf(records, url.searchParams))
        const { assertClean } = await installDistRoutes(page, { apiData: data })
        await page.goto(`http://tianshu.local/index.html#${entry.route}`)
        await page.getByRole('tab', { name: entry.tab, exact: true }).click()
        if (entry.tab === '计费汇总') await selectLegacySummary(page)
        const body = page.locator('.el-table:visible .el-table__body').first()
        await expect(body).toContainText('ROW_01')
        await expect(body).not.toContainText('ROW_31')
        await page.locator('.el-pagination:visible .btn-next').click()
        await expect(body).toContainText('ROW_31')
        await expect(body).not.toContainText('ROW_01')
        await expect(page.locator('.el-pagination:visible .el-pager .is-active')).toHaveText('2')
        assertClean()
      })

      test(`${entry.tab} 旧响应不覆盖新查询，失败后可重新查询`, async ({ page }) => {
        const data = createDocsApiData(), delayed = deferred(), started = deferred()
        const record = data.get(entry.path).records[0]
        const result = key => ({ records: [{ ...record, [entry.key]: key }], total: 1 })
        const isOldTableRequest = url => url.pathname === entry.path &&
          url.searchParams.get(entry.key) === 'OLD' && url.searchParams.get('pageSize') === '30'
        data.set(entry.path, ({ url }) => {
          const key = url.searchParams.get(entry.key) || 'INITIAL'
          if (isOldTableRequest(url)) {
            started.resolve()
            return delayed.promise
          }
          return result(key)
        })
        const { assertClean } = await installDistRoutes(page, { apiData: data })
        await page.goto(`http://tianshu.local/index.html#${entry.route}`)
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme.toLowerCase())
        await page.getByRole('tab', { name: entry.tab, exact: true }).click()
        if (entry.tab === '计费汇总') await selectLegacySummary(page)
        const area = page.locator('.uiue-search-container:visible').first()
        const input = field(page, area, entry.label).locator('input').first()
        const body = page.locator('.el-table:visible .el-table__body').first()
        await expect(body).toContainText('INITIAL')
        await input.fill('OLD')
        await area.getByRole('button', { name: '查询', exact: true }).click()
        await started.promise
        await input.fill('CURRENT')
        await area.getByRole('button', { name: '查询', exact: true }).click()
        await expect(body).toContainText('CURRENT')
        const oldResponse = page.waitForResponse(response => isOldTableRequest(new URL(response.url())))
        delayed.resolve(result('OLD'))
        await (await oldResponse).finished()
        await input.click()
        await expect(body).toContainText('CURRENT')
        await expect(body).not.toContainText('OLD')
        await page.route(`**${entry.path}*`, async route => {
          if (new URL(route.request().url()).searchParams.get(entry.key) !== 'FAIL') return route.fallback()
          await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(platformResponse(null, 'SYSTEM_ERROR', '测试查询失败')) })
        })
        await input.fill('FAIL')
        await area.getByRole('button', { name: '查询', exact: true }).click()
        await expect(page.locator('.el-table:visible .el-table__empty-text')).toContainText('加载失败，请重新查询')
        await expect(page.locator('.el-pagination:visible')).toHaveCount(0)
        await input.fill('RECOVERED')
        await area.getByRole('button', { name: '查询', exact: true }).click()
        await expect(body).toContainText('RECOVERED')
        assertClean()
      })
    }

    test('计费对象切换与关窗重开不会显示上一轮候选', async ({ page }) => {
      const data = createDocsApiData(), delayed = deferred(), started = deferred()
      let ruleLoads = 0
      data.set('/api/rule/definition/list', () => {
        if (++ruleLoads === 1) { started.resolve(); return delayed.promise }
        return { records: [{ id: 9, ruleName: '重开后的规则', ruleCode: 'fresh_rule' }], total: 1 }
      })
      data.set('/api/rule/database/list', { records: [{ id: 22, datasourceName: '当前数据库', datasourceCode: 'current_db' }], total: 1 })
      const { assertClean } = await installDistRoutes(page, { apiData: data })
      await page.goto('http://tianshu.local/index.html#/billing')
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme.toLowerCase())
      await page.getByRole('button', { name: '新建计费项', exact: true }).click()
      const dialog = page.getByRole('dialog', { name: '新建计费配置', exact: true })
      await select(page, dialog, '作用范围', '全局')
      await started.promise
      await select(page, dialog, '计费对象', '数据库查询')
      const target = field(page, dialog, '指定对象').locator('.el-select')
      await expect(target).not.toHaveClass(/is-disabled/)
      await target.click()
      await expect(page.getByRole('option').filter({ hasText: 'current_db' })).toBeVisible()
      await page.keyboard.press('Escape')
      await dialog.getByRole('button', { name: '取消', exact: true }).click()
      await page.getByRole('dialog', { name: '未保存提醒', exact: true }).getByRole('button', { name: '继续离开', exact: true }).click()
      await expect(dialog).toBeHidden()
      await page.getByRole('button', { name: '新建计费项', exact: true }).click()
      await select(page, dialog, '作用范围', '全局')
      await expect(target).not.toHaveClass(/is-disabled/)
      const response = page.waitForResponse('**/api/rule/definition/list*')
      delayed.resolve({ records: [{ id: 11, ruleName: '过期规则', ruleCode: 'old_rule' }], total: 1 })
      await (await response).finished()
      await target.click()
      await expect(page.getByRole('option').filter({ hasText: 'fresh_rule' })).toBeVisible()
      await expect(page.getByRole('option').filter({ hasText: 'old_rule' })).toHaveCount(0)
      await page.keyboard.press('Escape')
      await dialog.getByRole('button', { name: '取消', exact: true }).click()
      assertClean()
    })

    test('计费候选失败提示就地重试并恢复选项', async ({ page }, testInfo) => {
      const data = createDocsApiData()
      let fail = true
      const { assertClean } = await installDistRoutes(page, { apiData: data })
      await page.route('**/api/rule/definition/list*', async route => {
        if (!fail) return route.fallback()
        fail = false
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ code: 500, message: '测试候选失败' }) })
      })
      await page.goto('http://tianshu.local/index.html#/billing')
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme.toLowerCase())
      await page.getByRole('button', { name: '新建计费项', exact: true }).click()
      const dialog = page.getByRole('dialog', { name: '新建计费配置', exact: true })
      await select(page, dialog, '作用范围', '全局')
      await expect(dialog.getByRole('alert')).toContainText('计费对象加载失败')
      await expect.poll(async () => (await field(page, dialog, '指定对象').locator('.el-select').boundingBox()).width).toBeGreaterThan(400)
      const message = dialog.getByRole('alert').locator('span').first()
      await expect.poll(async () => message.evaluate(element => element.getBoundingClientRect().height <= Number.parseFloat(getComputedStyle(element).lineHeight) + 1)).toBe(true)
      await dialog.screenshot({ path: testInfo.outputPath(`candidate-error-${theme}.png`), animations: 'disabled' })
      await page.setViewportSize({ width: 560, height: 800 })
      await expect(dialog.getByRole('button', { name: '重试', exact: true })).toBeInViewport()
      await expect.poll(async () => dialog.evaluate(element => element.getBoundingClientRect().right <= innerWidth)).toBe(true)
      await dialog.screenshot({ path: testInfo.outputPath(`candidate-error-narrow-${theme}.png`), animations: 'disabled' })
      await dialog.getByRole('button', { name: '重试', exact: true }).click()
      await expect(dialog.getByRole('alert')).toHaveCount(0)
      await field(page, dialog, '指定对象').locator('.el-select').click()
      await expect(page.getByRole('option').first()).toBeVisible()
      assertClean()
    })
  })
}
