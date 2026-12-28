const { expect, test } = require('@playwright/test')
const path = require('node:path')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')

async function openDetailPage(page, path, apiData = createDetailApiData()) {
  const pageErrors = []
  const consoleErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  page.on('console', message => {
    if (message.type() === 'error') consoleErrors.push(message.text())
  })
  await page.setViewportSize({ width: 1440, height: 900 })
  const { assertClean } = await installDistRoutes(page, {
    apiData
  })
  await page.goto(`http://tianshu.local/index.html#${path}`)
  await expect(page.getByRole('main')).toBeVisible()
  return { pageErrors, consoleErrors, assertClean }
}

function createEditableDetailApiData() {
  const apiData = createDetailApiData()
  const revisions = apiData.get('/api/rule/definition/101/revisions')
  const draft = { ...revisions[0], id: 42, revisionNo: 8, state: 'DRAFT', baseRevisionId: 41 }
  apiData.set('/api/rule/definition/101/revisions', [draft, ...revisions])
  apiData.set('/api/rule/definition/101/revisions/42', draft)
  return apiData
}

function addDetailHistory(data, type, id, snapshot) {
  const versionId = '9007199254740997'
  data.set('/api/rule/resource-versions/' + type + '/' + id, {
    versions: [{ versionId, version: 1, revision: 2, status: 'ACTIVE' }],
    history: [
      { resourceId: id, id: versionId, versionNo: 1, revisionNo: 2, snapshotJson: JSON.stringify(snapshot) },
      { resourceId: id, id: '9007199254740996', versionNo: 1, revisionNo: 1, snapshotJson: JSON.stringify({ ...snapshot, description: '覆盖前的内容' }) },
    ],
    drafts: [{ id: 17, resourceId: id, status: 'PENDING', submittedSnapshotJson: JSON.stringify({ ...snapshot, description: '等待审批的修改' }) }],
  })
}

async function chooseDetailVersion(page, label) {
  await page.getByTestId('detail-version-control').locator('.el-select').click()
  await page.getByRole('option', { name: label }).filter({ visible: true }).click()
}

for (const [type, url, previous, original, text] of [
  ['MODEL', '/model/41', /^版本 · 1 · 修订 2/, /当前工作区/, '历史模型文件.pmml'],
  ['RULE', '/rule/101', /^生产 · 2/, /^草稿 · 8/, 'version-81'],
  ['EXPERIMENT', '/experiment/detail/61', /^版本 · 1 · 修订 2/, /当前工作区/, '历史实验名称'],
]) test(type + ' 详情切换后使用原页面编辑，保留工作区且放弃版本修改须确认', async ({ page }) => {
  test.setTimeout(60000)
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const data = createEditableDetailApiData()
  addDetailHistory(data, 'MODEL', 41, {
    ...data.get('/api/rule/model/41'), modelName: '旧评分模型', modelFileName: '历史模型文件.pmml',
    inputFields: [{ fieldName: 'original_input', fieldType: 'INTEGER', sourceOperand: JSON.stringify({ kind: 'LITERAL', value: 17, valueType: 'NUMBER' }) }],
    outputFields: [{ fieldName: 'original_score', fieldType: 'NUMBER', recordResult: false }],
  })
  addDetailHistory(data, 'EXPERIMENT', 61, {
    ...data.get('/api/rule/experiment/61'), experimentName: '历史实验名称',
    groups: [{ groupCode: 'old', groupName: '早期冠军组', groupType: 'CHAMPION', trafficRatio: 100, ruleId: 101, ruleCode: 'old_rule' }],
  })
  Object.assign(data.get('/api/rule/definition/101/versions/81'), { revisionId: 41,
    openApiConfigJson: JSON.stringify({ enabled: true, idempotency: { enabled: false, ttlSeconds: 3560 },
      requestMappings: [{ targetVarId: '1', targetRefType: 'VARIABLE', sourcePath: '$.original_age' }] }),
  })
  data.set('/api/rule/definition/101/revisions/41/fields', {
    definitionId: '101', revisionId: '41', readOnly: true, source: 'FROZEN_ARTIFACT', status: 'AVAILABLE',
    inputFields: [{ varId: '1', refType: 'VARIABLE', fieldLabel: '原始年龄', scriptName: 'original_age', fieldType: 'INTEGER' }],
    outputFields: [], diagnostics: [],
  })
  const { assertClean, requests } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData: data })
  await page.goto(origin + '/index.html#' + url)
  const header = page.locator('.uiue-detail-header')
  const button = name => page.getByRole('button', { name, exact: true })
  const field = type === 'MODEL' ? page.getByRole('switch', { name: '记录模型输出结果' })
    : type === 'RULE' ? page.locator('.execution-policy-panel [role="switch"]').first()
      : page.getByPlaceholder('冠军挑战实验')
  if (type === 'MODEL') {
    await page.getByRole('tab', { name: /输出字段/ }).click()
    await page.getByRole('row').filter({ hasText: 'riskScore' }).getByRole('button', { name: '编辑' }).click()
  } else if (type === 'RULE') await page.getByRole('tab', { name: /执行配置/ }).click()
  if (type === 'EXPERIMENT') {
    await expect(field).toHaveValue('风险策略实验')
    await expect(header.locator('[data-action]')).toHaveText(['检查', '编译', '保存', '发布', '测试'])
    await field.fill('未保存实验名称')
  } else {
    await expect(field).not.toBeChecked()
    await field.locator('..').click()
    await expect(field).toBeChecked()
  }
  const assertKept = async () => {
    if (type === 'EXPERIMENT') await expect(field).toHaveValue('未保存实验名称')
    else {
      await expect(field).toBeChecked()
      await expect(field).toHaveAttribute('aria-checked', 'true')
      await expect(field.locator('..')).toHaveClass(/is-checked/)
    }
    await expect(header.getByTestId('detail-version-control').locator('.el-select')).toContainText(original)
  }
  await chooseDetailVersion(page, previous)
  await button('继续编辑').click()
  await assertKept()
  await chooseDetailVersion(page, previous)
  await button('切换查看').click()
  await expect(header).not.toContainText('只读')
  await expect(page.locator('main .version-snapshot-panel, main .version-preview-summary')).toHaveCount(0)
  await expect(page.getByText('业务内容预览', { exact: true })).toHaveCount(0)
  await expect(header.getByRole('button', { name: '版本', exact: true })).toHaveCount(0)
  if (type !== 'RULE') await expect(header.getByRole('button', { name: '保存', exact: true })).toBeEnabled()
  const tab = name => page.getByRole('tab', { name })
  if (type === 'MODEL') {
    await expect(page.locator('main .el-descriptions')).toContainText(text)
    await expect(tab(/输出字段/)).toHaveAttribute('aria-selected', 'true')
    await expect(page.getByRole('row').filter({ hasText: 'original_score' })).toBeVisible()
    await expect(field).not.toBeVisible()
    await page.getByRole('row').filter({ hasText: 'original_score' }).getByRole('button', { name: '编辑' }).click()
    await expect(field).toBeEnabled()
    await field.locator('..').click()
    await expect(field).toBeChecked()
    await button('取消').click()
    await tab(/输入字段/).click()
    await expect(page.getByRole('row').filter({ hasText: 'original_input' })).toContainText('17')
    await tab(/输出字段/).click()
  } else if (type === 'EXPERIMENT') {
    await expect(field).toHaveValue(text)
    await expect(field).toBeEditable()
    await expect(page.locator('.group-action-form .el-input__inner').first()).toBeEditable()
    await expect(page.locator('.ratio-config-panel')).toContainText('早期冠军组')
    await expect(button('添加挑战组')).toBeEnabled()
    await expect(page.locator('.group-action-form .btn-delete')).toBeEnabled()
    await field.fill('新版调整中')
    await chooseDetailVersion(page, original)
    await button('继续编辑').click()
    await expect(field).toHaveValue('新版调整中')
    await chooseDetailVersion(page, original)
    await button('放弃并切换').click()
    await assertKept()
    await chooseDetailVersion(page, previous)
    await button('切换查看').click()
    await expect(field).toHaveValue(text)
    await expect(tab(/空跑测试/)).toBeVisible()
  } else {
    await expect(tab(/执行配置/)).toHaveAttribute('aria-selected', 'true')
    await expect(field).toBeEnabled()
    await expect(field).not.toBeChecked()
    await expect(page.locator('.execution-policy-panel .el-input-number input')).toHaveValue('3560')
    await tab(/输入字段/).click()
    await expect(page.getByTestId('revision-fields-table')).toContainText('原始年龄')
    await expect(button('在设计器中编辑')).toBeEnabled()
    await tab(/开放接口/).click()
    await expect(page.locator('.open-api-actions [role="switch"]')).toHaveAttribute('aria-checked', 'true')
    await expect(page.locator('.open-api-actions [role="switch"]')).toBeEnabled()
    await tab(/API 测试用例/).click()
    await expect(button('新增场景')).toBeEnabled()
    await expect(page.locator('.api-scenario-panel')).toContainText('成年申请')
    await tab(/生命周期/).click()
    await expect(page.locator('.version-script')).toContainText(text)
    await expect(page.getByTestId('view-design')).toBeVisible()
    await expect(header.getByRole('button', { name: '编辑设计', exact: true })).toBeEnabled()
    await expect(page.getByTestId('offline')).toHaveCount(0)
    await expect(page.getByTestId('edit-design')).toHaveCount(0)
  }
  if (type !== 'RULE') {
    const description = type === 'MODEL' ? page.locator('main .el-card') : page.locator('.base-form textarea')
    const expectDescription = value => type === 'MODEL' ? expect(description).toContainText(value) : expect(description).toHaveValue(value)
    await chooseDetailVersion(page, /版本 · 1 · 修订 1/)
    await expectDescription('覆盖前的内容')
    await chooseDetailVersion(page, /审批中 #17/)
    await expectDescription('等待审批的修改')
  } else {
    await chooseDetailVersion(page, /^已发布 · 7/)
    await expect(page.locator('.version-script')).toContainText('revision-41')
    await tab(/执行配置/).click()
  }
  await chooseDetailVersion(page, original)
  await assertKept()
  await expect(field).toBeEnabled()
  await expect(page.locator('main .version-snapshot-panel')).toHaveCount(0)
  expect(requests.filter(req => req.method === 'POST' && /drafts|submit|compile/.test(req.url))).toEqual([])
  assertClean()
})

