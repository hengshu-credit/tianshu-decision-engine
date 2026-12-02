const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const baseUrl = process.env.TRANSFER_DEV_URL || 'http://tianshu.local/index.html'

async function installTransferRoutes(page, projectSet, packagePreview = {}, importResult) {
  const { assertClean } = await installDistRoutes(page, {
    origin: new URL(baseUrl).origin, liveStatic: Boolean(process.env.TRANSFER_DEV_URL),
  })
  const previews = []
  const imports = []
  const exports = []
  const searches = []
  const logRequests = []
  const lineages = []
  let delayNextPreview = null
  let failNextSearch = false
  const tasks = new Map()
  const uploads = new Map()
  // 开发服务器验证也使用相同的 API 契约夹具；页面和交互运行真实 Vue/Element Plus。
  await page.route('**/api/**', async route => {
    const request = route.request()
    const pathname = new URL(request.url()).pathname
    let data
    if (pathname === '/api/auth/console/config') data = { loginEnabled: false }
    else if (pathname === '/api/auth/console/me') data = { username: 'e2e' }
    else if (pathname === '/api/rule/project/list') data = {
      records: [{ id: 7, projectName: '授信项目', projectCode: 'credit' }], total: 1,
    }
    else if (pathname === '/api/rule/resource-versions/RULE/101') data = {
      latestVersionId: '72', versions: [
        { versionId: '72', version: 2, revision: 1, status: 'ACTIVE' },
        { versionId: '71', version: 1, revision: 1, status: 'ACTIVE' },
      ], history: [1, 2].map(version => ({ id: String(70 + version), versionNo: version, revisionNo: 1,
        snapshotJson: JSON.stringify({ modelType: 'TABLE', ruleName: '授信历史 ' + version, modelJson: '{"rules":[]}' }) })),
    }
    else if (pathname === '/api/rule/transfer/resources') {
      const params = Object.fromEntries(new URL(request.url()).searchParams)
      searches.push(params)
      if (failNextSearch) {
        failNextSearch = false
        await route.fulfill({ contentType: 'application/json', body: JSON.stringify({ code: 500, message: '候选服务暂时不可用' }) })
        return
      }
      data = { records: params.nodeType === 'MODEL'
        ? [{ id: 101, displayName: '授信评分 (score)', scope: 'GLOBAL' }]
        : [{ id: 101, displayName: '授信判断 (risk_rule)', scope: 'PROJECT', projectId: 7, projectName: '授信项目', projectCode: 'credit' }], total: 1 }
    }
    else if (pathname === '/api/rule/transfer/logs' && request.method() === 'GET') {
      logRequests.push(Object.fromEntries(new URL(request.url()).searchParams))
      data = { records: [], total: 0 }
    }
    else if (pathname === '/api/rule/lineage/graph' && request.method() === 'GET') {
      const params = Object.fromEntries(new URL(request.url()).searchParams)
      lineages.push(params)
      const startNode = { id: `${params.nodeType}:${params.nodeId}`, type: params.nodeType,
        refId: Number(params.nodeId), code: params.nodeType === 'MODEL' ? 'score' : 'risk_rule',
        label: params.nodeType === 'MODEL' ? '授信评分' : '授信判断' }
      data = { startNode, nodes: [startNode], edges: [] }
    }
    else if (pathname === '/api/rule/transfer/uploads') {
      const id = String(uploads.size + 1)
      uploads.set(id, { size: Number(new URL(request.url()).searchParams.get('size')), chunks: [] })
      data = { uploadId: id, partSize: 1024 * 1024 }
    } else if (pathname.startsWith('/api/rule/transfer/uploads/')) {
      const [, id, index] = /uploads\/(\d+)\/(\d+)$/.exec(pathname)
      uploads.get(id).chunks[Number(index)] = request.postDataBuffer()
      data = null
    } else if (pathname === '/api/rule/transfer/tasks') {
      const task = request.postDataJSON()
      if (task.operation === 'EXPORT') exports.push(task.selection)
      else {
        const upload = uploads.get(task.uploadId)
        expect(Buffer.concat(upload.chunks).length).toBe(upload.size)
        if (task.operation === 'PREVIEW' || task.operation === 'SET_PREVIEW') {
          previews.push(task.options)
          task.wait = delayNextPreview
          delayNextPreview = null
        } else if (!['INSPECT','SET_INSPECT'].includes(task.operation)) imports.push(task.options)
      }
      tasks.set(task.taskId, task)
      data = task.taskId
    } else if (pathname.startsWith('/api/rule/transfer/tasks/')) {
      const task = tasks.get(pathname.split('/')[5])
      if (pathname.endsWith('/download')) {
        expect(task.operation).toBe('EXPORT')
        await route.fulfill({ contentType: 'application/zip', body: Buffer.from('transfer-test-package') })
        return
      }
      if (task.wait && new URL(request.url()).searchParams.get('after') !== '0') await task.wait
      const first = new URL(request.url()).searchParams.get('after') === '0'
      const running = first && Boolean(task.wait)
      data = {
        status: running ? 'RUNNING' : 'SUCCESS',
        actions: [{ id: first ? '1' : '2', progress: first ? 35 : 97, time: Date.now(),
          message: first ? '核对冲突和引用 · ' + '授信资源'.repeat(32) : '保存迁移结果' }],
        result: task.operation === 'PREVIEW'
          ? { packageDigest: 'fixture-digest', conflictCount: 0, roots: ['RULE:101'], resources: [], warnings: [],
            ...(typeof packagePreview === 'function' ? packagePreview(task.options) : packagePreview) }
          : importResult || { status: 'APPLIED', resources: [{ resourceType: 'RULE', action: 'CREATED', targetId: 201 }] },
      }
      if (['INSPECT','SET_INSPECT'].includes(task.operation)) {
        // Older stored receipts have no inventory rows. Resuming them still uses the approval submission endpoint.
        data.result = {}
      } else if (task.operation === 'SET_PREVIEW' || task.operation === 'SET_PLAN_SUBMIT' && typeof projectSet === 'function') {
        data.result = typeof projectSet === 'function' ? projectSet(task) : projectSet
      } else if (task.operation === 'SET_PLAN_SUBMIT') {
        data.status = 'FAILED'
        data.result = { message: '模型发布校验失败：转换函数参数数量应为 5，实际为 7' }
      }
    } else {
      await route.fallback()
      return
    }
    await route.fulfill({ contentType: 'application/json', body: JSON.stringify(platformResponse(data)) })
  })
  return { assertClean, previews, imports, exports, searches, logRequests, lineages, delayPreview(wait) { delayNextPreview = wait }, failSearch() { failNextSearch = true } }
}

