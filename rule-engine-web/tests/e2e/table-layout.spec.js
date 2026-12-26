const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const listPages = ['project', 'rule', 'variable', 'list', 'datasource', 'datasource?tab=api', 'database', 'sftp/logs', 'model', 'function', 'experiment', 'log', 'billing', 'account', 'approval']

function listData(route) {
  const apiData = createOperationsApiData()
  if (route === 'variable') apiData.set('/api/rule/variable/list', {
    records: [{ id: 1, varCode: 'credit_status', varLabel: '授信状态', varType: 'ENUM', varSource: 'API', scope: 'PROJECT', status: 1 }], total: 1
  })
  if (route === 'model') apiData.get('/api/rule/model/list').records[0].publishedVersion = 1
  apiData.set('/api/rule/console/accounts', [{ id: 1, username: 'reviewer', displayName: '业务审批账户', roleCodes: ['BUSINESS'], status: 1 }])
  apiData.set('/api/rule/console/roles', [{ id: 1, roleCode: 'BUSINESS', roleName: '业务管理员', status: 1 }])
  apiData.set('/api/rule/console/permissions', [])
  apiData.set('/api/rule/governance/requests/summary', { pendingCount: 1 })
  apiData.set('/api/rule/governance/requests', { records: [{ id: 1, requestNo: 'APPROVAL_001', resourceType: 'RULE', resourceName: '授信规则', action: 'UPDATE', status: 'PENDING', applicant: 'reviewer', createTime: '2026-09-07 10:00:00' }], total: 1 })
  apiData.set('/api/rule/sftp/list', { records: [], total: 0 })
  if (route === 'sftp/logs') apiData.set('/api/rule/runtime-log/list', {
    records: [{
      id: 23, traceId: 'sftp-read-23', success: 1, actionType: 'SFTP_VARIABLE_READ',
      targetRefId: 18, requestBody: JSON.stringify({ remotePath: '/reports/kyc/example.json' }),
    }],
    total: 1,
  })
  return apiData
}

for (const colorScheme of ['LIGHT', 'DARK']) {
  for (const route of listPages) {
    test(`${colorScheme} ${route} 列表固定操作列并保持单行和实色表头`, async ({ page }) => {
      await page.setViewportSize({ width: 1100, height: 900 })
      await page.addInitScript(scheme => {
        localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({
          schemaVersion: 1, colorScheme: scheme, accentPreset: 'LIQUID_PURPLE',
          sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false
        }))
      }, colorScheme)
      const apiData = listData(route)
      const { assertClean } = await installDistRoutes(page, { apiData })
      await page.goto(`http://tianshu.local/index.html#/${route}`)
      await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
      const table = page.locator('.el-table:visible').first()
      await expect(table.locator('.el-table__body tr').first()).toBeVisible()
      const header = table.locator('th').filter({ hasText: /^操作$/ })
      await expect(header).toHaveCSS('position', 'sticky')
      await expect(header).toHaveCSS('right', '0px')
      await expect(header.locator('.cell')).toHaveCSS('text-align', 'left')
      if (route === 'project') {
        // 七个入口包含版本与条件发布；仍逐按钮验证无裁剪、无换行。
        expect((await header.boundingBox()).width).toBeLessThanOrEqual(410)
      }
      await expect(table.locator('td.table-operation-column').first().locator('.cell')).toHaveCSS('text-align', 'left')
      const before = await header.boundingBox()
      const scrollWrap = table.locator('.el-scrollbar__wrap').first()
      await scrollWrap.evaluate(element => { element.scrollLeft = element.scrollWidth })
      await expect.poll(() => scrollWrap.evaluate(element => element.scrollLeft)).toBeGreaterThan(0)
      await expect.poll(async () => Math.abs((await header.boundingBox()).x - before.x)).toBeLessThan(1)
      const issues = await table.evaluate(element => {
        const problems = []
        const canvas = document.createElement('canvas')
        canvas.width = canvas.height = 1
        const context = canvas.getContext('2d')
        for (const cell of element.querySelectorAll('th, td')) {
          const content = cell.querySelector('.cell')
          if (content && getComputedStyle(content).whiteSpace !== 'nowrap') problems.push(`换行: ${cell.textContent.trim()}`)
          if (cell.classList.contains('table-operation-column') && content && content.scrollWidth > content.clientWidth) {
            problems.push(`操作列内容被裁剪: ${cell.textContent.trim()}`)
          }
          if (cell.tagName === 'TH' || cell.classList.contains('el-table-fixed-column--right')) {
            context.clearRect(0, 0, 1, 1)
            context.fillStyle = getComputedStyle(cell).backgroundColor
            context.fillRect(0, 0, 1, 1)
            if (context.getImageData(0, 0, 1, 1).data[3] !== 255) problems.push(`透明: ${cell.textContent.trim()}`)
          }
          const buttons = [...cell.querySelectorAll('button, a.route-button[href]')].filter(button => button.getBoundingClientRect().width > 0)
          if (cell.classList.contains('el-table-fixed-column--right') && buttons.length) {
            const bounds = cell.getBoundingClientRect()
            const firstTop = buttons[0].getBoundingClientRect().top
            if (cell.classList.contains('table-operation-column')) {
              for (let i = 1; i < buttons.length; i++) {
                const gap = buttons[i].getBoundingClientRect().left - buttons[i - 1].getBoundingClientRect().right
                if (Math.abs(gap - 8) > 1) problems.push(`操作按钮间距 ${gap}: ${buttons[i].textContent.trim()}`)
              }
            }
            for (const button of buttons) {
              const rect = button.getBoundingClientRect()
              if (Math.abs(rect.top - firstTop) > 1) problems.push(`按钮换行: ${button.textContent.trim()}`)
              if (rect.left < bounds.left || rect.right > bounds.right) problems.push(`按钮被裁剪: ${button.textContent.trim()}`)
            }
          }
        }
        return problems
      })
      expect(issues).toEqual([])
      assertClean()
    })
  }
}