test('模型工作区发布保留本地修改，草稿已变化时须刷新核对后再送审', async ({ page }) => {
  const data = createDetailApiData()
  const model = data.get('/api/rule/model/41')
  const draft = { id: 82, action: 'UPDATE', status: 'EDITING', resourceId: 41,
    draftSnapshotJson: JSON.stringify(model), snapshotDigest: 'before' }
  const submitted = []
  data.set('/api/rule/governance/workspaces/MODEL/41', () => draft)
  data.set('POST /api/rule/governance/requests/82/submit', ({ request }) => {
    submitted.push(request.postDataJSON())
    return { ...draft, status: 'PENDING' }
  })
  const { assertClean } = await openDetailPage(page, '/model/41', data)
  await page.getByRole('tab', { name: /输出字段/ }).click()
  const row = page.getByRole('row').filter({ hasText: 'riskScore' })
  const publish = page.locator('.model-detail-header').getByRole('button', { name: '发布', exact: true })
  await row.getByRole('button', { name: '编辑' }).click()
  await row.getByRole('switch').locator('..').click()
  await publish.click()
  await expect(page.getByText('请先保存当前版本的修改再发布')).toBeVisible()
  await expect(row.getByRole('switch')).toBeChecked()
  await row.getByRole('button', { name: '取消' }).click()
  draft.snapshotDigest = 'other'
  draft.draftSnapshotJson = JSON.stringify({ ...model, outputFields: [{ ...model.outputFields[0], recordResult: true }] })
  await publish.click()
  await expect(page.getByText('模型工作区草稿已变化，请刷新并核对后重新发布')).toBeVisible()
  await expect(row).toContainText('未开启')
  expect(submitted).toEqual([])
  await page.getByRole('tabpanel', { name: /输出字段/ }).getByRole('button', { name: '刷新' }).click()
  await expect(row).toContainText('已开启')
  await publish.click()
  await expect(page.getByText('模型已提交发布审批')).toBeVisible()
  expect(submitted).toEqual([{ comment: '提交模型发布审批', expectedSnapshotDigest: 'other' }])
  assertClean()
})

test('模型外数版本请求未完成时更换来源，迟到响应不会覆盖新来源或阻止保存', async ({ page }) => {
  const data = createDetailApiData()
  const variables = data.get('/api/rule/variable/project/1')
  Object.assign(variables[0], { varSource: 'API', sourceConfig: '{"apiConfigId":21}' })
  variables.push({ ...variables[0], id: 3, varLabel: '年龄复核', varCode: 'verifiedAge', scriptName: 'verifiedAge', sourceConfig: '{"apiConfigId":22}' })
  const version = { versionOwnerId: '21', versionId: '81', versionSource: 'BUSINESS_VERSION', displayVersion: 2, version: 4 }
  data.set('/api/rule/datasource/picker-versions/21', [version])
  let finish
  const pending = new Promise(resolve => { finish = resolve })
  data.set('/api/rule/datasource/picker-version/81', () => pending)
  let saved
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    saved = JSON.parse(request.postDataJSON().snapshotJson)
    return { id: 87 }
  })
  const { assertClean } = await openDetailPage(page, '/model/41', data)
  const row = page.getByRole('row').filter({ hasText: 'age' })
  await row.getByRole('button', { name: '编辑' }).click()
  await row.locator('.fp-version-select .el-select__wrapper').click()
  const started = page.waitForRequest('**/datasource/picker-version/81?*')
  const answered = page.waitForResponse('**/datasource/picker-version/81?*')
  await page.getByRole('option', { name: 'v2', exact: true }).click()
  await started
  await row.getByRole('button', { name: '保存' }).click()
  await expect(page.getByText('请等待外数接口版本加载完成')).toBeVisible()
  await row.getByPlaceholder('选择阈值、路径、字段或方法').click()
  await page.locator('.fp-panel:visible').getByRole('gridcell', { name: 'verifiedAge', exact: true }).dblclick()
  await expect(row.getByPlaceholder('选择阈值、路径、字段或方法')).toHaveValue(/verifiedAge/)
  finish({ ...version, refId: '21', refType: 'EXTERNAL_API' })
  await answered
  await row.getByRole('button', { name: '保存' }).click()
  await expect.poll(() => saved?.inputFields[0].varId).toBe(3)
  expect(JSON.parse(saved.inputFields[0].sourceOperand)).not.toHaveProperty('externalApiVersion')
  assertClean()
})