async function exportAndUpload(page, testInfo) {
  await page.getByRole('combobox', { name: '第 1 项导出资源', exact: true }).fill('授信')
  await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  const downloaded = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  const file = testInfo.outputPath('transfer.zip')
  await (await downloaded).saveAs(file)
  await page.locator('input[type="file"]').setInputFiles(file)
}

async function chooseScope(page, label) {
  await page.getByRole('combobox', { name: '目标范围', exact: true }).press('ArrowDown')
  await page.getByRole('option', { name: label, exact: true }).click()
}

test('导出前可只读预览所选资源的准确业务版本', async ({ page }) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(baseUrl + '#/transfer')
  const search = page.getByRole('combobox', { name: '第 1 项导出资源', exact: true })
  await search.fill('授信')
  await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  const control = page.locator('.root-version').first()
  await control.getByRole('button', { name: '预览' }).click()
  const dialog = page.getByRole('dialog', { name: '所选版本预览' })
  await expect(dialog).toContainText('授信历史 2')
  await page.keyboard.press('Escape')
  await control.locator('.el-select').click()
  await page.getByRole('option', { name: '指定 v1 · 修订 1' }).click()
  await expect(page.getByText('源环境当前血缘', { exact: true })).toBeVisible()
  await expect(page.getByText(/图中版本来自源环境当前配置/)).toBeVisible()
  await control.getByRole('button', { name: '预览' }).click()
  await expect(dialog).toContainText('授信历史 1')
  await expect(dialog).not.toContainText('授信历史 2')
  expect(fixture.exports).toHaveLength(0)
  fixture.assertClean()
})

for (const width of [1440, 1280, 1024, 760, 560]) {
  test(`${width}px 导出资源输入框保持可用，选择版本和添加移除资源不挤压输入框`, async ({ page }, testInfo) => {
    const fixture = await installTransferRoutes(page)
    await page.setViewportSize({ width, height: 1000 })
    await page.goto(`${baseUrl}#/transfer`)
    const card = page.locator('.transfer-card').first()
    const firstRow = card.locator('.root-row').first()
    const search = page.getByRole('combobox', { name: '第 1 项导出资源', exact: true })
    const expectUsable = async row => {
      const bounds = await row.boundingBox()
      const input = row.locator('.root-resource .el-select')
      await expect(input).toBeVisible()
      const inputBox = await input.boundingBox()
      expect(inputBox.width).toBeGreaterThanOrEqual(Math.min(240, bounds.width))
      for (const control of await row.locator('.root-type, .root-resource, .root-version, .el-button').all()) {
        const box = await control.boundingBox()
        expect(box.x).toBeGreaterThanOrEqual(bounds.x - 1)
        expect(box.x + box.width).toBeLessThanOrEqual(bounds.x + bounds.width + 1)
      }
    }
    await expectUsable(firstRow)
    await search.fill('授信')
    await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
    await expect(firstRow.getByRole('combobox', { name: '资源执行版本' })).toBeVisible()
    await expect(firstRow.locator('.root-version')).toContainText('最新版（当前生产）')
    await expectUsable(firstRow)
    await page.getByRole('button', { name: '添加根资源', exact: true }).click()
    await expect(card.locator('.root-row')).toHaveCount(2)
    await expectUsable(firstRow)
    await expectUsable(card.locator('.root-row').last())
    await page.getByRole('button', { name: '移除第 2 项资源', exact: true }).click()
    await expect(card.locator('.root-row')).toHaveCount(1)
    await firstRow.scrollIntoViewIfNeeded()
    await page.screenshot({ path: testInfo.outputPath(`export-inputs-${width}.png`) })
    const download = page.waitForEvent('download')
    await page.getByRole('button', { name: '生成并下载配置包', exact: true }).click()
    await (await download).saveAs(testInfo.outputPath('responsive-export.zip'))
    expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101 }], includeDependencies: true }])
    fixture.assertClean()
  })
}

test('合集按子包切换血缘，模型发布失败后继续显示原图', async ({ page }) => {
  const projects = ['CreditA', 'CreditB'].map(code => ({
    code, resources: 2, settings: 0, issues: [],
    lineage: { roots: ['MODEL:1'], resources: [
      { key: 'MODEL:1', resourceType: 'MODEL', resourceCode: code, references: [{ path: '/functionId', targetKey: 'FUNCTION:1' }] },
      { key: 'FUNCTION:1', resourceType: 'FUNCTION', resourceCode: code + '_score', references: [] },
    ] },
  }))
  const fixture = await installTransferRoutes(page, { ready: true, digest: 'set-digest', projects })
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'credit.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('set') })
  const update = page.getByRole('checkbox', { name: '更新已有函数方法' })
  await expect(update).not.toBeChecked()
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  const apply = page.getByRole('button', { name: '导入项目合集', exact: true })
  await expect(apply).toBeEnabled()
  await page.getByText('更新已有函数方法', { exact: true }).click()
  await expect(update).toBeChecked()
  await expect(apply).toBeDisabled()
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  const panel = page.locator('.offline-lineage-panel')
  const current = panel.locator('[data-lineage-model-id="CURRENT"]').first()
  await expect(current).toContainText('CreditA')
  await panel.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '选择血缘项目' }) }).click()
  await page.getByRole('option', { name: 'CreditB', exact: true }).click()
  await expect(current).toContainText('CreditB')
  await expect(panel.locator('[data-lineage-model-id="FUNCTION:1"]').first()).toContainText('CreditB_score')
  await apply.click()
  const confirm = page.getByRole('dialog', { name: '确认导入项目合集' })
  await expect(confirm).toContainText('更新预检列出的已有函数方法')
  await confirm.getByRole('button', { name: '确定' }).click()
  await expect(page.locator('.import-options .el-alert')).toContainText('转换函数参数数量应为 5，实际为 7')
  await expect(apply).toBeDisabled()
  await expect(current).toContainText('CreditB')
  expect(fixture.lineages).toEqual([])
  expect(fixture.previews).toEqual([{ updateFunctions: false, setTargets: {} }, { updateFunctions: true, setTargets: {} }])
  expect(fixture.imports).toEqual([fixture.previews[1]])
  fixture.assertClean()
})

