const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')
const { createManagementApiData } = require('./support/managementFixtures.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')

const modules = [['/project', 'PROJECT'], ['/rule', 'RULE'], ['/variable', 'FIELD'], ['/list', 'LIST_LIBRARY'], ['/datasource', 'EXTERNAL_DATASOURCE'], ['/datasource?tab=api', 'EXTERNAL_API'], ['/database', 'DATABASE'], ['/model', 'MODEL'], ['/function', 'FUNCTION'], ['/experiment', 'EXPERIMENT'], ['/billing', 'BILLING_CONFIG']]

test('新建多个草稿后批量提交，失败项可单独重试，重开自动定位审批中', async ({ page }) => {
  const data = createManagementApiData()
  const drafts = []
  const submissions = []
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    const payload = request.postDataJSON()
    const id = 901 + drafts.length
    const draft = { ...payload, id, status: 'EDITING', snapshotDigest: 'digest-' + id, draftSnapshotJson: payload.snapshotJson }
    drafts.push(draft)
    return draft
  })
  data.set('/api/rule/governance/workspaces', ({ url }) => {
    const status = url.searchParams.get('status')
    const records = drafts.filter(draft => status === 'ALL' || draft.status === status)
    return { records, total: records.length }
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.route('**/governance/requests/*/submit', async route => {
    const id = Number(route.request().url().split('/').at(-2))
    const draft = drafts.find(item => item.id === id)
    expect(route.request().postDataJSON().expectedSnapshotDigest).toBe(draft.snapshotDigest)
    const fail = id === 901 && !submissions.includes(id)
    submissions.push(id)
    if (!fail) draft.status = 'PENDING'
    await route.fulfill({ json: fail ? platformResponse(null, 'GOVERNANCE_CONFLICT', '请刷新后重试') : platformResponse(draft) })
  })
  await page.goto('http://tianshu.local/index.html#/project')
  for (const code of ['BatchA', 'BatchB']) {
    await page.getByRole('button', { name: '新建项目', exact: true }).click()
    const form = page.getByRole('dialog', { name: '新建项目' })
    await form.getByRole('textbox', { name: /项目编码$/ }).fill(code)
    await form.getByRole('textbox', { name: /项目名称$/ }).fill(code)
    await form.getByRole('button', { name: '确定' }).click()
    await expect(form).toBeHidden()
  }
  const open = page.getByRole('button', { name: '草稿与审批', exact: true })
  await open.click()
  const drawer = page.getByRole('dialog', { name: '草稿与审批' })
  const batch = drawer.getByRole('button', { name: /批量提交审批/ })
  await expect(batch).toBeDisabled()
  await drawer.locator('thead .el-checkbox').click()
  await expect(batch).toHaveText('批量提交审批（2）')
  await batch.click()
  const confirm = page.getByRole('dialog', { name: '批量提交审批' })
  await expect(confirm).toContainText('BatchA')
  await expect(confirm).toContainText('BatchB')
  await confirm.getByRole('button', { name: '取消' }).click()
  expect(submissions).toEqual([])
  await batch.click()
  await confirm.getByRole('button', { name: '确定' }).click()
  await expect(drawer.getByRole('alert')).toContainText('已提交 1 份，1 份提交失败')
  await expect(drawer.getByRole('alert')).toContainText('BatchA')
  await expect(drawer.locator('tbody tr')).toHaveCount(1)
  await drawer.locator('tbody .el-checkbox').click()
  await batch.click()
  await confirm.getByRole('button', { name: '确定' }).click()
  await expect(drawer.locator('tbody tr')).toHaveCount(2)
  await drawer.locator('.el-drawer__close-btn').click()
  await open.click()
  await expect(drawer.locator('tbody .el-tag')).toHaveText(['审批中', '审批中'])
  await expect(batch).toHaveCount(0)
  expect(submissions).toEqual([901, 902, 901])
  assertClean()
})