test('历史模型字段只写入所选快照派生的草稿，保留工作区草稿及关联主键', async ({ page }) => {
  const data = createDetailApiData()
  const model = data.get('/api/rule/model/41')
  data.set('/api/rule/governance/workspaces/MODEL/41', { id: 82, action: 'UPDATE', status: 'EDITING',
    resourceId: 41, draftSnapshotJson: JSON.stringify(model), snapshotDigest: 'workspace' })
  addDetailHistory(data, 'MODEL', 41, { ...model, modelName: '指定版本',
    outputFields: [{ ...model.outputFields[0], fieldName: 'original_score', varId: '9007199254740993' }] })
  const writes = []
  const save = ({ request }) => {
    const body = request.postDataJSON()
    writes.push(body)
    return { id: '93', resourceId: 41, sourceVersionId: '9007199254740997', action: 'RESTORE', status: 'EDITING', snapshotDigest: 'draft-' + writes.length,
      draftSnapshotJson: body.snapshotJson }
  }
  data.set('POST /api/rule/resource-versions/MODEL/41/drafts', save)
  data.set('PUT /api/rule/governance/requests/93/draft', save)
  const { assertClean } = await openDetailPage(page, '/model/41', data)
  await chooseDetailVersion(page, /版本 · 1 · 修订 2/)
  await page.getByRole('tab', { name: /输出字段/ }).click()
  const row = page.getByRole('row').filter({ hasText: 'original_score' })
  for (const enabled of [true, false]) {
    await row.getByRole('button', { name: '编辑' }).click()
    await row.getByRole('switch').locator('..').click()
    await row.getByRole('button', { name: '保存' }).click()
    await page.locator('[data-action="confirm-save"]').click()
    await expect(row).toContainText(enabled ? '已开启' : '未开启')
    await expect(page.getByTestId('detail-version-control')).toContainText('草稿 #93')
    expect(JSON.parse(writes.at(-1).snapshotJson).outputFields[0]).toMatchObject({
      fieldName: 'original_score', varId: '9007199254740993', recordResult: enabled,
    })
  }
  expect(writes).toHaveLength(2)
  expect(writes[0]).toMatchObject({ sourceVersionId: '9007199254740997', publishMode: 'NEW' })
  expect(writes[1].expectedSnapshotDigest).toBe('draft-1')
  await chooseDetailVersion(page, /工作区草稿 #82/)
  await expect(page.getByRole('row').filter({ hasText: 'riskScore' })).toBeVisible()
  await expect(row).toHaveCount(0)
  assertClean()
})

test('规则详情保存发布版执行配置时按快照新建草稿，继续修改时只更新所选修订', async ({ page }) => {
  const data = createEditableDetailApiData()
  const api = '/api/rule/definition'
  const snapshot = data.get(api + '/101/versions/81')
  const saves = []
  const save = ({ request }) => {
    const body = request.postDataJSON()
    saves.push(body)
    return { compileSuccess: true, revision: { id: '9007199254740997', definitionId: 101, state: 'DRAFT',
      revisionNo: 9, lockVersion: saves.length, modelJson: snapshot.modelJson, openApiConfigJson: body.openApiConfigJson } }
  }
  data.set('POST ' + api + '/101/revisions/draft/from-source', save)
  data.set('POST ' + api + '/save', save)
  const { assertClean } = await openDetailPage(page, '/rule/101', data)
  await chooseDetailVersion(page, /^生产 · 2/)
  await page.getByRole('tab', { name: /执行配置/ }).click()
  const ttl = page.locator('.execution-policy-panel .el-input-number input')
  for (const value of ['601', '602']) {
    await ttl.fill(value)
    await ttl.press('Tab')
    await page.getByRole('button', { name: '保存执行配置', exact: true }).click()
    await page.locator('[data-action="confirm-save"]').click()
    await expect.poll(() => saves.length).toBe(Number(value) - 600)
    await expect(page.getByTestId('detail-version-control')).toContainText('草稿 · 9')
    expect(JSON.parse(saves.at(-1).openApiConfigJson).idempotency.ttlSeconds).toBe(Number(value))
  }
  expect(saves[0]).toMatchObject({ sourceType: 'VERSION', sourceId: 81, updateOpenApiConfig: true })
  expect(saves[1]).toMatchObject({ definitionId: 101, revisionId: '9007199254740997', lockVersion: 1, modelJson: snapshot.modelJson })
  await chooseDetailVersion(page, /^草稿 · 8/)
  await expect(ttl).toHaveValue('86400')
  assertClean()
})

test('分流实验可覆盖本人已有草稿并另存，保留来源摘要且排除他人及冻结的草稿', async ({ page }) => {
  const data = createDetailApiData()
  const current = data.get('/api/rule/experiment/61')
  addDetailHistory(data, 'EXPERIMENT', 61, { ...current, experimentName: '源版本' })
  const base = '/api/rule/resource-versions/EXPERIMENT/61'
  const catalog = data.get(base)
  const owned = { id: '9007199254740999', resourceId: 61, action: 'UPDATE', status: 'EDITING', applicant: 'owner',
    draftSnapshotJson: JSON.stringify(current), snapshotDigest: 'original' }
  catalog.actor = 'owner'
  catalog.drafts.push(owned, { ...owned, id: 32, applicant: 'another' }, { ...owned, id: 33, status: 'PENDING' })
  const saves = []
  data.set('POST ' + base + '/drafts', ({ request }) => {
    const body = request.postDataJSON()
    saves.push(body)
    return { ...owned, id: body.targetDraftId || '101', sourceVersionId: '9007199254740997',
      snapshotDigest: 'changed-' + saves.length, draftSnapshotJson: body.snapshotJson }
  })
  const { assertClean } = await openDetailPage(page, '/experiment/detail/61', data)
  await chooseDetailVersion(page, /版本 · 1 · 修订 2/)
  const name = page.getByPlaceholder('冠军挑战实验')
  const save = page.locator('.detail-actions').getByRole('button', { name: '保存', exact: true })
  await name.fill('覆盖前')
  await save.click()
  await page.getByText('覆盖已有草稿', { exact: true }).click()
  await page.getByRole('dialog', { name: '保存草稿' }).locator('.el-select').click()
  await expect(page.getByRole('option').filter({ visible: true })).toHaveCount(1)
  await page.getByRole('option', { name: '草稿 #' + owned.id }).filter({ visible: true }).click()
  await page.locator('[data-action="confirm-save"]').click()
  await expect(page.getByTestId('detail-version-control')).toContainText('草稿 #' + owned.id)
  expect(saves[0]).toMatchObject({ targetDraftId: owned.id, expectedSnapshotDigest: 'original', sourceVersionId: '9007199254740997' })
  await name.fill('独立草稿')
  await save.click()
  await page.getByText('另存为新草稿', { exact: true }).click()
  await page.locator('[data-action="confirm-save"]').click()
  await expect(page.getByTestId('detail-version-control')).toContainText('草稿 #101')
  expect(saves[1]).toMatchObject({ sourceDraftId: owned.id, sourceDraftDigest: 'changed-1' })
  expect(saves[1]).not.toHaveProperty('targetDraftId')
  expect(JSON.parse(saves[1].snapshotJson).experimentName).toBe('独立草稿')
  assertClean()
})

test('从生产版本进入规则设计页使用所选设计内容且允许继续编辑', async ({ page }) => {
  const { assertClean } = await openDetailPage(page, '/rule/101', createEditableDetailApiData())
  await chooseDetailVersion(page, /^生产 · 2/)
  await page.getByRole('button', { name: '编辑设计', exact: true }).click()
  await expect(page).toHaveURL(/sourceType=VERSION.*sourceId=81/)
  const script = page.getByRole('textbox', { name: /Editor content/ })
  await expect(script).toHaveValue("result = 'version-81'")
  await script.focus()
  await page.keyboard.press('Control+End')
  await page.keyboard.insertText(' + 1')
  await expect(script).toHaveValue("result = 'version-81' + 1")
  await expect(page.locator('.rule-designer-actions [data-action="save"]')).toBeEnabled()
  assertClean()
})

test('分流实验编辑历史版本只保存到对应的独立草稿，发布绑定最近一次保存摘要', async ({ page }) => {
  const data = createDetailApiData()
  const original = data.get('/api/rule/experiment/61')
  addDetailHistory(data, 'EXPERIMENT', 61, { ...original, experimentName: '一版' })
  const writes = []
  const draft = { id: '9007199254740999', resourceId: 61, sourceVersionId: '9007199254740997', action: 'RESTORE', status: 'EDITING' }
  const save = ({ request }) => {
    const body = request.postDataJSON()
    writes.push(body)
    return { ...draft, snapshotDigest: 'saved-' + writes.length, draftSnapshotJson: body.snapshotJson }
  }
  data.set('POST /api/rule/resource-versions/EXPERIMENT/61/drafts', save)
  const path = '/api/rule/governance/requests/' + draft.id
  data.set('PUT ' + path + '/draft', save)
  data.set('POST ' + path + '/preflight', { valid: true })
  data.set('POST ' + path + '/submit', ({ request }) => {
    writes.push(request.postDataJSON())
    return { ...draft, status: 'PENDING' }
  })
  const { assertClean } = await openDetailPage(page, '/experiment/detail/61', data)
  const name = page.getByPlaceholder('冠军挑战实验')
  const action = label => page.locator('.detail-actions').getByRole('button', { name: label, exact: true })
  await expect(action('保存')).toBeEnabled()
  await name.fill('未保存的工作区')
  await chooseDetailVersion(page, /版本 · 1 · 修订 2/)
  await page.getByRole('button', { name: '切换查看' }).click()
  await expect(name).toHaveValue('一版')
  await name.fill('修改后')
  await action('保存').click()
  await page.locator('[data-action="confirm-save"]').click()
  await expect(page.getByTestId('detail-version-control')).toContainText('草稿 #' + draft.id)
  expect(writes[0]).toMatchObject({ publishMode: 'NEW', sourceVersionId: '9007199254740997' })
  expect(JSON.parse(writes[0].snapshotJson)).toMatchObject({ id: 61, experimentName: '修改后' })
  await name.fill('再次修改')
  await action('保存').click()
  await page.locator('[data-action="confirm-save"]').click()
  await expect.poll(() => writes.length).toBe(2)
  expect(writes[1].expectedSnapshotDigest).toBe('saved-1')
  await action('发布').click()
  const latest = page.getByRole('checkbox', { name: '设为最新版' })
  await expect(latest).toBeChecked()
  await page.getByText('设为最新版', { exact: true }).click()
  await expect(latest).not.toBeChecked()
  await page.getByText('覆盖已有版本', { exact: true }).click()
  await expect(latest).toHaveCount(0)
  await expect(page.locator('[data-action="confirm-publish"]')).toBeDisabled()
  await page.getByRole('dialog', { name: '发布实验' }).locator('.el-select').click()
  await page.getByRole('option', { name: '版本 v1' }).click()
  await page.locator('[data-action="confirm-publish"]').click()
  await expect(name).toHaveValue('未保存的工作区')
  expect(writes[2]).toMatchObject({ publishMode: 'OVERWRITE', targetVersionId: '9007199254740997', expectedTargetSnapshotId: '9007199254740997' })
  expect(writes[2].expectedSnapshotDigest).toBe('saved-2')
  assertClean()
})

test('未发布实验按页面内容离线试算，不保存、不申请生产调用', async ({ page }) => {
  const apiData = createDetailApiData()
  const current = apiData.get('/api/rule/experiment/61')
  const draft = { id: 93, status: 'EDITING', action: 'CREATE', resourceId: 61, draftSnapshotJson: JSON.stringify(current) }
  apiData.set('/api/rule/governance/workspaces/EXPERIMENT/61', draft)
  const identity = { sourceType: 'PREVIEW', modelDigest: 'current-groups' }
  let preview, input
  apiData.set('POST /api/rule/test-runs/experiment-preview/schema', ({ request }) => {
    preview = request.postDataJSON()
    return { executionIdentity: identity, inputs: [{ scriptName: '__route_random', label: '分流随机值', valueType: 'DECIMAL' }] }
  })
  apiData.set('POST /api/rule/test-runs/experiment-preview/execute', ({ request }) => {
    input = request.postDataJSON()
    return { groupCode: 'challenger', groupName: '挑战组', ruleVersion: 3,
      results: [{ success: true, executionIdentity: identity, result: { decision: 'PASS' } }] }
  })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean, requests } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData })
  await page.goto(origin + '/index.html#/experiment/detail/61')
  const actions = page.getByRole('region', { name: '分流实验操作' })
  const run = actions.getByRole('button', { name: '测试', exact: true })
  await expect(run).toBeEnabled()
  await page.getByPlaceholder('冠军挑战实验').fill('未保存的新实验')
  await run.click()
  const dialog = page.getByRole('dialog', { name: '分流实验离线测试' })
  const random = dialog.getByRole('textbox', { name: '__route_random 样例值' })
  await expect(random).toHaveValue('0')
  await random.fill('82.5')
  await dialog.getByRole('button', { name: '执行测试', exact: true }).click()
  await expect(dialog).toContainText('命中分组 挑战组')
  await expect(dialog).toContainText('PASS')
  expect(preview.experimentName).toBe('未保存的新实验')
  expect(input).toMatchObject({ experiment: preview, modelDigest: 'current-groups', params: {
    __route_random: 82.5, trace_id: expect.any(String), create_time: expect.any(String),
  } })
  await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()
  await expect(page.getByPlaceholder('冠军挑战实验')).toHaveValue('未保存的新实验')
  expect(requests.filter(req => req.method === 'POST').map(req => new URL(req.url).pathname)).toEqual([
    '/api/rule/test-runs/experiment-preview/schema', '/api/rule/test-runs/experiment-preview/execute',
  ])
  assertClean()
})

test('分流实验详情检查、编译、保存、提交审批，指定版本进入离线测试', async ({ page }) => {
  const data = createDetailApiData()
  const current = data.get('/api/rule/experiment/61')
  addDetailHistory(data, 'EXPERIMENT', 61, { ...current, experimentName: '历史实验' })
  let compiled, draft, submission
  data.set('POST /api/rule/experiment/compile', ({ request }) => {
    compiled = request.postDataJSON()
    return compiled.groups.map(row => ({ ...row, ratio: row.trafficRatio, ruleVersion: 2 }))
  })
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    draft = request.postDataJSON()
    return { id: 52, resourceId: 61, action: 'UPDATE', status: 'EDITING', snapshotDigest: 'saved-digest' }
  })
  data.set('POST /api/rule/governance/requests/52/preflight', { valid: true, errors: [] })
  data.set('POST /api/rule/governance/requests/52/submit', ({ request }) => {
    submission = request.postDataJSON()
    return { id: 52, status: 'PENDING' }
  })
  const { assertClean } = await openDetailPage(page, '/experiment/detail/61', data)
  const actions = page.getByRole('region', { name: '分流实验操作' })
  const action = name => actions.getByRole('button', { name, exact: true })
  await expect(action('检查')).toBeEnabled()
  await page.getByPlaceholder('冠军挑战实验').fill('实验新名称')
  await action('检查').click()
  await expect(page.getByText('实验配置检查通过')).toBeVisible()
  await action('编译').click()
  const dialog = page.getByRole('dialog', { name: '分流编译结果' })
  await expect(dialog).toContainText('80%')
  await expect(dialog).toContainText('20%')
  expect(compiled.experimentName).toBe('实验新名称')
  expect(draft).toBeUndefined()
  await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()
  await action('保存').click()
  await expect(page.getByTestId('detail-version-control')).toContainText('草稿 #52')
  expect(JSON.parse(draft.snapshotJson)).toEqual(compiled)
  await action('发布').click()
  await page.getByRole('button', { name: '提交审批', exact: true }).click()
  await expect(page.getByText('分流实验已提交发布审批')).toBeVisible()
  expect(submission.expectedSnapshotDigest).toBe('saved-digest')
  await chooseDetailVersion(page, /版本 · 1 · 修订 2/)
  const schema = page.waitForRequest(req => req.url().endsWith('/rule/test-runs/schema'))
  await page.locator('.detail-actions').getByRole('button', { name: '测试', exact: true }).click()
  expect((await schema).postDataJSON()).toMatchObject({
    targetType: 'EXPERIMENT', targetId: 61, projectId: 1, versionId: '9007199254740997', mode: 'OFFLINE',
  })
  await expect(page.getByRole('radio', { name: '离线测试' })).toBeChecked()
  assertClean()
})