test('离线迁移页面展示导出、目标范围和冲突策略流程', async ({ page }) => {
  const { assertClean, logRequests } = await installTransferRoutes(page)
  await page.goto(`${baseUrl}#/transfer`)

  await expect(page.getByRole('tab', { name: '配置迁移', exact: true })).toBeVisible()
  await expect(page.getByRole('heading', { name: '离线配置迁移' })).toHaveCount(0)
  await expect(page.getByText('配置包即时生成')).toBeVisible()
  await expect(page.getByRole('button', { name: '生成并下载配置包' })).toBeVisible()
  await expect(page.getByText('名单记录、日志和账单不会进入配置包。')).toBeVisible()

  await expect(page.getByRole('combobox', { name: '第 1 项导出资源', exact: true })).toBeVisible()
  await page.getByText('导入时新建项目', { exact: true }).click()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toBeVisible()
  await expect(page.getByPlaceholder('新项目名称（可覆盖源名称）')).toBeVisible()
  await expect(page.getByText('导入并发布规则', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '预览冲突', exact: true })).toBeDisabled()
  await expect(page.getByRole('button', { name: '确认导入' })).toBeDisabled()
  await expect(page.locator('.menu-label', { hasText: '离线迁移' })).toBeVisible()
  expect(logRequests).toHaveLength(0)
  await page.getByRole('tab', { name: '迁移日志', exact: true }).click()
  await expect.poll(() => logRequests).toEqual([{ pageNum: '1', pageSize: '20', summaryOnly: 'true' }])
  await page.getByRole('tab', { name: '配置迁移', exact: true }).click()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toBeVisible()
  await assertClean()
})

test('合集首次预检将重复冲突按成员折叠，展开可核对每类问题的数量', async ({ page }) => {
  const message = '目标环境已存在可复用的同编码资源，请确认复用、覆盖或添加后缀'
  const collection = { digest: 'issues', ready: false, projects: [
    { code: 'Credit', resources: 121, settings: 0, issues: [...Array(25).fill(message), '目标环境已存在同编码项目'] },
  ] }
  const fixture = await installTransferRoutes(page, collection)
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'credit.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('set') })
  await page.getByRole('button', { name: '预检项目合集' }).click()
  const problems = page.locator('details.set-issues')
  await expect(problems.getByRole('list')).toBeHidden()
  await problems.getByText('查看预检问题（26 项）', { exact: true }).click()
  await expect(problems.getByRole('listitem')).toHaveText([message + '（25 项）', '目标环境已存在同编码项目'])
  await expect(page.getByRole('button', { name: '导入项目合集' })).toBeDisabled()
  fixture.assertClean()
})

test('项目合集从上次导入记录切换为原项目更新，复核变更后提交并恢复中断的发布', async ({ page }) => {
  const step = { type: 'EXPERIMENT', targetId: '105', actionId: '88', digest: 'target-draft', code: 'CREDIT_ROUTE' }
  const candidate = { sourceKey: 'RULE:1', targetKey: 'RULE:9007199254740995', resourceType: 'RULE',
    resourceCode: 'CREDIT_ADMISSION', targetProjectId: '7', changedFields: ['ruleName'], token: 'credit-review' }
  const fixture = await installTransferRoutes(page, task => {
    const updating = task.options.setTargets.Credit === '7'
    const applied = task.operation === 'SET_PLAN_SUBMIT'
    return { digest: 'set-hash', ready: updating && !applied, applied: applied || !updating, publicationCount: 1,
      projects: [{ code: 'Credit', resources: 22, settings: 2, issues: [], overwriteCandidates: updating ? [candidate] : [] },
        { code: 'Supplier', resources: 10, settings: 0, issues: [], overwriteCandidates: updating ? [{ ...candidate,
          targetKey: 'RULE:103', targetProjectId: '0', resourceCode: 'SUPPLIER_RULE', token: 'supplier-review' }] : [],
          skippedResources: applied ? [{ sourceKey: 'RULE:1', resourceCode: 'SUPPLIER_RULE', reason: '未选择覆盖' }] : [] }], steps: applied ? [step] : [] }
  })
  const project = { id: 7, projectCode: 'CREDIT_LIVE', projectName: '线上授信', status: 1 }
  await page.route('**/api/rule/project/options?*', route => route.fulfill({ json: platformResponse({ records: [project], total: 1 }) }))
  let draftReady = false
  await page.route('**/api/rule/governance/requests/88', route => route.fulfill({ json: platformResponse({
    request: { resourceType: 'EXPERIMENT', resourceId: '105', snapshotDigest: 'target-draft', status: draftReady ? 'APPROVED' : 'EDITING' },
  }) }))
  await page.route('**/api/rule/governance/requests/88/submit', route => route.fulfill({ json: { code: '999999', message: '审批暂未完成' } }))
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'update.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('set') })
  const preview = page.getByRole('button', { name: '预检项目合集', exact: true })
  const apply = page.getByRole('button', { name: '导入项目合集', exact: true })
  await preview.click()
  await expect(page.getByText('项目合集已导入', { exact: true })).toBeVisible()
  await page.locator('.set-target-row').filter({ has: page.getByText('Credit', { exact: true }) })
    .getByText('更新已有项目', { exact: true }).click()
  await expect(apply).toBeDisabled()
  await expect(preview).toBeDisabled()
  await page.getByRole('combobox', { name: 'Credit 目标项目', exact: true }).fill('线上授信')
  await page.getByRole('option', { name: '线上授信 · CREDIT_LIVE' }).click()
  await preview.click()
  await apply.click()
  const confirm = page.getByRole('dialog', { name: '确认导入项目合集' })
  await expect(confirm).toContainText('Credit 更新目标项目 ID 7')
  await expect(confirm).toContainText('Supplier 新建项目')
  await expect(confirm).toContainText('9007199254740995')
  await expect(confirm).toContainText('将执行启用的固定用例并审批发布')
  await expect(confirm).toContainText('已选 0 / 2 项')
  await confirm.getByRole('checkbox', { name: '覆盖 Credit · 规则 · CREDIT_ADMISSION', exact: true }).check()
  await expect(confirm).toContainText('已选 1 / 2 项')
  await confirm.getByRole('button', { name: '确认导入', exact: true }).click()
  await expect(page.locator('.import-options .el-alert')).toContainText('配置已导入，发布未完成')
  await expect(page.locator('.import-options .skipped-resources')).toContainText('SUPPLIER_RULE')
  await expect(page.locator('.import-options .skipped-resources')).toContainText('未选择覆盖')
  await expect(apply).toHaveCount(0)
  draftReady = true
  await page.getByRole('button', { name: '继续验证发布', exact: true }).click()
  await expect(page.getByText('已恢复 1 项发布状态', { exact: true }).first()).toBeVisible()
  expect(fixture.imports).toEqual([{ updateFunctions: false, setTargets: { Credit: '7' },
    setOverwriteSelections: { Credit: { 'RULE:1': 'credit-review' }, Supplier: {} } }])
  expect(fixture.previews).toEqual([{ updateFunctions: false, setTargets: {} }, { updateFunctions: false, setTargets: { Credit: '7' } }])
  fixture.assertClean()
})