test('混合批量发布按每份草稿选择是否设为最新版，首次发布不允许取消', async ({ page }) => {
  const data = createManagementApiData()
  const drafts = [1, 2, 3].map(id => ({
    id, status: 'EDITING', resourceId: id, resourceType: 'PROJECT', action: id === 3 ? 'CREATE' : 'UPDATE',
    baseVersionId: id === 3 ? null : id + 100, snapshotDigest: 'digest-' + id,
    draftSnapshotJson: JSON.stringify({ projectName: '批量项目' + id }),
  }))
  const writes = []
  data.set('/api/rule/governance/workspaces', ({ url }) => {
    const records = drafts.filter(row => row.status === url.searchParams.get('status'))
    return { records, total: records.length }
  })
  for (const draft of drafts) data.set('POST /api/rule/governance/requests/' + draft.id + '/submit', ({ request }) => {
    writes.push(request.postDataJSON())
    draft.status = 'PENDING'
    return draft
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/project')
  await page.getByRole('button', { name: '草稿与审批', exact: true }).click()
  const drawer = page.getByRole('dialog', { name: '草稿与审批' })
  await drawer.locator('thead .el-checkbox').click()
  await drawer.getByRole('button', { name: /批量提交审批/ }).click()
  const dialog = page.getByRole('dialog', { name: '批量提交审批' })
  const choices = dialog.getByRole('checkbox', { name: '设为最新版' })
  await expect(choices).toHaveCount(2)
  await expect(choices.first()).toBeChecked()
  await expect(choices.last()).toBeChecked()
  await dialog.getByText('设为最新版', { exact: true }).last().click()
  await expect(choices.first()).toBeChecked()
  await expect(choices.last()).not.toBeChecked()
  await dialog.getByRole('button', { name: '确定', exact: true }).click()
  await expect.poll(() => writes.length).toBe(3)
  expect(writes.map(row => [row.expectedSnapshotDigest, row.publishMode])).toEqual([
    ['digest-1', undefined], ['digest-2', 'NEW_FIXED'], ['digest-3', undefined],
  ])
  assertClean()
})

test('发布只在保存了可提交草稿后出现，审批中及没有变更时隐藏', async ({ page }) => {
  const data = createManagementApiData()
  let phase = 'APPROVED', draft, preflightValid = false
  data.set('/api/rule/governance/workspaces/states', ({ url }) => url.searchParams.get('ids').split(',').map(resourceId => ({ resourceId, effectiveStatus: 'ACTIVE', requestStatus: phase, action: 'UPDATE', owned: true })))
  data.set('/api/rule/governance/workspaces/PROJECT/1', () => phase === 'EDITING' ? draft : null)
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    const payload = request.postDataJSON()
    expect(payload.resourceType).toBe('PROJECT')
    expect(String(payload.resourceId)).toBe('1')
    phase = 'EDITING'
    draft = { ...payload, id: 991, baseVersionId: 9, status: phase, draftSnapshotJson: payload.snapshotJson, snapshotDigest: 'saved-project' }
    return draft
  })
  data.set('POST /api/rule/governance/requests/991/submit', ({ request }) => {
    expect(request.postDataJSON().expectedSnapshotDigest).toBe('saved-project')
    expect(request.postDataJSON().publishMode).toBe('NEW_FIXED')
    phase = 'PENDING'
    return { ...draft, status: phase }
  })
  data.set('POST /api/rule/governance/requests/991/preflight', () => ({ valid: preflightValid, errors: preflightValid ? [] : [{ message: '依赖资源已停用，请先恢复来源', referencePath: '$.sourceId' }], warnings: [] }))
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/project')
  const row = page.locator('.el-table__body tr').filter({ hasText: 'E2E 项目' }).first()
  await expect(row.locator('.governance-resource-status')).toHaveText('已发布')
  await expect(row.getByRole('button', { name: '发布', exact: true })).toHaveCount(0)
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  const edit = page.getByRole('dialog', { name: '编辑项目', exact: true })
  const name = edit.locator('.el-form-item').filter({ hasText: '项目名称' }).locator('input')
  const original = await name.inputValue()
  await name.fill('临时修改')
  await name.fill(original)
  await edit.getByRole('button', { name: '确定', exact: true }).click()
  await expect(edit).toBeHidden()
  await expect(page.getByText('配置未修改，无需保存', { exact: true })).toBeVisible()
  expect(draft).toBeUndefined()
  await expect(row.getByRole('button', { name: '发布', exact: true })).toHaveCount(0)
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  await name.fill('待审批的新名称')
  await edit.getByRole('button', { name: '确定', exact: true }).click()
  await expect(edit).toBeHidden()
  await expect(row.locator('.governance-resource-status')).toHaveText('已发布·待更新')
  await row.getByRole('button', { name: '发布', exact: true }).click()
  const preflight = page.getByRole('dialog', { name: '发布前检查未通过', exact: true })
  await expect(preflight).toContainText('依赖资源已停用，请先恢复来源')
  await preflight.getByRole('button', { name: '关闭', exact: true }).click()
  preflightValid = true
  await row.getByRole('button', { name: '发布', exact: true }).click()
  const confirm = page.getByRole('dialog', { name: '提交发布审批', exact: true })
  const latest = confirm.getByRole('checkbox', { name: '设为最新版' })
  await expect(latest).toBeChecked()
  await confirm.getByText('设为最新版', { exact: true }).click()
  await expect(latest).not.toBeChecked()
  await expect(confirm).toContainText('保留原最新版')
  await confirm.getByRole('button', { name: '确定', exact: true }).click()
  await expect(row.locator('.governance-resource-status')).toHaveText('已发布·审批中')
  await expect(row.getByRole('button', { name: '发布', exact: true })).toHaveCount(0)
  assertClean()
})