for (const [entry, route, tab] of [
  ['规则', '/rule/101', /^输入字段/],
  ['分流实验', '/experiment/detail/61', /^输入字段/],
  ['外数请求', '/datasource/api/22', '请求字段'],
]) test(`${entry}输入字段完整显示多项校验并在列内换行`, async ({ page }) => {
  const rules = ['必填', '纯数字', '至少十六位', '业务渠道提供的客户识别编号必须满足当前项目配置的长度及字符格式要求'].map((validationName, i) => ({
    id: i + 1, validationName, validationType: i === 0 ? 'REQUIRED' : 'REGEX',
  }))
  const data = createEditableDetailApiData()
  data.set('/api/rule/field-validation/available', rules)
  data.set('/api/rule/governance/workspaces/EXTERNAL_API/22', {})
  data.set('/api/rule/governance/workspaces/EXPERIMENT/61', {})
  data.get('/api/rule/datasource/api-config/22').executionConfig = JSON.stringify({
    version: 2, requestFields: [{ id: 'credit', path: 'credit_id', location: 'JSON', value: { kind: 'LITERAL', value: '123' } }],
  })
  if (entry === '规则') {
    const field = data.get('/api/rule/definition/detail/101').inputFieldsJson[0]
    field.validationRuleIds = JSON.stringify(rules.map(rule => rule.id))
    field.validationOverride = 1
  }
  const harness = await openDetailPage(page, route, data)
  await page.setViewportSize({ width: 1000, height: 820 })
  await page.getByRole('tab', { name: tab, exact: true }).click()
  const cell = page.locator('td.field-validation-cell:visible').first()
  if (entry === '规则') {
    const saved = cell.locator('.field-validation-tags .el-tag')
    await expect(saved).toHaveText(rules.map(rule => rule.validationName))
    const lines = await saved.evaluateAll(tags => tags.map(tag => tag.getBoundingClientRect().top))
    expect(new Set(lines).size).toBeGreaterThan(1)
    await cell.locator('xpath=..').getByRole('button', { name: '编辑', exact: true }).click()
  }
  const select = cell.locator('.el-select:not(.resource-version-select)')
  if (entry !== '规则') {
    await select.click()
    for (const rule of rules) await page.getByRole('option', { name: new RegExp(rule.validationName) }).click()
    await page.keyboard.press('Escape')
  }
  const tags = select.locator('.el-tag')
  await expect(tags).toHaveCount(rules.length)
  await expect(cell.getByRole('combobox', { name: '资源执行版本' })).toHaveCount(rules.length)
  for (const rule of rules) await expect(select).toContainText(rule.validationName)
  const sizes = await tags.evaluateAll(items => items.map(tag => {
    const text = tag.querySelector('.el-select__tags-text')
    const rect = tag.getBoundingClientRect(), cellRect = tag.closest('td').getBoundingClientRect()
    return { y: rect.top, fits: rect.right <= cellRect.right + 1 && rect.bottom <= cellRect.bottom + 1 &&
      text.scrollWidth <= text.clientWidth + 1 && text.scrollHeight <= tag.clientHeight + 1 }
  }))
  expect(new Set(sizes.map(size => size.y)).size).toBeGreaterThan(1)
  expect(sizes.every(size => size.fits)).toBe(true)
  harness.assertClean()
})

async function expectNoRootOverflow(page) {
  const metrics = await page.evaluate(() => ({
    viewport: window.innerWidth,
    document: document.documentElement.scrollWidth,
    body: document.body.scrollWidth
  }))
  expect(metrics.document).toBeLessThanOrEqual(metrics.viewport + 1)
  expect(metrics.body).toBeLessThanOrEqual(metrics.viewport + 1)
}

for (const [mode, groupCodes, ruleCodes] of [
  ['CONDITION', ['WHITE', 'STANDARD'], ['CREDIT_WHITELIST', 'CREDIT_ADMISSION']],
  ['RATIO', ['BASE_30', 'PLUS_70'], ['CREDIT_ADMISSION', 'CREDIT_ADMISSION_PLUS']],
]) test(`迁移实验 ${groupCodes.join('/')} 按目标规则 ID 回显，发布后可查看真实版本`, async ({ page }) => {
  const data = createDetailApiData()
  const experiment = data.get('/api/rule/experiment/61')
  const rules = ruleCodes.map((ruleCode, index) => ({
    id: 125 + index, ruleCode, ruleName: ruleCode, projectId: 1, scope: 'PROJECT',
    modelType: 'FLOW', status: index, publishedVersion: index ? 3 : null,
  }))
  experiment.routingMode = mode
  experiment.groups = experiment.groups.map((group, index) => ({
    ...group, groupCode: groupCodes[index], ruleId: rules[index].id, ruleCode: '导出时的编码',
    versionMode: index ? 'FIXED' : 'LATEST', versionBindingId: index ? '9007199254740997' : null,
    conditionConfig: index ? '{"fallback":true}' : null,
  }))
  data.set('/api/rule/definition/project-list/1', ({ url }) => {
    const rows = url.searchParams.has('status') ? rules.filter(rule => rule.status === 1) : rules
    return { records: rows, total: rows.length }
  })
  data.set('/api/rule/definition/125/published-versions', () => rules[0].status
    ? [{ bindingId: 47, version: 7, available: true }] : [])
  data.set('/api/rule/definition/126/published-versions', [
    { id: '211', bindingId: '9007199254740997', version: 3, available: true, latest: false },
    { id: '210', version: 3, revisionNo: 2 }, // 无业务绑定的历史快照
    { id: '202', bindingId: '9007199254740998', version: 1, available: true, latest: true },
  ])
  const harness = await openDetailPage(page, '/experiment/detail/61', data)
  const groups = page.locator('.group-action-form:visible')
  await expect(groups.locator('.rule-summary .rule-name')).toHaveText(ruleCodes)
  await expect(groups.first()).toContainText('规则未发布或已停用')
  const selector = groups.last().locator('.rule-call-version .el-select')
  await expect(selector).toContainText('v3')
  await selector.click()
  const catalog = page.locator('#' + await selector.getByRole('combobox').getAttribute('aria-controls'))
  await expect(catalog.getByRole('option')).toHaveText(['最新版 · v1', 'v3', 'v1'])
  await expect(catalog).toContainText('指定业务版本')
  await expect(catalog).not.toContainText(/快照|修订|记录|undefined/)
  await catalog.getByRole('option', { name: '最新版 · v1' }).click()
  await expect(selector).toContainText('最新版 · v1')
  await selector.click()
  await catalog.getByRole('option', { name: 'v3', exact: true }).click()
  await expect(selector).toContainText('v3')
  await expect(groups.getByText('原规则引用已失效，请重新选择')).toHaveCount(0)
  rules[0].status = 1
  rules[0].publishedVersion = 7
  await groups.first().getByRole('button', { name: '刷新' }).click()
  await expect(groups.first().getByText(/规则未发布或已停用/)).toHaveCount(0)
  await expect(groups.first().locator('.rule-summary .rule-name')).toHaveText(ruleCodes[0])
  await expect(groups.first().locator('.rule-call-version .el-select')).toContainText('最新版 · v7')
  await expect(groups.last().locator('.rule-summary .rule-name')).toHaveText(ruleCodes[1])
  harness.assertClean()
  expect(harness.pageErrors).toEqual([])
})

async function expectTextSelectable(locator, expectedText) {
  const selection = await locator.evaluate(element => {
    const range = document.createRange()
    range.selectNodeContents(element)
    const current = window.getSelection()
    current.removeAllRanges()
    current.addRange(range)
    return {
      text: current.toString(),
      userSelect: getComputedStyle(element).userSelect,
      inert: Boolean(element.closest('[inert]'))
    }
  })
  expect(selection.text).toBe(expectedText)
  expect(selection.userSelect).not.toBe('none')
  expect(selection.inert).toBe(false)
}

test('规则管理和项目规则都按规则定义 ID 打开对应设计器', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, {
    apiData: createDocsApiData()
  })

  await page.goto('http://tianshu.local/index.html#/rule')
  const ruleRow = page.getByRole('row', { name: /face_identity_rule/ })
  await ruleRow.getByRole('button', { name: '设计', exact: true }).click()
  await expect(page).toHaveURL(/#\/designer\/flow\/101$/)

  await page.goto('http://tianshu.local/index.html#/project/1')
  await page.getByRole('tab', { name: '项目规则' }).click()
  const projectRuleRow = page.getByRole('row', { name: /face_identity_rule/ })
  await projectRuleRow.getByTestId('view-rule').click()
  await expect(page).toHaveURL(/#\/designer\/flow\/101$/)

  assertClean()
})

async function expectPrimaryActions(page, names) {
  for (const name of names) {
    const button = page.getByRole('main').getByRole('button', { name, exact: true }).first()
    await expect(button).toBeVisible()
    await button.scrollIntoViewIfNeeded()
    await expect(button).toBeInViewport()
  }
}