test('合集成员的共享函数定义冲突可在预检查看，并由用户选择保留哪个来源', async ({ page }) => {
  const warning = 'Credit 和 Supplier 提供的共享函数 SCORE 定义不同，请只选择一个来源覆盖。'
  const projects = ['Credit', 'Supplier'].map(code => ({
    code, resources: 1, settings: 0, issues: [], overwriteWarnings: [warning],
    overwriteCandidates: [{ sourceKey: 'FUNCTION:1', targetKey: 'FUNCTION:65', targetProjectId: 0,
      resourceType: 'FUNCTION', resourceCode: 'SCORE', token: code, changedFields: ['implMethod'] }],
  }))
  const fixture = await installTransferRoutes(page, task => ({
    projects, digest: 'set-hash', applied: task.operation === 'SET_PLAN_SUBMIT', ready: true,
  }))
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'shared.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('shared') })
  await page.getByRole('button', { name: '预检项目合集' }).click()
  for (const project of projects) {
    const member = page.locator('.set-target-row').filter({ hasText: project.code }).locator('..')
    await expect(member.getByRole('alert')).toContainText(warning)
  }
  await page.getByRole('button', { name: '导入项目合集', exact: true }).click()
  const confirm = page.getByRole('dialog', { name: '确认导入项目合集' })
  await expect(confirm.getByRole('checkbox', { name: '覆盖 Supplier · 函数 · SCORE' })).not.toBeChecked()
  await confirm.getByRole('checkbox', { name: '覆盖 Credit · 函数 · SCORE' }).check()
  await confirm.getByRole('button', { name: '确认导入', exact: true }).click()
  await expect(page.getByRole('status').filter({ hasText: '项目合集已导入' })).toBeVisible()
  expect(fixture.imports[0].setOverwriteSelections).toEqual({ Credit: { 'FUNCTION:1': 'Credit' }, Supplier: {} })
  fixture.assertClean()
})

test('普通包覆盖清单可取消、全选或仅导入新增，窄屏表格独立滚动', async ({ page }) => {
  const candidate = { sourceKey: 'RULE:1', targetKey: 'RULE:9007199254740993', resourceType: 'RULE',
    resourceCode: 'BASE_RULE', changedFields: ['ruleName'], targetProjectId: '0', token: 'private-review-token' }
  const fixture = await installTransferRoutes(page, null, {
    overwriteCandidates: [candidate, { ...candidate, sourceKey: 'RULE:2', targetKey: 'RULE:202', resourceCode: 'FEE_RULE', token: 'other-token' }],
    resources: [{ key: 'RULE:1' }, { key: 'RULE:2' }, { key: 'RULE:3', resourceCode: 'NEW_RULE', resourceType: 'RULE' }],
  })
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'updates.zip', mimeType: 'application/zip', buffer: Buffer.from('updates') })
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  const apply = page.getByRole('button', { name: '确认导入', exact: true }).first()
  await apply.click()
  const dialog = page.getByRole('dialog', { name: '确认导入', exact: true })
  await expect(dialog.getByRole('table')).toContainText('9007199254740993')
  await expect(dialog).not.toContainText('private-review-token')
  await expect(dialog).toContainText('全局')
  await expect(dialog).toContainText('已选 2 / 2 项')
  await dialog.getByRole('button', { name: '取消全选' }).click()
  await expect(dialog).toContainText('已选 0 / 2 项')
  await dialog.getByRole('checkbox', { name: '全选覆盖项' }).check()
  await expect(dialog).toContainText('已选 2 / 2 项')
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  await expect(dialog).toBeHidden()
  expect(fixture.imports).toHaveLength(0)
  await apply.click()
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(dialog.getByRole('separator', { name: '拖拽调整弹窗大小' })).toBeVisible()
  const widths = await dialog.evaluate(element => {
    const body = element.querySelector('.el-dialog__body')
    const table = element.querySelector('.overwrite-table')
    return { body: body.scrollWidth - body.clientWidth, table: table.scrollWidth - table.clientWidth }
  })
  expect(widths.body).toBeLessThanOrEqual(1)
  expect(widths.table).toBeGreaterThan(0)
  await dialog.getByRole('button', { name: '取消全选' }).click()
  await dialog.getByRole('button', { name: '确认导入', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toBeVisible()
  expect(fixture.imports).toMatchObject([{ selectedResourceKeys: ['RULE:1', 'RULE:2', 'RULE:3'], overwriteSelection: {} }])
  expect(fixture.previews[0]).not.toHaveProperty('overwriteSelection')
  fixture.assertClean()
})

