const { expect, test } = require('@playwright/test')

async function nextTransferResult(page, operation, expectedStatus = 'SUCCESS') {
  const submitted = await page.waitForRequest(request =>
    new URL(request.url()).pathname === '/api/rule/transfer/tasks' && request.postDataJSON().operation === operation)
  const { taskId } = submitted.postDataJSON()
  const finished = await page.waitForResponse(async response => {
    if (new URL(response.url()).pathname !== '/api/rule/transfer/tasks/' + taskId) return false
    return ['SUCCESS', 'FAILED'].includes((await response.json()).data?.status)
  })
  const ticket = await (await submitted.response()).json()
  expect(ticket.success, ticket.detail).toBe(true)
  expect(ticket.data).toBe(taskId)
  const task = (await finished.json()).data
  expect(task.status, task.result?.message).toBe(expectedStatus)
  return task.result
}

// 通过正式审批页面批准单据，再从申请人的归档回执核对实际执行结果。
async function approveImport(page, { action, code, expectIssue } = {}) {
  const review = page.getByRole('dialog', { name: '核对导入资源', exact: true })
  await expect(review).toBeVisible()
  if (action) {
    await review.getByRole('combobox', { name: code + ' 迁移操作', exact: true }).press('ArrowDown')
    await page.getByRole('option', { name: action, exact: true }).click()
  }
  await review.getByRole('button', { name: '发布独立版', exact: true }).click()
  const submit = review.getByRole('button', { name: /^提交迁移审批/ })
  if (expectIssue) {
    await submit.click()
    await expect(review.locator('[aria-label="导入检查问题"]')).toContainText(expectIssue)
    await review.getByRole('button', { name: '返回', exact: true }).click()
    return
  }
  const request = nextTransferResult(page, 'PLAN_SUBMIT')
  await submit.click()
  const receipt = await request
  expect(receipt).toMatchObject({ planStatus: 'PENDING', applied: false })
  await expect(review).toBeHidden()
  const reviewer = await page.context().newPage()
  try {
    const base = page.url().split('#')[0]
    await reviewer.goto(base + '#/approval/' + receipt.approvalRequestId)
    await reviewer.getByRole('button', { name: '通过并生效', exact: true }).click()
    const approved = reviewer.waitForResponse(response => /\/requests\/\d+\/approve$/.test(response.url()) && response.request().method() === 'POST')
    await reviewer.getByRole('dialog', { name: '通过并立即生效' }).getByRole('button', { name: '确认', exact: true }).click()
    expect((await (await approved).json()).data.status).toBe('APPROVED')
  } finally { await reviewer.close() }
  const completed = page.waitForResponse(async response => {
    if (!response.url().endsWith('/transfer/plans/' + receipt.planId) || response.request().method() !== 'GET') return false
    return ['APPLIED', 'FAILED'].includes((await response.json()).data?.planStatus)
  }, { timeout: 90000 })
  await page.getByRole('button', { name: '查看送审清单', exact: true }).click()
  const result = (await (await completed).json()).data
  expect(result.planStatus, JSON.stringify(result.execution?.issues || [])).toBe('APPLIED')
  await page.getByRole('dialog', { name: '迁移申请详情' }).locator('.el-dialog__headerbtn').first().click()
  return result.execution.resources
}

function resultRow(resources, key) {
  const row = resources.find(item => item.sourceKey === key)
  expect(row, key).toBeTruthy()
  return row
}

test.afterEach(async ({ page }) => {
  for (const input of await page.locator('input[type="password"]').all()) await input.fill('')
})