for (const colorScheme of ['LIGHT', 'DARK']) {
  test(`${colorScheme} 详情返回箭头在窄屏可用，详情页不重复展示列表的版本按钮`, async ({ page }, testInfo) => {
    test.setTimeout(60000)
    const theme = {
      schemaVersion: 1, colorScheme, accentPreset: 'LIQUID_PURPLE',
      sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false,
    }
    await page.addInitScript(value => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(value)), theme)
    const apiData = createDetailApiData()
    apiData.set('/api/auth/console/preferences/theme', theme)
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData, origin, liveStatic: !!process.env.E2E_DEV_BASE_URL })
    const loadedNames = { '/rule/101': '年龄判断规则', '/model/41': '信用评分模型', '/experiment/detail/61': '风险策略实验' }
    for (const [path, destination] of [
      ['/project/1', '/project'], ['/rule/101', '/rule'], ['/model/41', '/model'],
      ['/list/9', '/list'], ['/datasource/source/21', '/datasource'],
      ['/datasource/api/22', '/datasource?tab=api'], ['/database/31', '/database'], ['/experiment/detail/61', '/experiment'],
    ]) {
      await page.setViewportSize({ width: 1280, height: 800 })
      await page.goto(origin + '/index.html#' + path)
      await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
      const header = page.locator('.uiue-detail-header')
      const back = header.getByRole('button', { name: '返回', exact: true })
      await expect(back).toBeVisible()
      await expect(back.locator('svg')).toBeVisible()
      await expect(back).toHaveText('')
      await expect(back).toHaveAttribute('title', /返回.+列表/)
      await expect(back).toHaveCSS('width', '32px')
      await expect(back).toHaveCSS('border-radius', '8px')
      if (loadedNames[path]) await expect(header).toContainText(loadedNames[path])
      await expect(header.getByRole('button', { name: '版本', exact: true })).toHaveCount(0)
      await expect(header.locator('[data-action="version"]')).toHaveCount(0)
      if (path === '/model/41') await page.screenshot({ path: testInfo.outputPath(`detail-header-${colorScheme}.png`) })
      await page.setViewportSize({ width: 560, height: 800 })
      await expect(back).toBeInViewport()
      await expectNoRootOverflow(page)
      // 按键激活与点击共用原有返回路径，接口详情须保留目标页签。
      await back.press('Enter')
      await expect(page).toHaveURL(origin + '/index.html#' + destination)
    }
    assertClean()
  })
}