test('普通包变量可从同码复用改为逐项覆盖，重新预检后单独授权', async ({ page }) => {
  const variable = { key: 'VARIABLE:1', resourceCode: 'LIMIT', resourceType: 'VARIABLE',
    targetId: '75', reviewable: true, conflictType: 'CONFIG_CONFLICT' }
  const fixture = await installTransferRoutes(page, null, options => {
    const overwrite = options.resourceActions['VARIABLE:1'] === 'OVERWRITE'
    return { roots: [variable.key], resources: [{ ...variable, reused: !overwrite, selectedAction: overwrite ? 'OVERWRITE' : 'REUSE' }],
      overwriteCandidates: overwrite ? [{ sourceKey: variable.key, resourceCode: variable.resourceCode, resourceType: 'VARIABLE',
        targetKey: 'VARIABLE:75', targetProjectId: '0', changedFields: ['defaultValue'], token: 'limit-confirmed' }] : [] }
  })
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'variables.zip', mimeType: 'application/zip', buffer: Buffer.from('variables') })
  await chooseScope(page, '全局')
  const preview = page.getByRole('button', { name: '预览冲突', exact: true })
  const apply = page.getByRole('button', { name: '确认导入', exact: true })
  await preview.click()
  await expect(page.getByText('复用目标 ID 75', { exact: true })).toBeVisible()
  await page.getByRole('combobox', { name: '迁移处理方式' }).press('ArrowDown')
  await page.getByRole('option', { name: '覆盖现有内容', exact: true }).click()
  await expect(apply).toBeDisabled()
  await preview.click()
  await apply.click()
  const dialog = page.getByRole('dialog', { name: '确认导入', exact: true })
  await expect(dialog.getByRole('table')).toContainText('默认值')
  await dialog.getByRole('button', { name: '确认导入', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toBeVisible()
  expect(fixture.imports).toMatchObject([{ resourceActions: { 'VARIABLE:1': 'OVERWRITE' }, overwriteSelection: { 'VARIABLE:1': 'limit-confirmed' } }])
  fixture.assertClean()
})

test('普通包在确认与结果中列出受依赖影响的已勾选项和间接依赖', async ({ page }) => {
  const resources = [
    { key: 'VARIABLE:1', resourceCode: 'LIMIT', resourceType: 'VARIABLE' },
    { key: 'RULE:2', resourceCode: 'REVIEW', resourceType: 'RULE', references: [{ targetKey: 'VARIABLE:1' }] },
    { key: 'EXPERIMENT:3', resourceCode: 'ROUTE', resourceType: 'EXPERIMENT', references: [{ targetKey: 'RULE:2' }] },
  ]
  const overwriteCandidates = resources.slice(0, 2).map(row => ({ sourceKey: row.key, resourceCode: row.resourceCode,
    resourceType: row.resourceType, targetKey: row.resourceType + ':17', targetProjectId: '0', changedFields: ['description'], token: row.key }))
  const fixture = await installTransferRoutes(page, null, { resources, overwriteCandidates }, {
    status: 'APPLIED', resources: resources.map((row, index) => ({ sourceKey: row.key, status: 'SKIPPED',
      message: index === 0 ? '未选择覆盖' : '依赖已跳过：' + resources[index - 1].key })),
  })
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'dependent.zip', mimeType: 'application/zip', buffer: Buffer.from('dependencies') })
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await page.getByRole('button', { name: '确认导入', exact: true }).click()
  const confirm = page.getByRole('dialog', { name: '确认导入', exact: true })
  await confirm.getByRole('checkbox', { name: '覆盖 变量/常量 · LIMIT' }).uncheck()
  const affected = confirm.locator('.skipped-resources')
  await expect(affected).toContainText('预计因依赖跳过（2 项）')
  await expect(affected.getByRole('row').filter({ hasText: 'REVIEW' })).toContainText('已勾选覆盖 · 依赖已跳过：VARIABLE:1')
  await expect(affected.getByRole('row').filter({ hasText: 'ROUTE' })).toContainText('依赖已跳过：RULE:2')
  await confirm.getByRole('button', { name: '确认导入', exact: true }).click()
  const actual = page.getByRole('dialog', { name: '导入结果' }).locator('.skipped-resources')
  await expect(actual).toContainText('实际跳过的资源（3 项）')
  await expect(actual.getByRole('row').filter({ hasText: 'REVIEW' })).toContainText('已勾选覆盖 · 依赖已跳过：VARIABLE:1')
  expect(fixture.imports[0].overwriteSelection).toEqual({ 'RULE:2': 'RULE:2' })
  fixture.assertClean()
})