test('真实函数复用：相同配置复用，变更后可选择后缀新建或独立版本并保留生产', async ({ page }, testInfo) => {
  const base = process.env.E2E_TRANSFER_BASE_URL
  test.skip(!base, '设置 E2E_TRANSFER_BASE_URL 后运行；会创建独立项目和函数副本')
  test.setTimeout(180000)
  page.setDefaultTimeout(15000)
  const sourceCode = process.env.E2E_TRANSFER_SOURCE_FUNCTION_CODE || 'roundTax'
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.goto(`${base}/#/function`)
  await expect(page.locator('.layout-sidebar, input[autocomplete="username"]').first()).toBeVisible()
  if (page.url().includes('#/login')) {
    await page.locator('input[autocomplete="username"]').fill(process.env.E2E_USERNAME)
    await page.locator('input[autocomplete="current-password"]').fill(process.env.E2E_PASSWORD)
    const response = page.waitForResponse('**/api/auth/console/login')
    await page.locator('button[type="submit"]').click()
    expect((await (await response).json()).success).toBe(true)
  }
  await expect(page.locator('.layout-sidebar')).toBeVisible()
  await page.getByRole('textbox', { name: '函数编码', exact: true }).fill(sourceCode)
  const listResponse = page.waitForResponse(response => {
    const url = new URL(response.url())
    return url.pathname === '/api/rule/function/list' && url.searchParams.get('funcCode') === sourceCode
  })
  await page.getByRole('button', { name: '查询', exact: true }).click()
  // ID 来自当前页面查询返回的记录；没有通过接口创建或修改测试数据。
  const rows = (await (await listResponse).json()).data.records
  const source = rows.find(row => row.funcCode === sourceCode && row.status === 1)
  expect(source).toBeTruthy()
  await expect(page.getByRole('cell', { name: sourceCode, exact: true }).first()).toBeVisible()
  await page.getByRole('button', { name: '离线迁移', exact: true }).first().click()
  await page.locator('.root-type').click()
  await page.getByRole('option', { name: '函数', exact: true }).click()
  await page.getByRole('combobox', { name: '第 1 项导出资源', exact: true }).fill(sourceCode)
  const sourceScope = source.scope === 'GLOBAL' ? '全局' : source.projectName || `项目 ${source.projectId}`
  await page.getByRole('option').filter({ hasText: `${source.funcName || source.funcCode} (${source.funcCode}) · ${sourceScope}` }).first().click()
  const download = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  const filename = testInfo.outputPath('real-function-transfer.zip')
  await (await download).saveAs(filename)

  const preview = async () => {
    const result = nextTransferResult(page, 'PREVIEW')
    await page.getByRole('button', { name: '预览冲突', exact: true }).click()
    return result
  }
  const apply = action => approveImport(page, { action, code: sourceCode })
  const newCode = `reuse_verify_${Date.now()}`
  const newName = `复用策略验收 ${newCode}`
  await page.locator('input[type="file"]').setInputFiles(filename)
  await page.getByText('导入时新建项目', { exact: true }).click()
  await page.getByPlaceholder('新项目编码（可覆盖源编码）').fill(newCode)
  await page.getByPlaceholder('新项目名称（可覆盖源名称）').fill(newName)
  await preview()
  const created = await apply()
  const copiedFunctionId = resultRow(created, `FUNCTION:${source.id}`).targetId
  expect(copiedFunctionId).not.toBe(source.id)

  await page.getByText('导入时新建项目', { exact: true }).click()
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill(newCode)
  await page.getByRole('option', { name: new RegExp(` / ${newCode}$`) }).click()
  const samePreview = await preview()
  expect(samePreview.conflicts.find(item => item.resourceType === 'FUNCTION').conflictType).toBe('IDENTICAL')
  const reused = await apply('仅复用一致版')
  expect(resultRow(reused, `FUNCTION:${source.id}`).status).toBe('REUSED')
  expect(resultRow(reused, `FUNCTION:${source.id}`).targetId).toBe(copiedFunctionId)

  await page.goto(`${base}/#/function`)
  await page.getByRole('textbox', { name: '项目编码', exact: true }).fill(newCode)
  await page.getByRole('textbox', { name: '函数编码', exact: true }).fill(sourceCode)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const functionRow = page.getByRole('row')
    .filter({ has: page.getByRole('cell', { name: newName, exact: true }) })
    .filter({ has: page.getByRole('cell', { name: sourceCode, exact: true }) })
  await expect(functionRow).toHaveCount(1)
  await expect(functionRow).toBeVisible()
  await functionRow.getByRole('button', { name: '编辑', exact: true }).click()
  await page.getByPlaceholder('函数功能说明').fill(`配置差异验收 ${newCode}`)
  const savedDraft = page.waitForResponse(response => new URL(response.url()).pathname === '/api/rule/governance/drafts' && response.request().method() === 'POST')
  await page.getByRole('dialog').getByRole('button', { name: '保存', exact: true }).click()
  const draft = (await (await savedDraft).json()).data
  expect(String(draft.resourceId)).toBe(String(copiedFunctionId))
  await page.getByRole('button', { name: '草稿与审批', exact: true }).click()
  await page.locator(`button[data-review-id="${draft.id}"]`).click()
  await expect(page).toHaveURL(/#\/approval\/\d+/)
  for (const label of ['提交审批', '通过并生效']) {
    await page.getByRole('button', { name: label, exact: true }).click()
    await page.getByRole('textbox', { name: '操作说明', exact: true }).fill('只调整独立验收函数副本的说明')
    await page.getByRole('dialog').getByRole('button', { name: '确认', exact: true }).click()
    await expect(page.getByRole('dialog')).toBeHidden()
  }
  await expect(page.getByRole('button', { name: '通过并生效', exact: true })).toBeHidden()
  await page.goto(`${base}/#/transfer`)
  await page.locator('input[type="file"]').setInputFiles(filename)
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill(newCode)
  await page.getByRole('option', { name: new RegExp(` / ${newCode}$`) }).click()
  const changed = await preview()
  const production = changed.resources.find(item => item.key === 'FUNCTION:' + source.id)
  expect(production.targetId).toBe(copiedFunctionId)
  expect(production.targetSnapshotId).toBeTruthy()
  expect(production.targetDigest).toBeTruthy()
  expect(production.differences.map(item => item.field)).toContain('description')
  await approveImport(page, { action: '仅复用一致版', code: sourceCode, expectIssue: '复用' })
  await page.getByPlaceholder('新建后缀，如 _dev').fill('_reuse_check')
  await preview()
  const suffixed = await apply('另行新增')
  expect(resultRow(suffixed, `FUNCTION:${source.id}`).targetId).not.toBe(copiedFunctionId)
  expect(resultRow(suffixed, `FUNCTION:${source.id}`).status).toBe('CREATED')
  await preview()
  const action = page.getByRole('combobox', { name: sourceCode + ' 迁移操作', exact: true })
  await action.press('ArrowDown')
  await expect(page.getByRole('option', { name: /覆盖/ })).toHaveCount(0)
  await page.getByRole('option', { name: '自动比对', exact: true }).click()
  const updated = await apply()
  const outcome = resultRow(updated, `FUNCTION:${source.id}`)
  expect(outcome.targetId).toBe(copiedFunctionId)
  expect(['REUSED', 'FIXED_CREATED', 'PUBLISHED']).toContain(outcome.status)
  expect(outcome.businessVersion).toBeTruthy()
  expect(String(outcome.businessVersion)).not.toBe(String(production.targetVersion))
  const finalPreview = await preview()
  expect(finalPreview.resources.find(item => item.key === 'FUNCTION:' + source.id)).toMatchObject({
    targetId: copiedFunctionId, targetVersion: production.targetVersion,
    targetSnapshotId: production.targetSnapshotId, targetDigest: production.targetDigest,
  })
  expect(pageErrors).toEqual([])
  console.log(JSON.stringify({ projectCode: newCode, copiedFunctionId,
    suffixedFunctionId: resultRow(suffixed, `FUNCTION:${source.id}`).targetId }))
})

// 显式指定独立验证环境后运行；所有创建与导入操作均通过页面完成。
test('真实离线迁移：全局、已有项目绑定、新建项目均保持明确归属', async ({ page }, testInfo) => {
  const base = process.env.E2E_TRANSFER_BASE_URL
  test.skip(!base, '设置 E2E_TRANSFER_BASE_URL 后执行真实服务验收；会创建一个独立验证项目')
  test.setTimeout(120000)
  page.setDefaultTimeout(15000)
  const pageErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto(`${base}/#/project`)
  await expect(page.locator('.layout-sidebar, input[autocomplete="username"]').first()).toBeVisible()
  if (page.url().includes('#/login')) {
    if (!process.env.E2E_USERNAME || !process.env.E2E_PASSWORD) throw new Error('需要提供本地验证账号')
    await page.locator('input[autocomplete="username"]').fill(process.env.E2E_USERNAME)
    await page.locator('input[autocomplete="current-password"]').fill(process.env.E2E_PASSWORD)
    const loginResponse = page.waitForResponse('**/api/auth/console/login')
    await page.locator('button[type="submit"]').click()
    const login = await (await loginResponse).json()
    if (await page.locator('input[autocomplete="current-password"]').count()) {
      await page.locator('input[autocomplete="current-password"]').fill('').catch(() => {})
    }
    expect(login.success, login.detail).toBe(true)
  }
  await expect(page.locator('.layout-sidebar')).toBeVisible()
  const sourceProject = process.env.E2E_TRANSFER_SOURCE_PROJECT_CODE
  const rows = page.locator('.el-table__body-wrapper tbody tr')
  const row = sourceProject ? rows.filter({ has: page.getByRole('cell', { name: sourceProject, exact: true }) }) : rows.first()
  await expect(row).toBeVisible()
  const projectCode = (await row.locator('td').nth(0).innerText()).trim()
  await row.getByRole('button', { name: '进入', exact: true }).click()
  await expect(page).toHaveURL(/#\/project\/\d+/)
  const sourceId = /#\/project\/(\d+)/.exec(page.url())[1]
  await page.getByRole('button', { name: '离线迁移', exact: true }).first().click()
  await expect(page.getByRole('tab', { name: '配置迁移', exact: true })).toBeVisible()
  await expect(page.getByRole('heading', { name: '离线配置迁移' })).toHaveCount(0)
  await page.locator('.root-type').click()
  await page.getByRole('option', { name: '项目', exact: true }).click()
  await page.getByRole('combobox', { name: '第 1 项导出资源', exact: true }).fill(projectCode)
  await page.getByRole('option', { name: new RegExp(`\\(${projectCode}\\)$`) }).click()
  const downloaded = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  const filename = testInfo.outputPath('real-project-transfer.zip')
  await (await downloaded).saveAs(filename)
  await page.locator('input[type="file"]').setInputFiles(filename)

  const choose = async (label, value) => {
    await page.getByRole('combobox', { name: label, exact: true }).press('ArrowDown')
    await page.getByRole('option', { name: value, exact: true }).click()
  }
  const importFromUi = async () => {
    const previewResponse = nextTransferResult(page, 'PREVIEW')
    await page.getByRole('button', { name: '预览冲突', exact: true }).click()
    const preview = await previewResponse
    expect(preview.conflictCount).toBe(0)
    return resultRow(await approveImport(page), `PROJECT:${sourceId}`)
  }

  await choose('目标范围', '全局')
  const global = await importFromUi()
  expect(String(global.targetId)).toBe('0')
  expect(global.status).toBe('SKIPPED')

  await choose('目标范围', '项目级')
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill(projectCode)
  await page.getByRole('option', { name: new RegExp(` / ${projectCode}$`) }).click()
  const bound = await importFromUi()
  expect(String(bound.targetId)).toBe(String(sourceId))
  expect(bound.status).toBe('BOUND')

  await page.getByText('导入时新建项目', { exact: true }).click()
  const newCode = `transfer_verify_${Date.now()}`
  await page.getByPlaceholder('新项目编码（可覆盖源编码）').fill(newCode)
  await page.getByPlaceholder('新项目名称（可覆盖源名称）').fill('离线迁移独立验收项目')
  const created = await importFromUi()
  expect(Number(created.targetId)).toBeGreaterThan(0)
  expect(String(created.targetId)).not.toBe(String(sourceId))
  expect(created.status).toBe('CREATED')

  await page.getByRole('button', { name: '项目管理', exact: true }).first().click()
  await page.getByRole('textbox', { name: '项目编码', exact: true }).fill(newCode)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect(page.getByRole('cell', { name: newCode, exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('real-new-project.png'), fullPage: true })
  expect(pageErrors).toEqual([])
  console.log(JSON.stringify({ sourceId, createdProjectId: created.targetId, createdProjectCode: newCode }))
})
test('跨部署迁移固定用例并处理第二次导入的同名冲突', async ({ page, browser }, info) => {
  const sourceUrl = process.env.E2E_BASE_URL, targetUrl = process.env.E2E_TRANSFER_TARGET_URL
  test.skip(!process.env.E2E_ISOLATED_OPTIMIZATION || !targetUrl || !sourceUrl, '需要两套独立本地部署')
  expect(new URL(sourceUrl).origin).not.toBe(new URL(targetUrl).origin)
  test.setTimeout(180000)
  const open = async (p, base, username, password) => {
    await p.goto(base + '/#/transfer')
    await p.locator('input[autocomplete="username"]').fill(username)
    await p.locator('input[autocomplete="current-password"]').fill(password)
    await p.locator('button[type="submit"]').click()
    await expect(p.getByRole('heading', { name: '导出配置' })).toBeVisible()
  }
  await open(page, sourceUrl, process.env.E2E_USERNAME, process.env.E2E_PASSWORD)
  const rule = process.env.E2E_TRANSFER_RULE
  await page.getByRole('combobox', { name: '第 1 项导出资源' }).fill(rule)
  await page.getByRole('option').filter({ hasText: rule }).click()
  const download = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  const zip = info.outputPath('source-rule.zip')
  await (await download).saveAs(zip)
  const session = await browser.newContext()
  try {
    const dest = await session.newPage()
    await open(dest, targetUrl, process.env.E2E_TARGET_USERNAME, process.env.E2E_TARGET_PASSWORD)
    const projectCode = process.env.E2E_TRANSFER_PROJECT
    const targetProject = dest.getByRole('combobox', { name: '目标项目', exact: true })
    await targetProject.fill(projectCode)
    await dest.getByRole('option').filter({ hasText: projectCode }).click()
    await dest.locator('input[type="file"]').setInputFiles(zip)
    const preview = async () => {
      const response = nextTransferResult(dest, 'PREVIEW')
      await dest.getByRole('button', { name: '预览冲突', exact: true }).click()
      return response
    }
    const apply = () => approveImport(dest)
    const reviewed = await preview()
    const resource = reviewed.resources.find(r => r.resourceType === 'RULE' && r.resourceCode === rule)
    expect(resource).toBeTruthy()
    const first = await apply()
    const firstId = resultRow(first, resource.key).targetId
    expect(firstId).toBeTruthy()
    expect(String(firstId)).not.toBe(String(resource.sourceResourceId))
    await dest.locator('input[type="file"]').setInputFiles(zip)
    await dest.getByRole('textbox', { name: '新建后缀' }).fill('_verified')
    const repeated = await preview()
    expect(repeated.conflicts.some(item => item.resourceKey === resource.key)).toBe(true)
    const second = await approveImport(dest, { action: '另行新增', code: rule })
    expect(resultRow(second, resource.key).targetId).toBeTruthy()
    expect(resultRow(second, resource.key).targetId).not.toBe(firstId)
  } finally { await session.close() }
})