test('项目详情加载项目规则并保持内容可复制', async ({ page }) => {
  const errors = await openDetailPage(page, '/project/1')
  const title = page.getByText('E2E 项目', { exact: true }).first()
  const rulesTab = page.getByRole('tab', { name: '项目规则', exact: true })
  const ruleCode = page.getByText('age_rule', { exact: true }).first()
  await expect(title).toBeVisible()
  await rulesTab.click()
  await expect(rulesTab).toHaveAttribute('aria-selected', 'true')
  await expect(ruleCode).toBeVisible()
  await expectTextSelectable(ruleCode, 'age_rule')
  const row = page.getByRole('row').filter({ hasText: 'age_rule' }).first()
  await expect(row.getByRole('button', { name: '详情', exact: true })).toBeVisible()
  await expect(row.getByRole('button', { name: '版本', exact: true })).toHaveCount(0)
  await expectPrimaryActions(page, ['返回', '关联全局规则', '新建规则'])
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('规则工作区详情加载输入输出字段且页签可操作', async ({ page }) => {
  const errors = await openDetailPage(page, '/rule/101', createEditableDetailApiData())
  await expect(page.getByText('age_rule', { exact: true }).first()).toBeVisible()
  const inputTab = page.getByRole('tab', { name: /输入字段/ })
  await inputTab.click()
  await expect(inputTab).toHaveAttribute('aria-selected', 'true')
  const inputCode = page.getByText('age', { exact: true }).first()
  await expect(inputCode).toBeVisible()
  await expectTextSelectable(inputCode, 'age')
  await expectPrimaryActions(page, ['返回'])

  const outputTab = page.getByRole('tab', { name: /输出字段/ })
  await outputTab.click()
  await expect(outputTab).toHaveAttribute('aria-selected', 'true')
  const outputCode = page.getByText('approved', { exact: true }).first()
  await expect(outputCode).toBeVisible()
  await expectTextSelectable(outputCode, 'approved')
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

for (const colorScheme of ['LIGHT', 'DARK']) {
  test(`${colorScheme} 冻结修订内容选择器展示完整标签且紧凑侧栏窄屏可操作`, async ({ page }) => {
    const theme = {
      schemaVersion: 1, colorScheme, accentPreset: 'LIQUID_PURPLE',
      sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false
    }
    await page.addInitScript(value => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(value)), theme)
    const apiData = createDetailApiData()
    apiData.set('/api/auth/console/preferences/theme', theme)
    apiData.set('/api/rule/definition/101/revisions', [
      { id: 41, definitionId: 101, revisionNo: 2, state: 'PUBLISHED', lockVersion: 0, artifactId: 10 }
    ])
    apiData.set('/api/rule/definition/101/revisions/41/fields', {
      definitionId: '101', revisionId: '41', status: 'AVAILABLE', source: 'FROZEN_ARTIFACT', readOnly: true,
      referenceNamespace: 'ARTIFACT_SOURCE', validationSource: 'FROZEN_REFERENCE_IDS',
      inputFields: [{ varId: '1', refType: 'VARIABLE', fieldLabel: '冻结年龄', scriptName: 'age', fieldType: 'INTEGER' }],
      outputFields: [], diagnostics: [], localOutputNames: []
    })
    const errors = await openDetailPage(page, '/rule/101', apiData)
    await expect(page.locator('html')).toHaveAttribute('data-theme', colorScheme.toLowerCase())
    await page.getByRole('tab', { name: /输入字段/ }).click()
    const panel = page.getByTestId('revision-fields-panel')
    const selector = panel.getByTestId('field-revision-select')
    for (const width of [1280, 390]) {
      await page.setViewportSize({ width, height: 900 })
      if (width === 1280) {
        const grip = await page.getByRole('button', { name: '调整侧边栏宽度' }).boundingBox()
        await page.mouse.move(grip.x + grip.width / 2, grip.y + 100)
        await page.mouse.down()
        await page.mouse.move(64, grip.y + 100, { steps: 8 })
        await page.mouse.up()
        await expect(page.locator('.layout-sidebar')).toHaveClass(/is-compact/)
      } else {
        await expect(page.locator('.layout-sidebar')).toBeHidden()
        await expect(page.getByRole('button', { name: '展开侧边栏' })).toHaveAttribute('aria-expanded', 'false')
      }
      await expect(selector).toBeVisible()
      await expect(selector).toContainText('修订 2 · 已发布')
      await expect.poll(async () => (await selector.boundingBox()).width).toBeGreaterThan(180)
      await selector.click()
      await expect(page.getByRole('option', { name: '修订 2 · 已发布', exact: true })).toBeVisible()
      await page.getByRole('option', { name: '修订 2 · 已发布', exact: true }).click()
      await panel.getByRole('button', { name: '刷新字段视图' }).click()
      await expect(panel).toContainText('冻结年龄')
      await expectNoRootOverflow(page)
    }
    expect(errors.pageErrors).toEqual([])
    expect(errors.consoleErrors).toEqual([])
    errors.assertClean()
  })
}

test('规则工作区输入和输出的数据对象字段按对象父层和字段子层显示', async ({ page }) => {
  const apiData = createEditableDetailApiData()
  const detail = apiData.get('/api/rule/definition/detail/101')
  const object = {
    id: 20,
    objectCode: 'score_f1_fields',
    objectLabel: '评分字段',
    scriptName: 'score_f1_fields'
  }
  const inputField = {
    id: 2001,
    varId: 301,
    refType: 'DATA_OBJECT',
    fieldName: 'HYBASE_X115',
    fieldLabel: 'HYBASE_X115',
    scriptName: 'score_f1_fields.HYBASE_X115',
    fieldType: 'DOUBLE',
    validationRuleIds: '[]'
  }
  const outputField = {
    id: 2002,
    varId: 302,
    refType: 'DATA_OBJECT',
    fieldName: 'risk_result',
    fieldLabel: '风险结果',
    scriptName: 'score_f1_fields.risk_result',
    fieldType: 'STRING'
  }
  detail.inputFieldsJson.push(inputField)
  detail.outputFieldsJson.push(outputField)
  apiData.set('/api/rule/dataobject/tree/1', [{
    object,
    variables: [{
      id: 301,
      varCode: 'HYBASE_X115',
      varLabel: 'HYBASE_X115',
      scriptName: 'HYBASE_X115',
      varType: 'DOUBLE'
    }, {
      id: 302,
      varCode: 'risk_result',
      varLabel: '风险结果',
      scriptName: 'risk_result',
      varType: 'STRING'
    }]
  }])

  const errors = await openDetailPage(page, '/rule/101', apiData)
  await page.getByRole('tab', { name: /输入字段/ }).click()
  const inputHierarchy = page.getByTestId('input-field-hierarchy-2001')
  await expect(inputHierarchy.locator('.content-ref__type').last()).toHaveText('1.0')
  await expect(inputHierarchy.locator('.content-ref__name').first()).toHaveText('评分字段')
  await expect(inputHierarchy.locator('.content-ref__code').first()).toHaveText('score_f1_fields')
  await expect(inputHierarchy.locator('.content-ref__name').last()).toHaveText('HYBASE_X115')
  await expect(inputHierarchy.locator('.content-ref__code').last()).toHaveText('score_f1_fields.HYBASE_X115')

  await page.getByRole('tab', { name: /输出字段/ }).click()
  const outputHierarchy = page.getByTestId('output-field-hierarchy-2002')
  await expect(outputHierarchy.locator('.content-ref__type').last()).toHaveText('Abc')
  await expect(outputHierarchy.locator('.content-ref__name').first()).toHaveText('评分字段')
  await expect(outputHierarchy.locator('.content-ref__name').last()).toHaveText('风险结果')
  await expect(outputHierarchy.locator('.content-ref__code').last()).toHaveText('score_f1_fields.risk_result')
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('开放接口内容选择器按规则设计样式展示类型、编码和名称', async ({ page }) => {
  const errors = await openDetailPage(page, '/rule/101', createEditableDetailApiData())
  const openApiTab = page.getByRole('tab', { name: /开放接口/ })
  await openApiTab.click()
  await expect(openApiTab).toHaveAttribute('aria-selected', 'true')

  const requestSection = page.locator('.open-api-section').filter({
    has: page.getByText('请求映射', { exact: true })
  })
  const selectedField = requestSection.getByPlaceholder('选择规则入参', { exact: true })
  await expect(selectedField).toHaveValue(/年龄.*age/)
  await selectedField.click()
  await expect(page.locator('.var-picker-popover:visible')).toContainText('年龄')
  await page.keyboard.press('Escape')

  const responseSection = page.locator('.open-api-section').filter({
    has: page.getByText('响应字段映射', { exact: true })
  })
  const selectedOutput = responseSection.locator('input[aria-label="打开内容选择器"]')
  await expect(selectedOutput).toHaveValue(/是否通过.*approved/)

  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('名单导入一次上传即可翻页核对全部错行和重复数', async ({ page }) => {
  const data = createDetailApiData()
  const errors = Array.from({ length: 35 }, (_, index) => '第 ' + (index + 4) + ' 行：失效时间不能早于生效时间')
  let uploads = 0
  data.set('POST /api/rule/list/9/import', () => {
    uploads++
    return { totalCount: 37, duplicateCount: 1, addCount: 1, invalidCount: errors.length, errors, submittable: false }
  })
  const harness = await openDetailPage(page, '/list/9', data)
  await page.locator('input[type=file]').first().setInputFiles(path.resolve(__dirname, '../fixtures/list-invalid-two-pages.xlsx'))
  const feedback = page.locator('.batch-feedback:visible')
  await expect(feedback).toContainText('重复 1 条，错误 35 条')
  const rows = feedback.locator('.batch-feedback-errors li')
  await expect(rows).toHaveText(errors.slice(0, 30))
  await feedback.locator('.btn-next').click()
  await expect(rows).toHaveText(errors.slice(30))
  expect(uploads).toBe(1)
  harness.assertClean()
})

test('名单详情加载记录和变更日志且内容可复制', async ({ page }) => {
  const errors = await openDetailPage(page, '/list/9')
  await expect(page.locator('.detail-meta')).toContainText('mobile_black')
  const mobile = page.getByText('13800138000', { exact: true }).first()
  await expect(mobile).toBeVisible()
  await expectTextSelectable(mobile, '13800138000')

  const logsTab = page.getByRole('tab', { name: '变更日志', exact: true })
  await logsTab.click()
  await expect(logsTab).toHaveAttribute('aria-selected', 'true')
  await expect(page.getByText('INSERT', { exact: true }).first()).toBeVisible()
  await expectPrimaryActions(page, ['返回', '导入并审批', '导出'])
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('名单变更日志窄屏日期范围与操作均完整可见', async ({ page }) => {
  const errors = await openDetailPage(page, '/list/9')
  await page.setViewportSize({ width: 560, height: 900 })
  await expect(page.getByRole('button', { name: '展开侧边栏', exact: true })).toHaveAttribute('aria-expanded', 'false')
  await expect(page.locator('.layout-sidebar')).toBeHidden()
  await page.getByRole('tab', { name: '变更日志', exact: true }).click()
  const toolbar = page.getByTestId('log-filter-toolbar')
  const frame = await toolbar.boundingBox()
  const date = await toolbar.locator('.el-date-editor--datetimerange').boundingBox()
  expect(date.x + date.width).toBeLessThanOrEqual(frame.x + frame.width)
  expect(date.x + date.width).toBeLessThanOrEqual(page.viewportSize().width)
  for (const name of ['查询', '重置', '导入并审批', '导出']) await expect(toolbar.getByRole('button', { name, exact: true })).toBeVisible()
  await expectNoRootOverflow(page)
  errors.assertClean()
})

test('名单详情筛选和操作同排，日志按类型、操作、关键字和时间查询并可重置', async ({ page }) => {
  const apiData = createDetailApiData()
  const logs = [
    { id: 1, itemType: 'MOBILE', itemContent: '13800138000', operation: 'ADD', reason: '导入', createTime: '2026-08-01 09:00:00' },
    { id: 2, itemType: 'MOBILE', itemContent: '13800138000', operation: 'UPDATE', reason: '人工核验', createTime: '2026-08-03 09:00:00' },
    { id: 3, itemType: 'IP', itemContent: '192.0.2.1', operation: 'DELETE', reason: '人工核验', createTime: '2026-08-03 10:00:00' },
    { id: 4, itemType: 'MOBILE', itemContent: '13800138001', operation: 'UPDATE', reason: '人工核验', createTime: '2026-08-05 09:00:00' },
  ]
  const queries = []
  apiData.set('/api/rule/list/9/log', ({ url }) => {
    const query = Object.fromEntries(url.searchParams)
    queries.push(query)
    const records = logs.filter(row => (!query.itemType || row.itemType === query.itemType) &&
      (!query.operation || row.operation === query.operation) && (!query.itemContent || row.itemContent === query.itemContent) &&
      (!query.keyword || [row.itemContent, row.reason].some(value => value.includes(query.keyword))) &&
      (!query.startTime || row.createTime >= query.startTime) && (!query.endTime || row.createTime <= query.endTime))
    return { records, total: records.length }
  })
  const errors = await openDetailPage(page, '/list/9', apiData)
  await page.setViewportSize({ width: 1920, height: 1080 })
  const checkToolbar = async toolbar => {
    const form = await toolbar.locator('form').boundingBox()
    const actions = await toolbar.locator('.uiue-btn-bar').boundingBox()
    expect(actions.x).toBeGreaterThan(form.x)
    expect(Math.abs(actions.y - form.y)).toBeLessThanOrEqual(1)
    expect(form.x + form.width).toBeLessThanOrEqual(actions.x)
  }
  await checkToolbar(page.getByTestId('record-filter-toolbar'))
  await page.getByRole('tab', { name: '变更日志', exact: true }).click()
  const toolbar = page.getByTestId('log-filter-toolbar')
  const pane = page.getByRole('tabpanel', { name: '变更日志', exact: true })
  await checkToolbar(toolbar)
  await toolbar.locator('.el-form-item').filter({ hasText: '内容类型' }).locator('.el-select').click()
  await page.getByRole('option', { name: '手机号', exact: true }).click()
  await toolbar.locator('.el-form-item').filter({ hasText: '执行操作' }).locator('.el-select').click()
  await page.getByRole('option', { name: '修改', exact: true }).click()
  const keyword = toolbar.getByRole('textbox', { name: '关键字', exact: true })
  await keyword.fill('人工核验')
  await expect(page.locator('.el-autocomplete-suggestion:visible li').filter({ hasText: '人工核验' })).toHaveCount(1)
  await toolbar.getByPlaceholder('开始时间').fill('2026-08-02 00:00:00')
  await toolbar.getByPlaceholder('开始时间').press('Tab')
  await toolbar.getByPlaceholder('结束时间').fill('2026-08-04 23:59:59')
  await toolbar.getByPlaceholder('结束时间').press('Tab')
  await toolbar.getByRole('button', { name: '查询', exact: true }).click()
  await expect.poll(() => queries.filter(query => query.pageSize === '30').at(-1)).toMatchObject({
    pageNum: '1', itemType: 'MOBILE', operation: 'UPDATE', keyword: '人工核验',
    startTime: '2026-08-02 00:00:00', endTime: '2026-08-04 23:59:59'
  })
  await expect(pane.getByText('共 1 条', { exact: true })).toBeVisible()
  await expect(pane.getByRole('cell', { name: '13800138000', exact: true })).toBeVisible()
  await keyword.fill('不存在的内容')
  await keyword.press('Enter')
  await expect(pane.getByText('共 0 条', { exact: true })).toBeVisible()
  await toolbar.getByRole('button', { name: '重置', exact: true }).click()
  await expect(pane.getByText('共 4 条', { exact: true })).toBeVisible()
  await expect(keyword).toHaveValue('')
  await expect(toolbar.getByPlaceholder('开始时间')).toHaveValue('')
  expect(queries.filter(query => query.pageSize === '30').at(-1)).toEqual({ pageNum: '1', pageSize: '30' })
  await page.setViewportSize({ width: 1280, height: 720 })
  await expectNoRootOverflow(page)
  errors.assertClean()
})

const editableDetails = [
  {
    name: '外数数据源详情',
    path: '/datasource/source/21',
    label: '数据源编码',
    value: 'credit_vendor'
  },
  {
    name: '外数接口详情',
    path: '/datasource/api/22',
    label: '接口编码',
    value: 'credit_query',
    primaryAction: '保存草稿'
  },
  {
    name: '数据库详情',
    path: '/database/31',
    label: '数据源编码',
    value: 'risk_mysql'
  },
  {
    name: '分流实验详情',
    path: '/experiment/detail/61',
    label: '实验编码',
    value: 'risk_ab'
  }
]

for (const detail of editableDetails) {
  test(`${detail.name}加载表单且主操作可用`, async ({ page }) => {
    const errors = await openDetailPage(page, detail.path)
    const input = page.locator('.el-form-item:visible')
      .filter({ hasText: detail.label })
      .locator('input:visible')
      .first()
    await expect(input).toBeVisible()
    await expect(input).toHaveValue(detail.value)
    if (detail.path === '/datasource/api/22') {
      const preflight = page.getByRole('button', { name: '检查已保存配置', exact: true })
      await expect(preflight).toBeVisible()
      await preflight.click()
      await expect(page.getByText('已保存配置检查通过', { exact: true })).toBeVisible()
    }
    await expectPrimaryActions(page, [
      '返回',
      detail.primaryAction || '保存'
    ])
    await expectNoRootOverflow(page)
    expect(errors.pageErrors).toEqual([])
    expect(errors.consoleErrors).toEqual([])
    errors.assertClean()
  })
}

test('离开缓存规则详情后不再读取旧修订字段', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/rule/definition/101/revisions/41/fields', {
    definitionId: '101', revisionId: '41', status: 'AVAILABLE', source: 'FROZEN_ARTIFACT', readOnly: true,
    inputFields: [], outputFields: [], diagnostics: [], localOutputNames: []
  })
  const errors = await openDetailPage(page, '/rule/101', apiData)
  await page.getByRole('tab', { name: /输入字段/ }).click()
  await expect(page.getByTestId('revision-fields-panel')).toBeVisible()
  await page.goto('http://tianshu.local/index.html#/datasource/source/21')
  await expect(page.getByRole('textbox', { name: '* 数据源编码', exact: true })).toHaveValue('credit_vendor')
  errors.assertClean()
})

test('模型影响确认区分规则引用与已保存副本，技术详情默认收起，确认后再选文件', async ({ page }, testInfo) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createDetailApiData()
  const startNode = { id: 'MODEL:41', type: 'MODEL', refId: 41, label: '信用评分模型', code: 'credit_score' }
  const digest = 'abcd'.repeat(16)
  const fileDigest = '0123'.repeat(16)
  apiData.get('/api/rule/model/41').modelDigest = fileDigest
  apiData.set('POST /api/rule/model/impact/41', ({ url }) => {
    const action = url.searchParams.get('action')
    const replacing = action === 'REPLACE'
    const nodes = replacing ? [
      { id: 'RULE:101', type: 'RULE', refId: 101, label: '授信准入规则' },
      { id: 'VARIABLE:7', type: 'VARIABLE', refId: 7, label: '信用评分' },
    ] : []
    return {
      analysisToken: 'model-impact-' + action, impactDigest: digest,
      reportJson: JSON.stringify({
        action, resourceType: 'MODEL', resourceId: 41, lineage: { startNode, nodes: [startNode, ...nodes] },
        revisionReferences: replacing ? [
          { definitionId: 101, revisionId: 117, revisionNo: 7, state: 'PUBLISHED', paths: ['$.a'] },
          { definitionId: 101, revisionId: 118, revisionNo: 8, state: 'DRAFT', paths: ['$.a', '$.b'] },
        ] : [],
        frozenArtifactReferences: [18, 20].map(artifactId => ({ artifactId, sourceVersion: 1, immutable: true })),
      }),
    }
  })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData })
  await page.goto(origin + '/#/model')
  const row = page.getByRole('row').filter({ hasText: '信用评分模型' })
  await row.getByRole('button', { name: '详情', exact: true }).click()
  const fileCheck = page.locator('.model-checksum')
  await expect(fileCheck.locator('code')).toBeHidden()
  await fileCheck.getByText('核对文件内容').click()
  await expect(fileCheck.locator('code')).toHaveText(fileDigest)
  await expect(fileCheck.locator('p')).toContainText('文件内容相同')
  await fileCheck.getByText('核对文件内容').click()
  await page.getByRole('button', { name: '替换模型文件', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '模型引用影响确认' })
  const confirm = dialog.getByTestId('confirm-impact')
  await expect(dialog).toContainText('1 条规则的 2 个修订')
  await expect(dialog.locator('a').filter({ hasText: '授信准入规则' })).toHaveAttribute('href', '#/rule/101')
  await expect(dialog).toContainText('2 份决策制品已保存模型副本')
  await expect(dialog).toContainText('制品 #18、#20')
  await expect(dialog.locator('pre, code')).toHaveCount(0)
  await expect(confirm).toBeDisabled()
  await dialog.locator('.el-dialog').screenshot({ path: testInfo.outputPath('impact-replace.png') })
  const handle = dialog.getByRole('separator', { name: '拖拽调整弹窗大小' })
  const initial = await dialog.locator('.el-dialog').boundingBox()
  await handle.press('ArrowRight')
  await handle.press('ArrowDown')
  const resized = await dialog.locator('.el-dialog').boundingBox()
  expect(resized.width).toBeGreaterThan(initial.width)
  expect(resized.height).toBeGreaterThan(initial.height)
  await dialog.getByText('另有 1 项下游关联').click()
  await expect(dialog.getByText('变量 · 信用评分')).toBeVisible()
  await dialog.getByText('技术详情').click()
  await expect(dialog.locator('code')).toHaveText(digest)
  await expect(dialog.locator('pre')).toContainText('frozenArtifactReferences')
  await page.setViewportSize({ width: 375, height: 760 })
  await expect.poll(() => dialog.locator('.el-dialog__body').evaluate(el => el.scrollWidth - el.clientWidth)).toBe(0)
  await dialog.getByText('技术详情').click()
  await dialog.getByText('我已核对引用关系，了解本次操作的影响').click()
  await expect(dialog.getByRole('checkbox')).toBeChecked()
  await dialog.locator('.el-dialog').screenshot({ path: testInfo.outputPath('impact-mobile.png') })
  await expect(confirm).toBeEnabled()
  const chooser = page.waitForEvent('filechooser')
  await confirm.click()
  await (await chooser).setFiles([])
  await expect(dialog).toBeHidden()
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.getByRole('button', { name: '从 SFTP 替换' }).click()
  await expect(confirm).toHaveText('填写 SFTP 路径')
  await expect(confirm).toBeDisabled()
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.locator('a.uiue-detail-back').click()
  await row.getByRole('button', { name: '删除', exact: true }).click()
  await expect(dialog).toContainText('删除模型 · 信用评分模型')
  await expect(dialog).toContainText('本次检查未发现引用此模型的规则修订')
  await expect(dialog).toContainText('本次操作不会改写它们')
  await expect(confirm).toHaveText('继续删除')
  await expect(confirm).toBeDisabled()
  await dialog.getByRole('button', { name: '取消' }).click()
  assertClean()
})

test('模型详情区分文件、运行配置和当前生产版本的校验值', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createDetailApiData()
  Object.assign(apiData.get('/api/rule/model/41'), {
    modelFormat: 'PYTHON_PACKAGE', modelDigest: 'a'.repeat(64),
    modelConfig: JSON.stringify({ executionDigest: 'b'.repeat(64), environmentVersionId: 'env1' }),
  })
  apiData.set('/api/rule/python-environment/env1', { name: '评分环境' })
  apiData.set('/api/rule/model/41/runtime-status', { enabled: true, executionDigest: 'c'.repeat(64), nodes: [] })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData })
  await page.goto(origin + '/#/model/41')
  const execution = page.locator('main .model-checksum').filter({ hasText: '核对运行版本' })
  await expect(execution).toBeVisible()
  await expect(page.locator('.model-detail-actions').getByRole('button', { name: '版本', exact: true })).toHaveCount(0)
  await execution.locator('summary').click()
  await expect(execution.locator('code')).toHaveText('b'.repeat(64))
  await expect(execution.locator('p')).toContainText('运行环境、入口或配置变化')
  await page.getByRole('button', { name: '查看就绪节点' }).click()
  const current = page.getByRole('dialog', { name: 'Python 生产运行状态' }).locator('.model-checksum')
  await current.locator('summary').click()
  await expect(current.locator('code')).toHaveText('c'.repeat(64))
  assertClean()
})