test('迁移日志按操作、状态与正文组合查询，跨页匹配并能重置', async ({ page }, testInfo) => {
  const { assertClean } = await installTransferRoutes(page)
  const logs = Array.from({ length: 21 }, (_, i) => ({
    id: i + 1, operationType: i === 20 ? 'IMPORT' : 'EXPORT', status: i === 20 ? 'FAILED' : 'SUCCESS',
    operator: i === 20 ? 'reviewer' : 'admin', packageDigest: 'digest-' + i, resourceCount: 1,
    contentJson: i === 20 ? '{"resourceCode":"risk_%"}' : '{}', createTime: '2026-11-20 12:00:00',
  }))
  const queries = []
  await page.route('**/api/rule/transfer/logs?*', async route => {
    const params = Object.fromEntries(new URL(route.request().url()).searchParams)
    queries.push(params)
    const matched = logs.filter(row => (!params.operationType || row.operationType === params.operationType)
      && (!params.status || row.status === params.status)
      && (!params.keyword || [row.operator, row.packageDigest, row.contentJson].some(value => value.includes(params.keyword))))
    const start = (Number(params.pageNum) - 1) * Number(params.pageSize)
    const records = matched.slice(start, start + Number(params.pageSize)).map(row => ({ ...row, contentJson: undefined }))
    await route.fulfill({ json: platformResponse({ records, total: matched.length }) })
  })
  await page.goto(`${baseUrl}#/transfer`)
  await page.getByRole('tab', { name: '迁移日志', exact: true }).click()
  const card = page.locator('.transfer-log-card')
  await expect(card.getByRole('heading', { name: '迁移日志' })).toHaveCount(0)
  await expect(card.getByText('AUDIT LOG')).toHaveCount(0)
  await expect(card.locator('.el-table__body tr')).toHaveCount(20)
  await card.locator('.btn-next').click()
  await expect(card.getByRole('cell', { name: 'reviewer' })).toBeVisible()
  for (const [label, choice] of [['操作类型', '导入'], ['状态', '失败']]) {
    await card.locator('.el-select').filter({ has: page.getByRole('combobox', { name: label, exact: true }) }).click()
    await page.getByRole('option', { name: choice, exact: true }).click()
  }
  const keyword = card.getByRole('textbox', { name: '关键词' })
  await keyword.click()
  await expect(page.getByRole('option', { name: 'reviewer' })).toBeVisible()
  await keyword.fill('risk_%')
  await keyword.press('Enter')
  await expect.poll(() => queries.at(-1)).toMatchObject({ operationType: 'IMPORT', status: 'FAILED', keyword: 'risk_%', pageNum: '1' })
  await expect(card).toContainText('共 1 条')
  await expect(card.getByRole('cell', { name: 'digest-20' })).toBeVisible()
  await card.getByRole('button', { name: '刷新' }).click()
  await expect(card.getByRole('cell', { name: 'reviewer' })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('transfer-log-search.png') })
  await keyword.fill('没有这样的内容')
  await card.getByRole('button', { name: '查询' }).click()
  await expect(card.getByText('暂无匹配的迁移日志')).toBeVisible()
  await card.getByRole('button', { name: '重置' }).click()
  await expect(keyword).toHaveValue('')
  await expect(card).toContainText('共 21 条')
  await expect(card.locator('.el-table__body tr')).toHaveCount(20)
  assertClean()
})

test('离线迁移从下载到绑定项目导入始终使用当前预检选项', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto(`${baseUrl}#/transfer`)
  await exportAndUpload(page, testInfo)
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill('授信')
  await page.getByRole('option', { name: '授信项目 / credit', exact: true }).click()
  const apply = page.getByRole('button', { name: '确认导入', exact: true })
  await expect(apply).toBeDisabled()
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await expect(apply).toBeEnabled()

  await page.getByRole('combobox', { name: '资源冲突策略' }).press('ArrowDown')
  await page.getByRole('option', { name: '覆盖已有配置', exact: true }).click()
  await page.getByText('更新已有函数方法', { exact: true }).click()
  await expect(apply).toBeDisabled()
  await expect(page.getByRole('heading', { name: '导入预检' })).toHaveCount(0)
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await expect(apply).toBeEnabled()
  await apply.click()
  const confirm = page.getByRole('dialog', { name: '确认导入' })
  await expect(confirm).toContainText('所选项目')
  await expect(confirm).toContainText('更新预检列出的已有函数方法')
  await confirm.getByRole('button', { name: '确定', exact: true }).click()
  await expect(confirm).toBeHidden()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toBeVisible()
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101 }], includeDependencies: true }])
  expect(fixture.lineages).toContainEqual({ nodeType: 'RULE', nodeId: '101', direction: 'ALL', maxDepth: '2' })
  expect(fixture.previews).toHaveLength(2)
  expect(fixture.imports).toEqual([fixture.previews[1]])
  expect(fixture.previews[0].updateFunctions).toBe(false)
  expect(fixture.imports[0]).toMatchObject({ targetProjectId: 7, targetScope: 'PROJECT', resourcePolicy: 'OVERWRITE', updateFunctions: true })
  await page.screenshot({ path: testInfo.outputPath('project-import-result.png'), fullPage: true })
  await page.getByRole('dialog', { name: '导入结果' }).getByRole('button', { name: '关闭此对话框' }).click()
  await page.locator('.menu-label', { hasText: '项目管理' }).click()
  await page.locator('.menu-label', { hasText: '离线迁移' }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toBeHidden()
  await page.getByRole('button', { name: '查看导入配置执行日志' }).click()
  const history = page.getByRole('dialog', { name: '导入配置执行日志' })
  await expect(history).toContainText('预检完成')
  await history.getByRole('button', { name: '查看导入结果' }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toContainText('配置已导入')
  await page.getByRole('dialog', { name: '导入结果' }).getByRole('button', { name: '关闭此对话框' }).click()
  await expect(apply).toBeDisabled()
  fixture.assertClean()
})

