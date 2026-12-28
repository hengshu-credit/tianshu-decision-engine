const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { fillCodeInput, readCodeInput } = require('./support/codeInput.cjs')

const owner = { ownerId: '9007199254740993', type: 'VARIABLE', resourceName: '月收入', code: 'Income',
  projectId: 1, scope: 'PROJECT', projectName: 'E2E 项目', varSource: 'INPUT', builtIn: false }
const button = (scope, name) => scope.getByRole('button', { name, exact: true })

test('用例目录按所属资源和用例 ID 编辑、复制和删除，格式化保留原始精度', async ({ page }) => {
  const apiData = createOperationsApiData()
  const records = []
  const entries = new Map()
  const path = '/api/rule/test-data/VARIABLE/' + owner.ownerId + '/cases'
  const id = '9007199254740995'
  const root = { ownerId: '9007199254740997', resourceName: '授信', code: 'Limit', projectId: 1, scope: 'PROJECT' }
  apiData.set('/api/rule/test-data/cases', () => ({ total: records.length, records }))
  apiData.set('/api/rule/test-data/VARIABLE/catalog', { total: 1, records: [owner] })
  apiData.set('/api/rule/test-data/RULE/catalog', ({ url }) => {
    expect(url.searchParams.get('projectId')).toBe('1')
    expect(url.searchParams.get('scope')).toBe('PROJECT')
    return { total: 1, records: [root] }
  })
  apiData.set('POST ' + path, ({ request }) => {
    const body = request.postDataJSON()
    const next = records.length ? '7' : id
    expect(body.versionToken).toBeUndefined()
    expect(body.contextDefinitionId).toBe(root.ownerId)
    records.push({ ...owner, source: 'CASE', id: next, name: body.name, caseCode: body.code })
    entries.set(next, { ...body, versionToken: 'first', contextRuleName: root.resourceName, contextRuleCode: root.code })
    return { id: next }
  })
  apiData.set(path + '/' + id, () => entries.get(id))
  apiData.set('PUT ' + path + '/' + id, ({ request }) => {
    const body = request.postDataJSON()
    expect(body.versionToken).toBe('first')
    entries.set(id, { ...body, versionToken: 'next' })
    return null
  })
  apiData.set(path + '/7', () => entries.get('7'))
  apiData.set('DELETE ' + path + '/7', ({ url }) => {
    expect(url.searchParams.get('versionToken')).toBe('first')
    entries.delete('7')
    records.pop()
    return null
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/#/test')
  await page.getByRole('tab', { name: '测试用例', exact: true }).click()
  await button(page, '新增用例').click()
  const create = page.getByRole('dialog', { name: '新增测试用例' })
  await create.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '用例类型' }) }).click()
  await page.getByRole('option', { name: '变量', exact: true }).click()
  await create.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '所属变量' }) }).click()
  await page.getByRole('option', { name: /月收入.*Income/ }).click()
  await create.getByLabel('用例名称', { exact: true }).fill('收入下限')
  await create.getByLabel('用例编码', { exact: true }).fill('limit_1')
  await create.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '统计上下文规则' }) }).click()
  await page.getByRole('option', { name: /授信.*Limit/ }).click()
  await fillCodeInput(page, create, '用例输入 JSON', '{"Income":9007199254740993,"rate":0.1234567890123456789}')
  await button(create, '格式化用例输入 JSON').click()
  await expect.poll(() => readCodeInput(create, '用例输入 JSON')).toContain('\n  "Income": 9007199254740993')
  await fillCodeInput(page, create, '预期断言 JSON', '[{"path":["output"],"op":"between","value":[100,1]}]')
  await expect(button(create, '保存用例')).toBeDisabled()
  await expect(create.getByRole('alert')).toContainText('下界不能大于上界')
  await fillCodeInput(page, create, '预期断言 JSON', '[{"path":["output"],"op":"eq","value":100}]')
  await button(create, '保存用例').click()
  const first = page.getByRole('row').filter({ hasText: 'limit_1' })
  await button(first, '编辑').click()
  const edit = page.getByRole('dialog', { name: '编辑测试用例' })
  await expect(edit).toContainText('授信 (Limit)')
  await expect(edit).toContainText(owner.ownerId)
  await expect(edit.getByRole('combobox', { name: '所属变量' })).toHaveCount(0)
  await page.setViewportSize({ width: 650, height: 780 })
  await expect.poll(() => edit.locator('.case-editors').evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
  await fillCodeInput(page, edit, '预期断言 JSON', '[{"path":["output"],"op":"eq","value":101}]')
  await button(edit, '保存用例').click()
  await expect(edit).toBeHidden()
  expect(entries.get(id).paramsJson).toContain('0.1234567890123456789')
  expect(JSON.parse(entries.get(id).expectedJson)[0].value).toBe(101)
  await button(first, '复制').click()
  await expect(create.getByLabel('用例编码', { exact: true })).toHaveValue('')
  await create.getByLabel('用例编码', { exact: true }).fill('limit_2')
  await button(create, '保存用例').click()
  const copied = page.getByRole('row').filter({ hasText: 'limit_2' })
  await button(copied, '删除').click()
  await button(page.locator('.el-message-box'), '确定').click()
  await expect(copied).toHaveCount(0)
  expect([...entries.keys()]).toEqual([id])
  await expect(first).toBeVisible()
  assertClean()
})

test('规则目录直接编辑点击的场景，刷新列表后不会再次弹出', async ({ page }) => {
  const apiData = createOperationsApiData()
  const scenes = ['71', '9007199254740993'].map((id, index) => ({
    id, definitionId: 101, scenarioName: '申请场景' + index, status: 1, ruleVersion: 3,
    requestJson: '{"params":{"age":' + (20 + index) + '}}', responseJson: '{"result":true}',
  }))
  apiData.set('/api/rule/test-data/cases', { total: scenes.length, records: scenes.map(item => ({
    type: 'RULE', source: 'CASE', ownerId: item.definitionId, id: item.id, name: item.scenarioName,
    resourceName: '准入', scope: 'PROJECT', projectId: 1, code: 'Entry',
  })) })
  const path = '/api/rule/definition/101/api-scenarios'
  apiData.set(path, scenes)
  let saved
  apiData.set('PUT ' + path + '/' + scenes[1].id, ({ request }) => {
    saved = request.postDataJSON()
    Object.assign(scenes[1], saved)
    return scenes[1]
  })
  const { assertClean } = await installDistRoutes(page, { apiData })
  await page.goto('http://tianshu.local/#/test')
  await page.getByRole('tab', { name: '测试用例', exact: true }).click()
  await button(page.getByRole('row').filter({ hasText: '申请场景1' }), '编辑').click()
  const edit = page.getByRole('dialog', { name: '编辑 API 测试用例' })
  await expect(edit.getByPlaceholder('例如：风险拒绝')).toHaveValue('申请场景1')
  await edit.getByText('JSON 模式', { exact: true }).click()
  await expect.poll(() => readCodeInput(edit, '请求报文')).toBe(scenes[1].requestJson)
  await fillCodeInput(page, edit, '响应报文', '{"result":false}')
  await button(edit, '保存场景').click()
  await expect(edit).toBeHidden()
  await expect(page.locator('.api-scenario-panel .el-table__body tr')).toHaveCount(2)
  expect(saved.responseJson).toEqual('{"result":false}')
  expect(scenes[0].responseJson).toEqual('{"result":true}')
  await expect(edit).toBeHidden()
  assertClean()
})