test('模型详情加载输入输出字段且字段内容可复制', async ({ page }) => {
  const errors = await openDetailPage(page, '/model/41')
  await expect(page.getByText('credit_score', { exact: true }).first()).toBeVisible()
  const inputCode = page.getByText('age', { exact: true }).first()
  await expect(inputCode).toBeVisible()
  await expectTextSelectable(inputCode, 'age')

  const outputTab = page.getByRole('tab', { name: /输出字段/ })
  await outputTab.click()
  await expect(outputTab).toHaveAttribute('aria-selected', 'true')
  const outputCode = page.getByText('riskScore', { exact: true }).first()
  await expect(outputCode).toBeVisible()
  await expectTextSelectable(outputCode, 'riskScore')
  await expectPrimaryActions(page, ['返回'])
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('模型转换方法及类型参数使用分页内容选择器，取消保留原配置', async ({ page }) => {
  const errors = await openDetailPage(page, '/model/41')
  await page.getByRole('tab', { name: /输出字段/ }).click()
  const row = page.getByRole('row').filter({ hasText: 'riskScore' })
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  await page.getByPlaceholder('选择转换函数', { exact: true }).click()
  const panel = page.locator('.fp-panel:visible')
  await panel.getByRole('combobox', { name: '每页字段数' }).selectOption('25')
  await panel.locator('.fp-row').filter({ hasText: 'calcRisk' }).dblclick()
  await expect(panel).toHaveCount(0)
  await expect(page.getByPlaceholder('选择转换函数', { exact: true })).toHaveValue(/calcRisk/)
  await expect(row.locator('.transform-formula')).toContainText('待配置')
  await page.getByPlaceholder('选择参数', { exact: true }).click()
  await expect(panel.getByRole('combobox', { name: '每页字段数' })).toHaveValue('25')
  await panel.getByRole('gridcell', { name: 'age', exact: true }).dblclick()
  await expect(panel).toHaveCount(0)
  const formula = row.locator('.transform-formula')
  await expect(formula.locator('[data-content-part="code"]')).toHaveText(['calcRisk', 'age'])
  await expect(formula.locator('[data-content-part="name"]').last()).toHaveText('年龄')
  await row.getByRole('button', { name: '取消', exact: true }).click()
  await expect(row.locator('.transform-formula')).toHaveText('-')
  errors.assertClean()
})

test('模型编辑器重新保存五参 PDO 时保留输入、基准、分差和方向', async ({ page }) => {
  const data = createDetailApiData()
  const names = ['current_bad_rate', 'base_score', 'base_odds', 'bad_rate', 'rate', 'pdo', 'direction']
  const code = 'scoreByBadRatePdo'
  data.set('/api/rule/function/project/1/all', [{
    id: 86, funcCode: code, funcName: '坏账率按 PDO 转评分', supportsLegacyPdo: true,
    paramsJson: JSON.stringify(names.map(name => ({ name, type: name === 'direction' ? 'STRING' : 'NUMBER' }))),
  }])
  const args = [0.2, 600, 2, 20, 'DESC'].map(value => ({ kind: 'LITERAL', value, valueType: typeof value === 'string' ? 'STRING' : 'NUMBER' }))
  const model = data.get('/api/rule/model/41')
  model.outputFields[0].transformOperand = JSON.stringify({ kind: 'FUNCTION', functionId: 86, functionCode: code, args })
  let saved
  data.set('/api/rule/governance/workspaces/MODEL/41', () => ({ draftSnapshotJson: saved }))
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    saved = request.postDataJSON().snapshotJson
    return { id: 88 }
  })
  const errors = await openDetailPage(page, '/model/41', data)
  await page.getByRole('tab', { name: /输出字段/ }).click()
  const row = page.getByRole('row').filter({ hasText: 'riskScore' })
  const formula = row.locator('.transform-formula')
  await expect(formula.locator('[data-content-part="name"]')).toHaveText('坏账率按 PDO 转评分')
  await expect(formula.locator('[data-content-part="code"]')).toHaveText(code)
  await expect(formula.locator('[data-content-part="value"]')).toHaveText(['0.2', '600', '2', '20', 'DESC'])
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(row.locator('.transform-param-label')).toHaveText(['bad_rate', 'base_score', 'base_odds', 'pdo', 'direction'])
  await row.getByRole('button', { name: '保存', exact: true }).click()
  await expect.poll(() => saved).toBeTruthy()
  expect(JSON.parse(JSON.parse(saved).outputFields[0].transformOperand).args).toEqual(args)
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  await expect(row.locator('.transform-formula')).toContainText('DESC')
  await expect(row.locator('.transform-param-label')).toHaveCount(5)
  errors.assertClean()
})