test('新建项目切换全局后迟到预检不能恢复导入按钮', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(`${baseUrl}#/transfer`)
  await exportAndUpload(page, testInfo)
  await page.getByText('导入时新建项目', { exact: true }).click()
  await page.getByPlaceholder('新项目编码（可覆盖源编码）').fill('new_credit')
  await page.getByPlaceholder('新项目名称（可覆盖源名称）').fill('新授信项目')
  let release
  fixture.delayPreview(new Promise(resolve => { release = resolve }))
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await expect.poll(() => fixture.previews.length).toBe(1)
  await chooseScope(page, '全局')
  release()
  await expect(page.getByRole('button', { name: '查看预览冲突执行日志' })).toBeHidden()
  const apply = page.getByRole('button', { name: '确认导入', exact: true })
  await expect(apply).toBeDisabled()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toBeHidden()
  await expect(page.getByPlaceholder('新项目名称（可覆盖源名称）')).toBeHidden()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toHaveValue('')
  await expect(page.getByPlaceholder('新项目名称（可覆盖源名称）')).toHaveValue('')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await expect(apply).toBeEnabled()
  await apply.click()
  const confirm = page.getByRole('dialog', { name: '确认导入' })
  await expect(confirm).toContainText('全局范围')
  await confirm.getByRole('button', { name: '取消', exact: true }).click()
  expect(fixture.imports).toHaveLength(0)
  await expect(apply).toBeEnabled()
  await apply.click()
  await confirm.getByRole('button', { name: '确定', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toBeVisible()
  expect(fixture.imports).toEqual([fixture.previews[1]])
  expect(fixture.imports[0]).toMatchObject({ targetScope: 'GLOBAL', createProject: false, targetProjectId: null, projectCode: null, projectName: null })
  fixture.assertClean()
})

test('后台预检在切换菜单后继续，返回显示同一进度和顺序日志', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(baseUrl + '#/transfer')
  await exportAndUpload(page, testInfo)
  await chooseScope(page, '全局')
  let finish
  fixture.delayPreview(new Promise(resolve => { finish = resolve }))
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  const action = page.getByRole('button', { name: '查看预览冲突执行日志' })
  await expect(action).toContainText('核对冲突和引用')
  await page.locator('.menu-label', { hasText: '项目管理' }).click()
  await page.waitForURL(/#\/project/)
  await page.locator('.menu-label', { hasText: '离线迁移' }).click()
  await expect(action).toContainText('核对冲突和引用')
  expect(await action.evaluate(el => el.scrollWidth > el.clientWidth && getComputedStyle(el).textOverflow === 'ellipsis')).toBe(true)
  await action.click()
  const log = page.getByRole('dialog', { name: '预览冲突执行日志' })
  await expect(log.locator('li').first()).toContainText('复用已上传的配置包')
  await expect(log.locator('li').last()).toContainText('核对冲突和引用')
  finish()
  await expect(log.locator('li').last()).toContainText('预检完成')
  await page.keyboard.press('Escape')
  await expect(page.getByRole('button', { name: '确认导入', exact: true })).toBeEnabled()
  expect(fixture.previews).toHaveLength(1)
  await fixture.assertClean()
})

test('新建项目与发布策略显示和发送一致', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(`${baseUrl}#/transfer`)
  await exportAndUpload(page, testInfo)
  await page.getByText('导入时新建项目', { exact: true }).click()
  await page.getByPlaceholder('新项目编码（可覆盖源编码）').fill('new_credit')
  await page.getByPlaceholder('新项目名称（可覆盖源名称）').fill('新授信项目')
  await page.getByText('导入并发布规则', { exact: true }).click()
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await page.getByRole('button', { name: '确认导入', exact: true }).click()
  const confirm = page.getByRole('dialog', { name: '确认导入' })
  await expect(confirm).toContainText('新项目「新授信项目」')
  await expect(confirm).toContainText('再审批发布')
  await confirm.getByRole('button', { name: '确定', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '导入结果' })).toContainText('规则已按所选策略发布')
  expect(fixture.imports).toEqual([fixture.previews[0]])
  expect(fixture.imports[0]).toMatchObject({ createProject: true, projectCode: 'new_credit', publishRules: true })
  fixture.assertClean()
})

test('导出按名称选择，重复提示，切换类型后重新选择并提交各自 ID', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(`${baseUrl}#/transfer`)
  const first = page.getByRole('combobox', { name: '第 1 项导出资源', exact: true })
  await first.fill('risk_rule')
  await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  await page.getByRole('button', { name: '添加根资源', exact: true }).click()
  const second = page.getByRole('combobox', { name: '第 2 项导出资源', exact: true })
  await second.fill('授信')
  const secondList = page.locator(`[id="${await second.getAttribute('aria-controls')}"]`)
  await secondList.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  await expect(page.getByText('该资源已添加，请选择其他资源', { exact: true })).toBeVisible()
  await page.getByRole('combobox', { name: '第 2 项资源类型', exact: true }).press('ArrowDown')
  await page.getByRole('option', { name: '模型', exact: true }).click()
  await page.getByRole('button', { name: '生成并下载配置包', exact: true }).click()
  await expect(page.getByText('请为每一行选择要导出的资源', { exact: true })).toBeVisible()
  expect(fixture.exports).toEqual([])
  await second.fill('score')
  await page.getByRole('option', { name: '授信评分 (score) · 全局', exact: true }).click()
  await page.getByText('只迁移所选内容，不带出上游依赖', { exact: true }).click()
  await expect(page.getByRole('checkbox', { name: '只迁移所选内容，不带出上游依赖', exact: true })).toBeChecked()
  const download = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包', exact: true }).click()
  await (await download).saveAs(testInfo.outputPath('multiple-resources.zip'))
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101 }, { resourceType: 'MODEL', resourceId: 101 }], includeDependencies: false }])
  expect(fixture.lineages).toContainEqual({ nodeType: 'RULE', nodeId: '101', direction: 'ALL', maxDepth: '2' })
  expect(fixture.lineages).toContainEqual({ nodeType: 'MODEL', nodeId: '101', direction: 'ALL', maxDepth: '2' })
  expect(fixture.searches).toContainEqual(expect.objectContaining({ nodeType: 'RULE', keyword: 'risk_rule', pageNum: '1', pageSize: '20' }))
  expect(fixture.searches).toContainEqual(expect.objectContaining({ nodeType: 'MODEL', keyword: 'score' }))
  await page.getByRole('button', { name: '移除第 1 项资源', exact: true }).click()
  await expect(page.locator('.root-row')).toHaveCount(1)
  await expect(page.locator('.root-row')).toContainText('授信评分 (score) · 全局')
  fixture.assertClean()
})

