const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { fillCodeInput, readCodeInput } = require('./support/codeInput.cjs')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

test('从目录按 ID 载入规则用例，编辑复杂输入并切换到其他用例或独立样例', async ({ page }) => {
  const apiData = createOperationsApiData()
  const cases = [
    { id: '71', status: 1, definitionId: '101', scenarioName: '基础场景', requestJson: '{"params":{"age":24}}',
      expectationJson: '{"version":1,"mode":"NONE","checks":[]}', responseJson: '{}' },
    { id: '9007199254740993', status: 1, definitionId: '101', scenarioName: '大额申请', revisionId: '41',
      requestJson: '{"params":{"age":18,"amounts":[9007199254740993]}}',
      expectationJson: '{"version":1,"mode":"SNAPSHOT"}', responseJson: '{"success":true,"result":{"score":88}}' },
  ]
  const records = cases.map(row => ({ type: 'RULE', source: 'CASE', ownerId: row.definitionId, id: row.id,
    name: row.scenarioName, resourceName: '年龄判断规则', scope: 'PROJECT', projectId: 1, code: 'age_rule' }))
  apiData.set('/api/rule/test-data/cases', { total: records.length, records })
  apiData.set('/api/rule/definition/101', apiData.get('/api/rule/definition/project-list/1').records[0])
  apiData.set('/api/rule/definition/101/api-scenarios', cases)
  const execute = apiData.get('POST /api/rule/test-runs/execute')
  const submitted = []
  apiData.set('POST /api/rule/test-runs/execute', context => {
    submitted.push(context.request.postData())
    return execute(context)
  })
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/test')
  await page.getByRole('tab', { name: '测试用例', exact: true }).click()
  await page.getByRole('row').filter({ hasText: '大额申请' }).getByRole('button', { name: '载入测试' }).click()
  await expect(page.getByRole('tab', { name: '单笔测试' })).toHaveAttribute('aria-selected', 'true')
  const selector = page.getByRole('combobox', { name: '固定用例', exact: true })
  await expect(selector).toBeEnabled()
  await expect(page.getByTestId('expectation-snapshot').locator('.view-lines')).toContainText('88')
  await expect.poll(() => readCodeInput(page, 'amounts JSON')).toBe('[9007199254740993]')
  await fillCodeInput(page, page, 'amounts JSON', '[0,9007199254740995]')
  await page.getByRole('button', { name: '格式化amounts JSON', exact: true }).click()
  await expect.poll(() => readCodeInput(page, 'amounts JSON')).toContain('9007199254740995')
  await page.getByText('JSON 编辑', { exact: true }).click()
  await expect.poll(() => readCodeInput(page, '单笔输入 JSON')).toContain('9007199254740995')
  const run = page.getByRole('button', { name: '执行测试', exact: true })
  await run.click()
  await expect(page.getByText('执行成功', { exact: true })).toBeVisible()
  expect(submitted[0]).toContain('"amounts":[0,9007199254740995]')
  expect(JSON.parse(submitted[0])).toMatchObject({ scenarioId: cases[1].id, expectedResponseJson: cases[1].responseJson,
    request: { mode: 'OFFLINE', executionSource: { sourceType: 'REVISION', sourceId: '41' } } })
  await selector.click()
  await page.getByRole('option', { name: '基础场景', exact: true }).click()
  await expect.poll(() => readCodeInput(page, '单笔输入 JSON')).toContain('"age": 24')
  await expect(page.getByTestId('expectation-snapshot')).toHaveCount(0)
  await run.click()
  await expect(page.getByText('执行成功', { exact: true })).toBeVisible()
  expect(String(JSON.parse(submitted[1]).scenarioId)).toBe('71')
  await page.getByRole('button', { name: '载入样例', exact: true }).click()
  await run.click()
  await expect.poll(() => submitted.length).toBe(3)
  expect(JSON.parse(submitted[2])).not.toHaveProperty('scenarioId')
  harness.assertClean()
})