test('主A卡七参转换显示字段引用、显式 null 和全部评分参数', async ({ page }) => {
  const data = createDetailApiData()
  data.get('/api/rule/variable/project/1').push({
    id: 210, varCode: 'main_a_score', varLabel: '主A卡标准分', varType: 'NUMBER', varSource: 'COMPUTED',
  })
  const operand = {
    kind: 'FUNCTION', functionId: 80, functionCode: 'scoreByBadRatePdo',
    label: '坏账率按 PDO 转评分', valueType: 'NUMBER',
    args: [
      { kind: 'REFERENCE', refType: 'VARIABLE', refId: 210, code: 'main_a_score' },
      ...[600, null, 0.1, 2, 50, 'ASC'].map(value => ({
        kind: 'LITERAL', value, valueType: value == null ? 'NULL' : typeof value === 'number' ? 'NUMBER' : 'STRING',
      })),
    ],
  }
  data.get('/api/rule/model/41').outputFields[0].transformOperand = JSON.stringify(operand)
  const errors = await openDetailPage(page, '/model/41', data)
  await page.getByRole('tab', { name: /输出字段/ }).click()
  const formula = page.locator('.transform-formula:visible')
  await expect(formula.locator('[data-content-part="code"]')).toHaveText(['scoreByBadRatePdo', 'main_a_score'])
  await expect(formula.locator('[data-content-part="name"]')).toHaveText(['坏账率按 PDO 转评分', '主A卡标准分'])
  await expect(formula.locator('[data-content-part="value"]')).toHaveText(['600', 'null', '0.1', '2', '50', 'ASC'])
  await expect(formula).not.toContainText('待配置')
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('新建外数接口页面字段与主操作正常显示', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/rule/variable/project/0', [])
  apiData.set('/api/rule/function/project/0/all', [])
  apiData.set('/api/rule/variable/source-options', { apiOptions: [], databaseOptions: [], listOptions: [] })
  const errors = await openDetailPage(page, '/datasource/api/new', apiData)
  await expect(page.getByText('新建外数 API 接口', { exact: true }).first()).toBeVisible()
  await expectPrimaryActions(page, ['返回', '保存草稿'])
  await expect(page.locator('.el-form-item:visible').first()).toBeVisible()
  const field = label => page.locator('.el-form-item').filter({ has: page.locator('.el-form-item__label').filter({ hasText: new RegExp(`^${label}$`) }) })
  await field('所属数据源').locator('.el-select').click()
  await page.getByRole('option', { name: '征信供应商 / credit_vendor', exact: true }).click()
  await field('接口编码').locator('input').fill('New_Draft_API')
  await field('接口名称').locator('input').fill('审批前试运行接口')
  await field('接口地址').locator('input').fill('/test-score')
  await page.getByRole('tab', { name: '接口测试', exact: true }).click()
  await expect(page.getByRole('button', { name: '草稿试运行', exact: true })).toBeEnabled()
  await expect(page.getByTestId('api-trial-panel')).toContainText('不会创建正式接口或自动提交审批')
  await expectNoRootOverflow(page)
  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('规则生命周期和设计器版本选择按稳定 ID 打开对应脚本内容', async ({ page }) => {
  const errors = await openDetailPage(page, '/rule/101')

  await page.getByTestId('view-design').click()
  await page.waitForURL(/sourceType=REVISION.*sourceId=41/)
  await expect(page.getByRole('textbox', { name: /Editor content/ })).toHaveValue("result = 'revision-41'")

  await page.getByTestId('designer-version-select').click()
  await page.getByRole('option', { name: /^生产 · 2 \/ / }).click()
  await page.waitForURL(/sourceType=VERSION.*sourceId=81/)
  await expect(page.getByRole('textbox', { name: /Editor content/ })).toHaveValue("result = 'version-81'")
  await expect(
    page.getByRole('combobox', { name: '选择规则版本' })
  ).toBeVisible()
  await expect(
    page.getByRole('button', { name: 'QL脚本 · 年龄判断规则', exact: true })
  ).toHaveCount(1)

  expect(errors.pageErrors).toEqual([])
  expect(errors.consoleErrors).toEqual([])
  errors.assertClean()
})

test('顶部详情页签长标题渐隐，关闭仅悬停或键盘聚焦时显示且布局稳定', async ({ page }) => {
  const apiData = createDetailApiData()
  const projectName = '企业授信审批与风险准入综合决策项目（覆盖全国各分支机构）'
  const project = { ...apiData.get('/api/rule/project/1'), projectName }
  apiData.set('/api/rule/project/1', project)
  apiData.set('/api/rule/project/list', { records: [project], total: 1 })
  const origin = process.env.E2E_TAB_UI_ORIGIN || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, { apiData, origin, liveStatic: Boolean(process.env.E2E_TAB_UI_ORIGIN) })
  await page.setViewportSize({ width: 1280, height: 800 })
  await page.goto(`${origin}/index.html#/project`)
  await page.getByRole('button', { name: '进入', exact: true }).click()
  const fullTitle = `项目 · ${projectName}`
  const tab = page.locator('.workspace-tab__main').filter({ hasText: `项目·${projectName}` })
  await expect(tab).toHaveAttribute('aria-label', fullTitle)
  await expect.poll(() => page.locator('.workspace-tab').evaluateAll(elements => {
    const widths = elements.map(element => element.getBoundingClientRect().width)
    return [widths.length, widths[0] < 160, widths[1] === 160]
  })).toEqual([2, true, true])
  const title = tab.locator('.workspace-tab__title')
  const close = page.getByRole('button', { name: `关闭${fullTitle}`, exact: true })
  await page.mouse.move(1000, 400)
  await expect(close).toHaveCSS('opacity', '0')
  await expect(close).toHaveCSS('pointer-events', 'none')
  await expect(tab).toHaveCSS('padding-right', '8px')
  const projectTab = page.locator('.workspace-tab__main[data-path="/project"]')
  const projectTitle = projectTab.locator('.workspace-tab__title')
  await expect(projectTitle).toHaveCSS('mask-image', 'none')
  expect(await projectTitle.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await page.clock.install()
  await projectTab.hover()
  // 越过提示的 300ms 悬停延迟，确保短标题不会随后弹出。
  await page.clock.runFor(600)
  await expect(page.locator('.workspace-tab-tooltip:visible')).toHaveCount(0)
  await page.mouse.move(1000, 400)
  await expect.poll(() => title.evaluate(element => ({
    truncated: element.scrollWidth > element.clientWidth,
    overflow: getComputedStyle(element).textOverflow,
    fade: getComputedStyle(element).maskImage.includes('linear-gradient'),
  }))).toEqual({ truncated: true, overflow: 'clip', fade: true })
  const restingWidth = (await tab.boundingBox()).width
  const restingMask = await title.evaluate(element => getComputedStyle(element).maskImage)
  await page.screenshot({ path: test.info().outputPath('workspace-tab-resting.png') })
  await tab.hover()
  await expect(close).toHaveCSS('pointer-events', 'auto')
  await expect.poll(() => close.evaluate(element => Number(getComputedStyle(element).opacity))).toBeGreaterThan(0)
  expect((await tab.boundingBox()).width).toBe(restingWidth)
  await expect(title).toHaveCSS('mask-image', /linear-gradient/)
  await expect(title).not.toHaveCSS('mask-image', restingMask)
  const titleBox = await title.boundingBox()
  expect((await close.boundingBox()).x).toBeLessThan(titleBox.x + titleBox.width)
  const tooltip = page.getByRole('tooltip', { name: fullTitle, exact: true })
  await expect(tooltip).toBeVisible()
  await expect(tooltip).toHaveCSS('opacity', '1')
  await page.screenshot({ path: test.info().outputPath('workspace-tab-title.png') })
  await page.locator('.workspace-tab__main[data-path="/project"]').click()
  await page.mouse.move(1000, 400)
  await expect(close).toHaveCSS('opacity', '0')
  await expect(title).toHaveCSS('mask-image', restingMask)
  await tab.click()
  await expect(tab).toHaveAttribute('aria-label', fullTitle)
  await page.reload()
  await expect(tab).toHaveAttribute('aria-label', fullTitle)
  await tab.click({ button: 'right' })
  await page.locator('[data-operation="refresh"]').click()
  await expect(page.getByRole('heading', { name: projectName, exact: true })).toBeVisible()
  await expect(tab).toHaveAttribute('aria-label', fullTitle)
  await tab.click()
  await page.mouse.move(1000, 400)
  await page.keyboard.press('Tab')
  await expect(close).toBeFocused()
  await expect.poll(() => close.evaluate(element => Number(getComputedStyle(element).opacity))).toBeGreaterThan(0)
  await page.keyboard.press('Enter')
  await expect(tab).toHaveCount(0)
  await expect(page).toHaveURL(/#\/project$/)
  await expectNoRootOverflow(page)
  assertClean()
})