test('资源候选加载失败后显示行内说明，再次搜索可恢复', async ({ page }) => {
  const fixture = await installTransferRoutes(page)
  await page.goto(`${baseUrl}#/transfer`)
  fixture.failSearch()
  const select = page.getByRole('combobox', { name: '第 1 项导出资源', exact: true })
  await select.click()
  await expect(page.getByText('候选资源加载失败，请重新展开选择器或搜索重试', { exact: true })).toBeVisible()
  expect(fixture.searches).toHaveLength(1)
  await select.fill('risk_rule')
  await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  await expect(page.locator('.root-error')).toHaveCount(0)
  expect(fixture.searches).toHaveLength(2)
  fixture.assertClean()
})

for (const scheme of ['LIGHT', 'DARK']) {
  test(`${scheme} 全量导入对照保留跨页选择和目标编辑，提交后等待审批`, async ({ page }) => {
    const items = Array.from({ length: 26 }, (_, index) => ({
      key: 'VARIABLE:' + (index + 1), resourceCode: 'v' + (index + 1), resourceName: '变量 ' + (index + 1),
      sourceProjectCode: 'credit', sourceProjectName: '授信项目', resourceType: 'VARIABLE', scope: 'PROJECT',
      subtype: 'INPUT', builtIn: false, sourceVersion: 1, sourceLatest: null, targetVersion: 1, targetId: String(200 + index),
    }))
    await page.addInitScript(value => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ colorScheme: value })), scheme)
    const pending = []
    const fixture = await installTransferRoutes(page, null, { resources: items, selectedResourceKeys: items.map(item => item.key) })
    // The new server first advertises the source inventory, then returns the reviewed selection or its approval receipt.
    const tasks = new Map()
    await page.route('**/api/rule/transfer/tasks**', async route => {
      const url = new URL(route.request().url())
      if (route.request().method() === 'POST') {
        const task = route.request().postDataJSON()
        tasks.set(task.taskId, task)
        await route.fulfill({ json: platformResponse(task.taskId) })
        return
      }
      const task = tasks.get(url.pathname.split('/').at(-1))
      if (!task) return route.fallback()
      let result
      if (task.operation === 'INSPECT') result = { members: [{ code: 'credit', name: '授信项目' }] }
      else if (task.operation === 'PREVIEW') result = { packageDigest: 'a'.repeat(64), resources: items, conflicts: [], associations: [], versionAssociations: [], overwriteCandidates: [] }
      else if (task.operation === 'PLAN_SUBMIT') {
        pending.push(task.options.decisions.rows)
        result = { planStatus: 'PENDING', approvalRequestId: '991', applied: false, resources: task.options.decisions.rows }
      } else throw Error('未知操作 ' + task.operation)
      await route.fulfill({ json: platformResponse({ status: 'SUCCESS', result, actions: [] }) })
    })
    await page.setViewportSize({ width: 1700, height: 920 })
    await page.goto(baseUrl + '#/transfer')
    await page.locator('input[type=file]').setInputFiles({ name:'credit.zip', mimeType:'application/zip', buffer:Buffer.from('credit') })
    await expect(page.locator('.transfer-activity').last()).toContainText('项目清单已读取')
    await chooseScope(page, '全局')
    await page.getByRole('button',{name:'预览冲突',exact:true}).click()
    const dialog=page.getByRole('dialog',{name:'核对导入资源'})
    await expect(dialog).toBeVisible()
    await dialog.getByRole('button',{name:'清空勾选'}).click()
    await expect(dialog.getByRole('button',{name:'提交迁移审批（0）'})).toBeDisabled()
    await dialog.getByRole('checkbox',{name:'勾选 v1',exact:true}).locator('xpath=ancestor::label').click()
    const table=dialog.locator('.review-table')
    const widths=await table.evaluate(el=>{
      const body=el.querySelector('.el-table__body tr')
      return [...el.querySelectorAll('.el-table__header-wrapper tr:last-child th')].map(header=>{
        const key=[...header.classList].find(name=>/^el-table_.*_column_/.test(name))
        const cell=key && body.querySelector('td.'+key)
        return cell ? Math.abs(header.getBoundingClientRect().width-cell.getBoundingClientRect().width) : null
      }).filter(v=>v!==null)
    })
    expect(widths.length).toBeGreaterThanOrEqual(8)
    expect(Math.max(...widths)).toBeLessThanOrEqual(1)
    const header=table.locator('.el-table__header-wrapper')
    const before=await header.boundingBox()
    await table.locator('.el-scrollbar__wrap').evaluate(el=>{el.scrollTop=160})
    expect(Math.abs((await header.boundingBox()).y-before.y)).toBeLessThanOrEqual(1)
    await table.locator('.el-scrollbar__wrap').evaluate(el=>{el.scrollTop=0})
    const codeCell=dialog.locator('[data-review-cell="|VARIABLE:1|targetCode"]')
    await codeCell.dblclick()
    const codeEditor=dialog.locator('.review-table .el-input input[aria-label="编码"]')
    await codeEditor.fill('Preserve_Case'); await codeEditor.press('Enter')
    await expect(codeCell).toHaveText('Preserve_Case')
    await codeCell.dblclick(); await codeEditor.fill('discard'); await codeEditor.press('Escape')
    await expect(codeCell).toHaveText('Preserve_Case')
    await dialog.locator('.el-pagination .btn-next').click()
    await dialog.getByRole('checkbox',{name:'勾选 v26',exact:true}).locator('xpath=ancestor::label').click()
    await dialog.locator('.el-pagination .btn-prev').click()
    await expect(dialog.getByRole('checkbox',{name:'勾选 v1',exact:true})).toBeChecked()
    await expect(codeCell).toHaveText('Preserve_Case')
    await dialog.getByRole('button',{name:'提交迁移审批（2）'}).click()
    await expect(page.getByRole('button',{name:'查看审批申请 991'})).toBeVisible()
    expect(pending[0].map(row=>row.key)).toEqual(['VARIABLE:1','VARIABLE:26'])
    expect(pending[0][0].targetCode).toBe('Preserve_Case')
    expect(fixture.imports).toEqual([])
  })
}