for (const colorScheme of ['LIGHT', 'DARK']) {
  test(`${colorScheme} 十个模块在工具栏右侧查看草稿审批，行内发布与生产变更状态一致`, async ({ page }, testInfo) => {
    test.setTimeout(90000)
    await page.addInitScript(colorScheme => {
      localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ schemaVersion: 1, colorScheme, accentPreset: 'THEME_BLUE', sidebarTheme: 'DARK' }))
      sessionStorage.setItem('tianshu:layout:sidebar', JSON.stringify({ width: 64, lastExpandedWidth: 220 }))
    }, colorScheme)
    const data = createDocsApiData()
    data.set('/api/rule/governance/workspaces/states', ({ url }) => url.searchParams.get('ids').split(',').map(resourceId => ({ resourceId, effectiveStatus: 'ACTIVE', hasEffectiveVersion: true, requestStatus: 'PENDING', action: 'UPDATE', owned: true })))
    data.set('/api/rule/governance/workspaces', ({ url }) => {
      const resourceType = url.searchParams.get('resourceType') || 'VARIABLE'
      const statuses = url.searchParams.get('status') === 'ALL' ? ['EDITING', 'PENDING', 'APPROVED', 'REJECTED'] : [url.searchParams.get('status')]
      return { records: statuses.map((status, index) => ({ id: 991 + index, requestNo: '申请-' + status, resourceType, resourceId: 7, status, action: 'UPDATE', applicant: 'e2e', reviewComment: status === 'REJECTED' ? '请补充配置' : '' })), total: statuses.length }
    })
    const { requests, assertClean } = await installDistRoutes(page, { apiData: data })
    await page.setViewportSize({ width: 1280, height: 900 })
    for (const [route, resourceType] of modules) {
      await page.goto('http://tianshu.local/index.html#' + route)
      await expect(page.locator(`.workspace-tab[data-tab="${route}"]`)).toHaveClass(/is-active/)
      const toolbar = page.locator('.uiue-filter-toolbar:visible, .tab-filter-row:visible').filter({ has: page.getByRole('button', { name: '草稿与审批', exact: true }) }).first()
      await expect(toolbar).toBeVisible()
      await expect(page.locator('.workspace-release-bar')).toHaveCount(0)
      const row = page.locator('.el-table:visible .el-table__body tr').filter({ has: page.locator('.governance-resource-status') }).first()
      await expect(row).toContainText('审批中')
      await expect(row.getByRole('button', { name: '发布', exact: true })).toHaveCount(0)
      await toolbar.getByRole('button', { name: '草稿与审批', exact: true }).click()
      const drawer = page.getByRole('dialog', { name: '草稿与审批', exact: true })
      await expect(drawer).toBeVisible()
      for (const name of ['审批中', '已通过', '已驳回', '全部状态']) {
        await drawer.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '审批状态' }) }).click()
        await page.getByRole('option', { name, exact: true }).click()
        if (name === '全部状态') await expect(drawer.locator('.el-table__body tr')).toHaveCount(4)
        else await expect(drawer.locator('.el-table__body')).toContainText(name)
      }
      const query = new URL(requests.filter(item => new URL(item.url).pathname === '/api/rule/governance/workspaces').at(-1).url).searchParams
      expect(resourceType === 'FIELD' ? query.get('tab') : query.get('resourceType')).toBe(resourceType)
      await drawer.locator('.el-drawer__close-btn').click()
      await expect(drawer).toBeHidden()
    }
    await page.setViewportSize({ width: 560, height: 800 })
    await page.getByRole('button', { name: '草稿与审批', exact: true }).click()
    await expect(page.getByRole('dialog', { name: '草稿与审批', exact: true })).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1)
    await page.screenshot({ path: testInfo.outputPath('publication-' + colorScheme + '-narrow.png'), fullPage: true })
    assertClean()
  })
}
test('审批列表拆列展示，行内处理留在原页签，详情审批返回来源页', async ({ page }) => {
  const data = createManagementApiData()
  const drafts = []
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  data.set('POST /api/rule/governance/drafts', ({ request }) => {
    const payload = request.postDataJSON()
    const id = 901 + drafts.length
    const draft = { ...payload, id, requestNo: 'GOV-' + id, status: 'EDITING', applicant: 'e2e',
      draftSnapshotJson: payload.snapshotJson, snapshotDigest: 'digest-' + id }
    drafts.push(draft)
    expect(draft.resourceType).toBe('PROJECT')
    return draft
  })
  for (const id of [901, 902, 903, 904]) {
    for (const [action, status] of Object.entries({ submit: 'PENDING', approve: 'APPROVED', reject: 'REJECTED', cancel: 'CANCELLED' })) {
      data.set('POST /api/rule/governance/requests/' + id + '/' + action, ({ request }) => {
        const draft = drafts.find(item => item.id === id)
        if (action === 'submit') expect(request.postDataJSON().expectedSnapshotDigest).toBe(draft.snapshotDigest)
        if (action === 'reject') expect(request.postDataJSON().comment).toBe('请补充项目说明')
        draft.status = status
        return draft
      })
    }
  }
  data.set('/api/rule/governance/requests/904', () => ({
    request: drafts.find(draft => draft.id === 904), diff: { fields: [] }, versions: [], events: [], dependencies: [],
  }))
  data.set('/api/rule/governance/requests', ({ url }) => {
    const status = url.searchParams.get('taskScope') === 'PENDING' ? 'PENDING' : url.searchParams.get('status')
    const records = drafts.filter(item => !status || item.status === status)
    return { records, total: records.length }
  })
  data.set('/api/rule/governance/requests/summary', () => ({
    pendingCount: drafts.filter(item => item.status === 'PENDING').length,
    myDraftCount: drafts.filter(item => item.status === 'EDITING').length, myRequestCount: drafts.length,
    completedCount: drafts.filter(item => ['APPROVED', 'REJECTED', 'CANCELLED'].includes(item.status)).length,
  }))
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData: data })
  await page.goto(origin + '/#/project')
  for (const name of ['ApprovalA', 'ApprovalB', 'ApprovalC', 'ApprovalD']) {
    await page.getByRole('button', { name: '新建项目', exact: true }).click()
    const form = page.getByRole('dialog', { name: '新建项目' })
    await form.getByRole('textbox', { name: /项目编码$/ }).fill(name)
    await form.getByRole('textbox', { name: /项目名称$/ }).fill('验收项目 ' + name)
    await form.getByRole('button', { name: '确定' }).click()
    await expect(form).toBeHidden()
  }

  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '审批管理', exact: true }).click()
  for (const [i, label, title] of [[0, '通过', '通过并立即生效'], [1, '驳回', '驳回申请'], [2, '取消', '删除新增草稿']]) {
    await page.getByRole('tab', { name: '我的草稿', exact: true }).click()
    const draft = drafts[i]
    const row = page.getByRole('row').filter({ hasText: draft.requestNo })
    await expect(row.getByRole('cell', { name: draft.requestNo, exact: true })).toBeVisible()
    const project = JSON.parse(draft.draftSnapshotJson)
    await expect(row.getByRole('cell').nth(0)).toHaveText('项目级')
    await expect(row.getByRole('cell').nth(1)).toHaveText(project.projectCode)
    await expect(row.getByRole('cell').nth(2)).toHaveText(project.projectName)
    await expect(row.getByRole('cell').nth(3)).toHaveText(project.projectCode)
    await expect(row.getByRole('cell').nth(4)).toHaveText(project.projectName)
    if (label !== '取消') {
      await row.getByRole('button', { name: '提交', exact: true }).click()
      await page.getByRole('dialog', { name: '提交审批' }).getByRole('button', { name: '确认' }).click()
      await expect(row).toHaveCount(0)
      await page.getByRole('tab', { name: '待处理', exact: true }).click()
      await expect(row.getByRole('button', { name: '取消', exact: true })).toHaveCount(0)
    }
    await row.getByRole('button', { name: label, exact: true }).click()
    const dialog = page.getByRole('dialog', { name: title })
    await expect(dialog).toContainText(draft.requestNo)
    if (label === '驳回') {
      await dialog.getByRole('button', { name: '确认' }).click()
      await expect(page.getByText('请填写驳回原因')).toBeVisible()
      await dialog.getByRole('textbox').fill('请补充项目说明')
    }
    await dialog.getByRole('button', { name: '确认' }).click()
    await expect(page).toHaveURL(/#\/approval$/)
    await expect(row).toHaveCount(0)
    await expect(page.getByRole('tab', { selected: true })).toHaveAccessibleName(label === '取消' ? '我的草稿' : '待处理')
  }
  await page.getByRole('tab', { name: '我的草稿', exact: true }).click()
  const last = page.getByRole('row').filter({ hasText: 'GOV-904' })
  await last.getByRole('button', { name: '查看' }).click()
  await expect(page).toHaveURL(/#\/approval\/904$/)
  await page.getByRole('button', { name: '提交审批', exact: true }).click()
  await page.getByRole('dialog', { name: '提交审批' }).getByRole('button', { name: '确认' }).click()
  await page.getByRole('button', { name: '通过并生效', exact: true }).click()
  await page.getByRole('dialog', { name: '通过并立即生效' }).getByRole('button', { name: '确认' }).click()
  await expect(page).toHaveURL(/#\/approval$/)
  await expect(page.getByRole('tab', { name: '我的草稿', exact: true })).toHaveAttribute('aria-selected', 'true')
  await expect(last).toHaveCount(0)
  expect(drafts.map(item => item.status)).toEqual(['APPROVED', 'REJECTED', 'CANCELLED', 'APPROVED'])
  assertClean()
})
