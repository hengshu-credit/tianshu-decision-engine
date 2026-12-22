const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { reviewProductionRun, confirmProductionRun } = require('./support/ruleCaseTools.cjs')

const root = '/api/rule/test-runs'
const button = (scope, name) => scope.getByRole('button', { name, exact: true })
const dialog = (page, name) => page.getByRole('dialog', { name, exact: true })

for (const batch of [false, true]) {
  test('生产' + (batch ? '批量' : '单笔') + '测试中断后按 trace_id 恢复原订单，不再审批或发起新执行', async ({ page }) => {
    test.setTimeout(60000)
    const apiData = createOperationsApiData()
    const traceId = '0002-original-test-trace'
    const states = batch ? ['SUCCEEDED', 'INTERRUPTED', 'QUEUED'] : ['INTERRUPTED']
    const recoveries = states.map((status, index) => ({
      rowNo: index + 1, traceId: status === 'INTERRUPTED' ? traceId : 'other-' + index,
      status, canResume: status === 'INTERRUPTED', attemptNo: status === 'QUEUED' ? 0 : 1,
      reason: { SUCCEEDED: '已成功，不重复执行', INTERRUPTED: '服务中断，可按原输入恢复', QUEUED: '等待前一笔完成' }[status],
    }))
    let task, refreshes = 0
    const resumed = []
    apiData.set('/api/rule/definition/101', apiData.get('/api/rule/definition/list').records[0])
    apiData.set('/api/rule/governance/requests/summary', {})
    apiData.set('/api/rule/governance/requests', { records: [], total: 0 })
    apiData.set('POST ' + root + '/parse', { rows: [{ age: 30 }, { age: 42 }, { age: 50 }], fileDigest: 'a'.repeat(64) })
    apiData.set('POST ' + root + '/submit', ({ request }) => {
      const input = request.postDataJSON()
      task = { ...input, id: 'resume-1', targetName: '年龄判断规则', applicant: '测试员',
        rowCount: input.rows.length, status: 'PENDING', request: input }
      return task
    })
    apiData.set(root + '/list', ({ url }) => {
      const trace = url.searchParams.get('traceId')
      const found = url.searchParams.get('review') === 'true' ? task.status === 'PENDING' : !trace || trace === traceId
      return { total: found ? 1 : 0, records: found ? [task] : [] }
    })
    apiData.set('POST ' + root + '/resume-1/review', () => Object.assign(task, { status: 'APPROVED' }))
    apiData.set('POST ' + root + '/execute', () => Object.assign(task, {
      status: 'INTERRUPTED', canResume: true, recoveries,
      results: recoveries.map(row => ({ success: row.status === 'SUCCEEDED', executionStatus: row.status, traceId: row.traceId })),
      summary: { success: batch ? 1 : 0, failed: 0, remaining: batch ? 2 : 1 },
    }))
    function finish() {
      const results = recoveries.map(row => ({ success: true, traceId: row.traceId, result: { accepted: true },
        executionIdentity: { ...task.request.executionSource, definitionId: '101' } }))
      return Object.assign(task, { status: 'COMPLETED', canResume: false, results,
        recoveries: recoveries.map(row => ({ ...row, status: 'SUCCEEDED', canResume: false, reason: '已成功，不重复执行' })),
        summary: { success: results.length, failed: 0, remaining: 0 }, responseJson: JSON.stringify(results[0]) })
    }
    apiData.set('POST ' + root + '/resume-1/resume', ({ request }) => {
      resumed.push(request.postDataJSON())
      if (!batch) return finish()
      Object.assign(task, { status: 'RUNNING', canResume: false })
      return { id: task.id, status: task.status }
    })
    apiData.set(root + '/resume-1', () => task.status === 'RUNNING' && ++refreshes > 1 ? finish() : task)
    const { assertClean, requests } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/index.html#/test')
    if (batch) await page.getByRole('tab', { name: '批量测试' }).click()
    await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
    await page.getByRole('option', { name: /age_rule/ }).click()
    await page.getByText('生产调用', { exact: true }).click()
    if (batch) {
      await page.locator('input[type=file]').setInputFiles({ name: 'orders.xlsx',
        mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('fixture') })
    }
    await reviewProductionRun(page)
    await confirmProductionRun(page)
    await expect(page.locator('.run-status')).toContainText('已中断')
    await expect(button(page, '提交审批')).toBeDisabled()
    await button(page, '测试记录').click()
    const records = dialog(page, '测试记录')
    const trace = records.getByRole('textbox', { name: '追踪号 trace_id' })
    await trace.fill('other-id')
    await button(records, '查询').click()
    await expect(records).toContainText('未找到该追踪号对应的生产测试')
    await trace.fill(traceId)
    await trace.press('Enter')
    await button(records, '查看').click()
    const detail = dialog(page, '测试记录详情')
    const orders = detail.getByRole('region', { name: '生产订单执行状态' })
    await expect(orders).toContainText('服务中断，可按原输入恢复')
    await expect(orders).not.toContainText('other-')
    await expect(button(detail, '载入测试')).toHaveCount(0)
    if (batch) {
      await detail.getByRole('tab', { name: '结果明细' }).click()
      await expect(detail.locator('.run-summary').getByRole('row').filter({ hasText: 'other-2' })).toContainText('未执行')
      await expect(detail.locator('.run-summary').getByRole('row').filter({ hasText: traceId })).toContainText('已中断')
      await expect(detail.locator('.run-summary')).toContainText('未完成 2')
    }
    await page.setViewportSize({ width: 460, height: 800 })
    await expect.poll(() => detail.locator('.el-dialog__body').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    const resume = button(orders, '恢复执行')
    await resume.click()
    const confirmation = dialog(page, '确认恢复生产测试')
    await expect(confirmation).toContainText(traceId)
    await expect(confirmation).toContainText(batch ? '第 2 笔' : '第 1 笔')
    if (batch) await expect(confirmation).toContainText('跳过已完成的订单')
    await button(confirmation, '取消').click()
    expect(resumed).toEqual([])
    await resume.click()
    await button(confirmation, '确认恢复').click()
    await expect(orders).toContainText('已成功，不重复执行', { timeout: 10000 })
    await expect(resume).toHaveCount(0)
    expect(resumed).toEqual([{ traceId, confirmed: true, attemptNo: 1 }])
    for (const suffix of ['/submit', '/execute', '/resume-1/review']) {
      expect(requests.filter(r => new URL(r.url).pathname === root + suffix)).toHaveLength(1)
    }
    await button(detail, '关闭').click()
    await expect(records.getByRole('row').filter({ hasText: 'resume-1' })).toContainText('已完成')
    await page.keyboard.press('Escape')
    await expect(records).toBeHidden()
    await expect(page.locator('.run-status')).toContainText('已完成')
    if (!batch) await expect(page.locator('.test-result-content')).toContainText(traceId)
    assertClean()
  })
}

for (const batch of [false, true]) {
  test('生产' + (batch ? '批量' : '单笔') + '任务结束但回执未知时不允许载入或重发', async ({ page }) => {
    const apiData = createOperationsApiData()
    const task = { id: 'unknown-1', targetType: 'RULE', targetId: 101, targetName: '年龄判断规则',
      mode: 'PRODUCTION', batch, status: 'COMPLETED', hasUnknown: true, rowCount: 1 }
    const order = { rowNo: 1, traceId: 'original', status: 'UNKNOWN', reason: '请先核实原回执', canResume: false, attemptNo: 1 }
    apiData.set(root + '/list', { total: 1, records: [task] })
    apiData.set(root + '/unknown-1', { ...task, request: { ...task, rows: [{ age: 30 }] },
      recoveries: [order], results: [{ traceId: order.traceId, success: false, executionStatus: 'UNKNOWN' }],
      summary: { total: 1, success: 0, failed: 0, completed: 0, remaining: 1 } })
    const { requests, assertClean } = await installDistRoutes(page, { apiData })
    await page.goto('http://tianshu.local/index.html#/test')
    await button(page, '测试记录').click()
    const records = dialog(page, '测试记录')
    await expect(records).toContainText('状态待核实')
    await button(records, '查看').click()
    const detail = dialog(page, '测试记录详情')
    await expect(detail).toContainText('已结束，待核实')
    await expect(detail).toContainText('请先核实原回执')
    await expect(button(detail, '载入测试')).toHaveCount(0)
    await expect(button(detail, '恢复执行')).toHaveCount(0)
    expect(requests.some(item => /\/(execute|resume|submit)$/.test(item.url))).toBe(false)
    assertClean()
  })
}

test('中断批次只派发排队行，回执未知的订单保留原尝试，详情和列表都提示核实', async ({ page }) => {
  const apiData = createOperationsApiData()
  const task = { id: 'mixed', targetType: 'RULE', targetId: 101, targetName: '年龄判断规则',
    mode: 'PRODUCTION', batch: true, status: 'INTERRUPTED', rowCount: 2 }
  const uncertain = { rowNo: 1, traceId: 'no-receipt', status: 'UNKNOWN', canResume: false, attemptNo: 1,
    reason: '无法确认原调用是否已受理，请核对供应商回执，禁止重发' }
  const queued = { rowNo: 2, traceId: 'not-sent', status: 'QUEUED', canResume: true, attemptNo: 0 }
  const resumed = []
  apiData.set(root + '/list', { total: 1, records: [task] })
  apiData.set(root + '/mixed', () => {
    const done = resumed.length > 0
    return { ...task, request: { ...task, rows: [{ age: 30 }, { age: 40 }] },
      status: done ? 'COMPLETED' : 'INTERRUPTED', hasUnknown: true, canResume: !done,
      recoveries: [uncertain, done ? { ...queued, status: 'SUCCEEDED', canResume: false, attemptNo: 1 } : queued],
      results: [{ traceId: uncertain.traceId, executionStatus: 'UNKNOWN', success: false },
        { traceId: queued.traceId, executionStatus: done ? 'SUCCEEDED' : 'QUEUED', success: done }],
      summary: { total: 2, success: Number(done), failed: 0, completed: Number(done), remaining: done ? 1 : 2 } }
  })
  apiData.set('POST ' + root + '/mixed/resume', ({ request }) => {
    resumed.push(request.postDataJSON())
    return { id: 'mixed', status: 'RUNNING' }
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/test')
  await button(page, '测试记录').click()
  const records = dialog(page, '测试记录')
  await button(records, '查看').click()
  const detail = dialog(page, '测试记录详情')
  const orders = detail.getByRole('region', { name: '生产订单执行状态' })
  await expect(button(orders, '恢复执行')).toHaveCount(1)
  await button(orders.getByRole('row').filter({ hasText: 'not-sent' }), '恢复执行').click()
  const confirmation = dialog(page, '确认恢复生产测试')
  await expect(confirmation).toContainText('受理状态未知的订单也会跳过')
  await button(confirmation, '确认恢复').click()
  await expect(detail).toContainText('已结束，待核实')
  await expect(button(orders, '恢复执行')).toHaveCount(0)
  await expect(button(detail, '载入测试')).toHaveCount(0)
  await expect(orders.getByRole('row').filter({ hasText: 'no-receipt' })).toContainText('禁止重发')
  await button(detail, '关闭').click()
  await expect(records).toContainText('状态待核实')
  expect(resumed).toEqual([{ traceId: 'not-sent', confirmed: true, attemptNo: 0 }])
  assertClean()
})

test('离线批次中断后只能重新执行，每次提交独立请求', async ({ page }) => {
  const apiData = createOperationsApiData()
  const jobs = []
  apiData.set('POST ' + root + '/parse', { rows: [{ age: 30, trace_id: 'OFF-1', create_time: '2026-01-01 10:00:00' }], fileDigest: 'b'.repeat(64) })
  apiData.set('POST ' + root + '/execute', ({ request }) => {
    const input = request.postDataJSON()
    jobs.push(input)
    return { id: 'offline-' + jobs.length, mode: 'OFFLINE', batch: true, status: jobs.length > 1 ? 'COMPLETED' : 'FAILED', rowCount: 1 }
  })
  const failed = () => ({ ...jobs[0].request, id: 'offline-1', request: jobs[0].request, targetName: '年龄判断规则', status: 'FAILED', rowCount: 1 })
  apiData.set(root + '/list', () => ({ total: 1, records: [failed()] }))
  apiData.set(root + '/offline-1', failed)
  const { requests, assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/index.html#/test')
  await page.getByRole('tab', { name: '批量测试' }).click()
  await page.locator('.test-left .el-form-item').filter({ hasText: '规则' }).locator('.el-select').click()
  await page.getByRole('option', { name: /age_rule/ }).click()
  await expect(page.getByRole('radio', { name: '离线测试' })).toBeChecked()
  await page.locator('input[type=file]').setInputFiles({ name: 'orders.xlsx',
    mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('fixture') })
  await button(page, '执行测试').click()
  await expect(page.locator('.run-status')).toContainText('执行失败')
  await button(page, '测试记录').click()
  const records = dialog(page, '测试记录')
  await button(records, '查看').click()
  const detail = dialog(page, '测试记录详情')
  await expect(detail).toContainText('离线测试每次重新执行')
  await expect(button(detail, '恢复执行')).toHaveCount(0)
  await button(detail, '关闭').click()
  await page.keyboard.press('Escape')
  await expect(records).toBeHidden()
  await button(page, '执行测试').click()
  await expect(page.locator('.run-status')).toContainText('offline-2')
  expect(jobs).toHaveLength(2)
  expect(jobs[1]).toEqual(jobs[0])
  expect(jobs[1].request).toMatchObject({ mode: 'OFFLINE', rows: [{ trace_id: 'OFF-1' }] })
  expect(jobs[1]).not.toHaveProperty('approvalId')
  expect(requests.some(item => item.url.endsWith('/resume'))).toBe(false)
  assertClean()
})