function editableListData(route) {
  const apiData = listData(route)
  apiData.set('/api/rule/governance/workspaces/states', ({ url }) => url.searchParams.get('ids').split(',').map(resourceId => ({
    resourceId, effectiveStatus: 'ACTIVE', requestStatus: 'EDITING', action: 'UPDATE', owned: true,
  })))
  apiData.set('/api/rule/test-data/rules', [{ id: 41, projectId: 1, name: '订单编号', generator: 'UUID', valueType: 'STRING', builtin: false }])
  apiData.set('/api/rule/sftp/list', { records: [{ id: 51, scope: 'GLOBAL', datasourceCode: 'EXTERNAL', datasourceName: '外部文件源', status: 1 }], total: 1 })
  apiData.set('/api/rule/python-environment/list', [{ id: 'a'.repeat(64), resourceId: 61, name: '审批中环境', publicationStatus: 'PENDING', requestId: 62 }])
  apiData.set('/api/rule/ledger/events', [])
  apiData.set('/api/rule/ledger/timeline', { records: [], total: 0 })
  apiData.set('/api/rule/ledger/articles', { records: [{ id: 71, title: '文章草稿', scope: 'GLOBAL', hasDraft: true, canEdit: true }], total: 1 })
  return apiData
}

// 用同一行同时触发条件按钮，避免分别测试“发布”和“枚举”时漏掉最宽组合。
for (const [route, tab, labels] of [
  ['variable', '变量列表', ['详情', '编辑', '测试', '版本', '发布', '枚举', '删除']],
  ['variable', 'MOCK 规则', ['测试', '编辑', '关联字段', '删除']],
  ['sftp', '数据源配置', ['浏览文件', '编辑', '测试', '版本', '发布', '删除']],
  ['model', 'Python 环境', ['详情', '克隆', '版本', '查看审批']],
  ['ledger', '文章管理', ['继续编辑', '发布', '版本', '删除草稿']],
]) {
  test(`${tab} 全部行操作同时显示时不裁剪末尾按钮`, async ({ page }) => {
    const apiData = editableListData(route)
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
    await page.setViewportSize({ width: 1100, height: 900 })
    await page.goto(`${origin}/#/${route}`)
    await page.getByRole('tab', { name: tab, exact: true }).click()
    const cell = page.locator('.management-table:visible td.table-operation-column > .cell').last()
    const buttons = cell.getByRole('button')
    await expect(buttons).toHaveText(labels)
    await expect(buttons.last()).toBeInViewport({ ratio: 1 })
    expect(await cell.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    expect(await buttons.last().evaluate(uncovered)).toBe(true)
    assertClean()
  })
}

test('侧栏展开的窄窗口仍能查看变量编码并操作枚举草稿', async ({ page }) => {
  await page.setViewportSize({ width: 820, height: 900 })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { apiData: editableListData('variable'), origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.goto(origin + '/#/variable')
  const table = page.locator('.var-list-section .management-table')
  const remove = table.getByRole('button', { name: '删除', exact: true })
  await expect(table.getByRole('button', { name: '发布', exact: true })).toBeVisible()
  await remove.scrollIntoViewIfNeeded()
  expect(await table.locator('tbody td').first().evaluate(uncovered)).toBe(true)
  const code = table.getByRole('cell', { name: 'credit_status' })
  await code.evaluate(el => el.scrollIntoView({ inline: 'start', block: 'nearest' }))
  await expect.poll(() => code.evaluate(uncovered)).toBe(true)
  await expect(remove).toBeInViewport({ ratio: 1 })
  await page.setViewportSize({ width: 780, height: 900 })
  await expect(remove).not.toBeInViewport()
  await scrollMobileTable(page, table)
  await expect(remove).toBeInViewport({ ratio: 1 })
  await remove.click()
  const dialog = page.getByRole('dialog', { name: '确认删除' })
  await expect(dialog).toContainText('授信状态')
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.setViewportSize({ width: 1280, height: 900 })
  await expect(table.getByRole('columnheader', { name: '状态' })).toHaveCSS('position', 'sticky')
  assertClean()
})

// 仅断言可见无法发现其它列盖在数据之上，取单元格的实际命中元素。
function uncovered(cell) {
  const box = cell.getBoundingClientRect()
  return cell.contains(document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2))
}

// 表头和首行每一列都应移动相同距离，包括桌面端固定的时间、状态和操作列。
async function scrollMobileTable(page, table) {
  await expect(page.getByRole('button', { name: '操作列', exact: true })).toHaveCount(0)
  const cells = table.locator('thead th, tbody tr:first-child > td')
  const positions = () => cells.evaluateAll(nodes => nodes.map(node => node.getBoundingClientRect().left))
  const before = await positions()
  const wrap = table.locator('.el-scrollbar__wrap').first()
  const distance = await wrap.evaluate(el => {
    const start = el.scrollLeft
    el.scrollLeft = el.scrollWidth
    return el.scrollLeft - start
  })
  expect(distance).toBeGreaterThan(0)
  await expect.poll(async () => {
    const after = await positions()
    return Math.max(...before.map((left, index) => Math.abs(left - after[index] - distance)))
  }).toBeLessThan(1)
}

test.describe('手机表格', () => {
  test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true })

  for (const route of [...listPages, 'sftp']) {
    test(route + ' 首屏展示数据，表内横滑能到达行操作', async ({ page }) => {
      const { assertClean } = await installDistRoutes(page, { apiData: listData(route) })
      await page.goto('http://tianshu.local/#/' + route)
      const table = page.locator('.management-table:visible').first()
      const first = table.locator('tbody td').first()
      await expect(first).toBeInViewport({ ratio: 0.9 })
      expect(await first.evaluate(uncovered)).toBe(true)
      expect(await table.locator('thead th').first().evaluate(uncovered)).toBe(true)
      await expect(table.locator('th.table-operation-column')).not.toBeInViewport()
      await scrollMobileTable(page, table)
      await expect(first).not.toBeInViewport()
      const action = table.locator('td.table-operation-column').first().locator(':is(button, a.route-button[href]):visible').last()
      await expect(action).toBeInViewport({ ratio: 1 })
      expect(await action.evaluate(uncovered)).toBe(true)
      await expect(table.locator('td.table-operation-column :is(button, a.route-button[href]):visible').first()).toBeInViewport({ ratio: 1 })
      if (route === 'project') {
        await table.getByRole('button', { name: '进入', exact: true }).first().tap()
        await page.getByRole('tab', { name: '项目规则', exact: true }).tap()
        await expect(page.getByRole('tabpanel', { name: '项目规则' })).toContainText('age_rule')
      }
      assertClean()
    })
  }

  test('小屏多页可以翻页，切回桌面后恢复固定操作列', async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 667 })
    const apiData = listData('project')
    apiData.set('/api/rule/project/list', ({ url }) => {
      const pageNum = Number(url.searchParams.get('pageNum'))
      return { records: [{ id: pageNum, projectCode: 'code_' + pageNum, projectName: '项目' + pageNum }], total: 10000 }
    })
    const { assertClean } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/#/project')
    const pager = page.locator('.management-list-page .el-pagination')
    const next = pager.getByRole('button', { name: '下一页' })
    await expect(next).toBeInViewport({ ratio: 1 })
    await next.tap()
    const table = page.locator('.management-table')
    await expect(table.locator('tbody td').first()).toHaveText('code_2')
    for (const area of ['.layout-main', '.management-list-page', '.uiue-filter-toolbar', '.el-pagination']) {
      expect(await page.locator(area).evaluate(el => el.scrollWidth - el.clientWidth), area).toBeLessThanOrEqual(1)
    }
    await page.setViewportSize({ width: 1280, height: 800 })
    await expect(page.getByRole('button', { name: '操作列', exact: true })).toHaveCount(0)
    await expect(table.locator('td.table-operation-column').first()).toHaveCSS('position', 'sticky')
    assertClean()
  })

  for (const [route, tab] of [['database', '调用日志'], ['datasource', '调用日志'], ['model', '模型执行日志'], ['list', '名单日志']]) {
    test(route + ' 日志的时间和操作随表格滚动，点开详情后长文本不撑宽抽屉', async ({ page }) => {
      await page.addInitScript(config => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(config)), {
        ...DEFAULT_THEME_CONFIG, tableScrollMode: 'AUTO', colorScheme: 'DARK',
      })
      const { assertClean } = await installDistRoutes(page, { apiData: listData(route) })
      await page.goto('http://tianshu.local/#/' + route)
      await page.getByRole('tab', { name: tab, exact: true }).tap()
      await page.getByRole('button', { name: '设置表格显示字段' }).tap()
      const panel = page.locator('.table-column-settings__panel:visible')
      await expect(panel.getByText('时间', { exact: true })).toBeVisible()
      await expect(panel.getByText('固定右侧', { exact: true })).toBeHidden()
      await panel.getByRole('button', { name: '取消', exact: true }).tap()
      await expect(panel).toBeHidden()
      const table = page.locator('.module-call-log:visible .management-table')
      const first = table.locator('tbody td').first()
      await first.scrollIntoViewIfNeeded()
      expect(await first.evaluate(uncovered)).toBe(true)
      const time = table.getByRole('columnheader', { name: '时间', exact: true })
      await expect(time).not.toBeInViewport()
      await scrollMobileTable(page, table)
      await expect(time).toBeInViewport({ ratio: 1 })
      await table.getByRole('button', { name: '详情', exact: true }).first().tap()
      const body = page.locator('.el-drawer:visible .el-drawer__body')
      await expect(body).toContainText('trace_' + route)
      expect(await body.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
      assertClean()
    })
  }

  test('横屏仍能看到首列，说明和页脚可展开再收起', async ({ page }) => {
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData: listData('database'), origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
    await page.goto(origin + '/#/database')
    const toggle = page.getByRole('button', { name: '开源与联系' })
    await toggle.tap()
    await expect(page.getByRole('link', { name: 'github.com/itlubber' })).toBeInViewport()
    await toggle.tap()
    const trigger = page.getByRole('button', { name: '使用说明', exact: true })
    const panel = page.locator('.page-help .help-popover__panel[role="dialog"]')
    const intro = panel.getByRole('note', { name: '数据库管理提示' })
    const table = page.locator('.management-table:visible').first()
    const first = table.locator('tbody td').first()
    await expect(first).toBeInViewport({ ratio: 0.9 })
    expect(await first.evaluate(uncovered)).toBe(true)
    const position = await first.boundingBox()
    await expect(trigger).toHaveCount(1)
    await expect(trigger).toBeInViewport({ ratio: 1 })
    expect(await trigger.evaluate(uncovered)).toBe(true)
    await expect(page.locator('.guidance-close:visible')).toHaveCount(0)
    await expect(panel).toBeHidden()
    await trigger.tap()
    await expect(intro.locator('.guidance-body')).toBeVisible()
    await expect(intro.getByRole('button', { name: '关闭数据库管理提示' })).toBeVisible()
    await expect(panel.getByRole('listitem')).toHaveCount(3)
    await expect(panel).toBeInViewport({ ratio: 1 })
    expect(await panel.evaluate(uncovered)).toBe(true)
    expect(await panel.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    expect(await first.boundingBox()).toEqual(position)
    await trigger.tap()
    await expect(panel).toBeHidden()
    await expect(trigger).toHaveAttribute('aria-expanded', 'false')
    await expect(page.locator('.guidance-close:visible')).toHaveCount(0)
    expect(await first.boundingBox()).toEqual(position)
    expect(await first.evaluate(uncovered)).toBe(true)
    await page.setViewportSize({ width: 844, height: 390 })
    await first.scrollIntoViewIfNeeded()
    expect(await first.evaluate(uncovered)).toBe(true)
    await expect(page.locator('.mobile-menu-toggle')).toBeInViewport()
    await scrollMobileTable(page, table)
    assertClean()
  })

  test('时间筛选的两个月份和确认入口在屏内，空表不显示操作列快捷入口', async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 667 })
    const apiData = listData('log')
    apiData.set('/api/rule/log/list', { records: [], total: 0 })
    const { assertClean } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/#/log')
    await page.locator('.uiue-filter-toolbar .el-range-input').first().tap()
    const range = page.locator('.el-date-range-picker:visible')
    await expect(range.getByRole('button', { name: '确定', exact: true })).toBeInViewport({ ratio: 1 })
    const months = range.locator('.el-date-range-picker__content')
    await expect(months).toHaveCount(2)
    const [first, last] = await months.evaluateAll(nodes => nodes.map(node => node.getBoundingClientRect().toJSON()))
    expect(last.y).toBeGreaterThanOrEqual(first.bottom)
    expect(await range.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await range.getByRole('button', { name: '最近一周', exact: true }).tap()
    await page.getByRole('button', { name: '查询', exact: true }).tap()
    await expect(page.locator('.management-table .el-table__empty-text')).toBeVisible()
    await expect(page.getByRole('button', { name: '操作列', exact: true })).toHaveCount(0)
    assertClean()
  })
})

test('长函数参数保持单行并能悬停查看全文', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 900 })
  const apiData = createOperationsApiData()
  apiData.get('/api/rule/function/list').records[0].paramsJson = JSON.stringify(
    ['monthly_credit_application_count', 'maximum_authorized_credit_limit', 'risk_evaluation_score'].map(name => ({ name, type: 'NUMBER' }))
  )
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/function')
  const table = page.locator('.el-table:visible').first()
  const cell = table.locator('td').filter({ hasText: 'monthly_credit_application_count' })
  await expect(cell.locator('.cell')).toHaveCSS('white-space', 'nowrap')
  await cell.hover()
  await expect(page.getByRole('tooltip').filter({ hasText: 'risk_evaluation_score' })).toBeVisible()
  assertClean()
})

test('项目列表字段设置支持隐藏和排序并持久化', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const { assertClean } = await installDistRoutes(page)
  await page.goto('http://tianshu.local/index.html#/project')

  const table = page.locator('.el-table:visible').first()
  await expect(table.locator('.el-table__body tr').first()).toBeVisible()
  await page.getByRole('button', { name: '设置表格显示字段' }).click()
  await expect(page.getByText('显示字段', { exact: true })).toBeVisible()

  await page.getByRole('button', { name: '隐藏描述' }).click()
  await page.locator('[aria-label="下移字段"]').nth(2).click()
  await page.getByRole('button', { name: '应用', exact: true }).click()

  let headers = await table.locator('th .cell').allTextContents()
  headers = headers.map(text => text.trim()).filter(Boolean)
  expect(headers.indexOf('状态')).toBeLessThan(headers.indexOf('创建时间'))
  expect(headers).not.toContain('描述')

  await page.reload()
  const reloadedTable = page.locator('.el-table:visible').first()
  await expect(reloadedTable.locator('.el-table__body tr').first()).toBeVisible()
  const reloadedHeaders = (await reloadedTable.locator('th .cell').allTextContents())
    .map(text => text.trim())
    .filter(Boolean)
  expect(reloadedHeaders).not.toContain('描述')
  expect(reloadedHeaders.indexOf('状态')).toBeLessThan(reloadedHeaders.indexOf('创建时间'))
  assertClean()
})
