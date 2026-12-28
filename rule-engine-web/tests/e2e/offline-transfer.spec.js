const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')
const baseUrl = process.env.TRANSFER_DEV_URL || 'http://tianshu.local/index.html'

async function installTransferRoutes(page, projectSet, packagePreview = {}, importResult) {
  const { assertClean } = await installDistRoutes(page, {
    origin: new URL(baseUrl).origin, liveStatic: Boolean(process.env.TRANSFER_DEV_URL),
  })
  const previews = []
  const imports = []
  const submissions = []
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
        } else if (!['INSPECT','SET_INSPECT'].includes(task.operation)) {
          expect(['PLAN_SUBMIT', 'SET_PLAN_SUBMIT']).toContain(task.operation)
          submissions.push({ operation: task.operation, digest: task.digest, file: Buffer.concat(upload.chunks).toString() })
          imports.push(task.options)
        }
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
          ? { packageDigest: 'fixture-digest', conflictCount: 0, roots: ['RULE:101'], resources: [{ key: 'RULE:101', resourceCode: 'risk_rule', resourceType: 'RULE' }], warnings: [],
            ...(typeof packagePreview === 'function' ? packagePreview(task.options) : packagePreview) }
          : importResult || { planStatus: 'PENDING', planId: '33', approvalRequestId: '991' },
      }
      if (['INSPECT','SET_INSPECT'].includes(task.operation)) {
        // Older stored receipts have no inventory rows. Resuming them still uses the approval submission endpoint.
        data.result = {}
      } else if (task.operation === 'SET_PREVIEW') {
        data.result = typeof projectSet === 'function' ? projectSet(task) : projectSet
      } else if (task.operation === 'SET_PLAN_SUBMIT' && !projectSet) {
        data.status = 'FAILED'
        data.result = { message: '模型发布校验失败：转换函数参数数量应为 5，实际为 7' }
      }
    } else {
      await route.fallback()
      return
    }
    await route.fulfill({ contentType: 'application/json', body: JSON.stringify(platformResponse(data)) })
  })
  return { assertClean, previews, imports, submissions, exports, searches, logRequests, lineages, delayPreview(wait) { delayNextPreview = wait }, failSearch() { failNextSearch = true } }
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

const reviewDialog = page => page.getByRole('dialog', { name: '核对导入资源', exact: true })
async function upload(page, name, contents) {
  await page.locator('input[type=file]').setInputFiles({ name, mimeType: 'application/zip', buffer: Buffer.from(contents) })
}
async function returnFromReview(page) {
  await reviewDialog(page).getByRole('button', { name: '返回', exact: true }).click()
}
async function chooseAction(page, code, label) {
  await reviewDialog(page).getByRole('combobox', { name: code + ' 迁移操作', exact: true }).press('ArrowDown')
  await page.getByRole('option', { name: label, exact: true }).click()
}
async function submitReview(page, count) {
  const dialog = reviewDialog(page)
  await dialog.getByRole('button', { name: '提交迁移审批（' + count + '）' }).click()
  await expect(dialog).toBeHidden()
  await expect(page.getByText('迁移方案已提交，等待审批')).toBeVisible()
}

test('跨项目规则同码仅允许另行新增，核对编码和实际送审一致', async ({ page }) => {
  const rule = { key: 'RULE:101', resourceCode: 'risk_rule', resourceName: '授信判断', resourceType: 'RULE',
    conflictType: 'RULE_CODE_CONFLICT', selectedAction: 'SUFFIX', sourceLatest: true }
  const fixture = await installTransferRoutes(page, null, { resources: [rule] })
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'rule.zip', 'copy')
  await page.getByText('导入时新建项目', { exact: true }).click()
  await page.getByLabel('新项目编码').fill('AnotherProject')
  await page.getByLabel('新建后缀').fill('_copy')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  const dialog = reviewDialog(page)
  await expect(dialog.locator('[data-review-cell="|RULE:101|targetCode"]')).toHaveText('risk_rule_copy')
  await expect(dialog).toContainText('另行新增')
  await submitReview(page, 1)
  expect(fixture.imports).toHaveLength(1)
  expect(fixture.imports[0].decisions.rows).toMatchObject([{ key: 'RULE:101', action: 'CREATE', targetCode: 'risk_rule_copy' }])
  fixture.assertClean()
})

test('重下原包不重复导出，大清单分页并保留核对弹窗搜索和勾选', async ({ page }, info) => {
  const resources = Array.from({ length: 150 }, (_, i) => ({
    key: 'VARIABLE:' + (i + 1), resourceType: 'VARIABLE', resourceCode: 'Amount_' + (i + 1),
  }))
  const fixture = await installTransferRoutes(page, null, { roots: [resources[0].key], resources })
  await page.goto(baseUrl + '#/transfer')
  await exportAndUpload(page, info)
  const again = page.waitForEvent('download')
  await page.getByRole('button', { name: '重新下载上次导出包' }).click()
  await (await again).saveAs(info.outputPath('second.zip'))
  expect(fixture.exports).toHaveLength(1)
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  const review = reviewDialog(page)
  await review.getByRole('button', { name: '清空勾选' }).click()
  await review.getByRole('textbox', { name: '搜索迁移资源' }).fill('amount_150')
  await expect(review).toContainText('当前匹配 1 项')
  await review.getByRole('button', { name: '选择全部匹配项' }).click()
  await returnFromReview(page)
  await expect(page.locator('.resource-review-row')).toHaveCount(30)
  await expect(page.getByRole('button', { name: '展开血缘图（150 项）' })).toBeVisible()
  await page.getByRole('button', { name: '核对导入资源', exact: true }).click()
  await expect(review.getByRole('checkbox', { name: '勾选 Amount_150' })).toBeChecked()
  await expect(review.getByRole('textbox', { name: '搜索迁移资源' })).toHaveValue('amount_150')
  await submitReview(page, 1)
  expect(fixture.imports[0].decisions.rows.map(row => row.key)).toEqual(['VARIABLE:150'])
  fixture.assertClean()
})

test('按需携带 SFTP 快照，只向导出任务发送已核对的摘要基线', async ({ page }) => {
  const fixture = await installTransferRoutes(page)
  const digest = 'a'.repeat(64)
  await page.goto(baseUrl + '#/transfer')
  await page.getByRole('combobox', { name: '第 1 项导出资源', exact: true }).fill('授信')
  await page.getByRole('option', { name: '授信判断 (risk_rule) · 授信项目 / credit', exact: true }).click()
  await expect(page.getByRole('checkbox', { name: '携带 SFTP 固定文件快照' })).not.toBeChecked()
  await page.getByText('携带 SFTP 固定文件快照', { exact: true }).click()
  const choose = page.locator('.file-options input[type=file]')
  await choose.setInputFiles({ name: 'baseline.json', mimeType: 'application/json', buffer: Buffer.from('{}') })
  await expect(page.getByText(/摘要清单无效/)).toBeVisible()
  await choose.setInputFiles({ name: 'baseline.json', mimeType: 'application/json',
    buffer: Buffer.from(JSON.stringify({ kind: 'TIANSHU_SFTP_BASELINE_V1', digests: [digest, digest] })) })
  await expect(page.getByText('增量导出 · 已知 1 份文件')).toBeVisible()
  const done = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  await done
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101, versionMode: 'LATEST' }], includeDependencies: true,
    includeSftpFiles: true, sftpBaseline: [digest] }])
  await fixture.assertClean()
})

test('独立 Python 环境导出、检查、补齐和送审时校验基座与依赖摘要', async ({ page }, info) => {
  const fixture = await installTransferRoutes(page)
  const env = { format: 'TIANSHU_PYTHON_ENVIRONMENT_V1', name: '评分环境', profile: 'custom', pythonVersion: '3.12.8',
    requirements: ['numpy>=1.24'], dependencies: ['numpy==1.26.4'], id: 'c'.repeat(64), envDigest: 'a'.repeat(64),
    baseProfileDigest: 'b'.repeat(64), checksum: 'd'.repeat(64) }
  const builds = []
  const approvals = []
  await page.route('**/api/rule/python-environment/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    let data
    if (path.endsWith('/list')) data = [{ ...env, state: 'ACTIVE' }]
    else if (path.endsWith('/build')) {
      builds.push(request.postDataJSON())
      data = { state: 'READY', environment: builds.length === 1
        ? { ...env, dependencies: ['numpy==1.26.3'], envDigest: '0'.repeat(64) }
        : { ...env, envDigest: 'f'.repeat(64) } }
    } else if (path.endsWith('/publication')) {
      approvals.push(path)
      data = { id: '72', status: 'PENDING' }
    } else throw new Error(path)
    await route.fulfill({ json: platformResponse(data) })
  })
  await page.route('**/api/rule/transfer/python/**', async route => {
    if (route.request().method() === 'GET') return route.fulfill({ json: platformResponse(env) })
    expect(route.request().postDataJSON()).toEqual(env)
    const published = approvals.length > 0
    await route.fulfill({ json: platformResponse({ ...env, runtimeEnabled: true, baseCompatible: true,
      missing: published ? [] : env.dependencies,
      candidates: published ? [{ id: env.id, name: env.name, projectId: null, exact: true, extraCount: 0 }] : [],
      availableVersion: published ? env.id : null, availableOwner: null, active: published, projectId: null }) })
  })
  await page.goto(baseUrl + '#/transfer')
  await page.getByRole('tab', { name: 'Python 环境迁移' }).click()
  await page.getByRole('combobox', { name: '已发布环境' }).press('ArrowDown')
  await page.getByRole('option', { name: /评分环境/ }).click()
  const done = page.waitForEvent('download')
  await page.getByRole('button', { name: '下载环境定义' }).click()
  const file = info.outputPath('environment.json')
  await (await done).saveAs(file)
  await page.locator('.environments input[type=file]').setInputFiles(file)
  await page.getByText('核对环境定义及依赖清单', { exact: true }).click()
  await expect(page.locator('.python-setup')).toContainText('numpy==1.26.4')
  expect(builds).toHaveLength(0)
  for (let i = 0; i < 2; i++) {
    await page.getByRole('button', { name: '补齐依赖并构建' }).click()
    await page.getByRole('button', { name: '开始构建' }).click()
    if (!i) {
      await expect(page.getByRole('alert').filter({ hasText: '当前结果不能用于迁移' })).toBeVisible()
      await expect(page.getByRole('button', { name: '提交环境发布审批' })).toHaveCount(0)
    }
  }
  expect(builds[0]).toEqual({ name: env.name, profile: 'custom', requirements: env.requirements,
    pythonVersion: env.pythonVersion, lockedDependencies: env.dependencies, projectId: null })
  await page.getByRole('button', { name: '提交环境发布审批' }).click()
  await expect(page.getByText(/核对申请 72/)).toBeVisible()
  expect(approvals).toEqual(['/api/rule/python-environment/' + env.id + '/publication'])
  await page.getByRole('button', { name: '重新预检', exact: true }).click()
  await expect(page.locator('.python-setup')).toContainText('已匹配发布版本')
  await fixture.assertClean()
})

test('Python 模型迁移按锁定的直接及间接版本构建，复核和送审沿用手选的非默认环境', async ({ page }) => {
  const definition = {
    id: 'c'.repeat(64), envDigest: 'a'.repeat(64), baseProfileDigest: 'b'.repeat(64),
    projectId: '7', name: '评分基座', profile: 'cpu', pythonVersion: '3.12.12',
    requirements: ['bundle>=1'], dependencies: ['bundle==1.0', 'example-weights==1.0', 'tianshu-model==1.0.0'],
    runtimeEnabled: true, baseCompatible: true,
  }
  const built = { id: 'e'.repeat(64), name: '精确重建', projectId: '7', exact: true, extraCount: 0 }
  const alternate = { id: 'd'.repeat(64), name: '兼容环境', projectId: null, exact: false, extraCount: 1 }
  const builds = []
  const approvals = []
  const fixture = await installTransferRoutes(page, null, () => {
    const active = approvals.length > 0
    const pythonEnvironment = { ...definition, active, missing: active ? [] : definition.dependencies,
      candidates: active ? [built, alternate] : [], availableVersion: active ? built.id : null }
    return { roots: ['MODEL:8'], resources: [{ key: 'MODEL:8', resourceType: 'MODEL', resourceCode: 'risk_model',
      resourceName: '授信评分', destinationProjectId: 7, pythonDraftOnly: true, pythonEnvironment }] }
  })
  await page.route('**/api/rule/python-environment/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    let data
    if (url.pathname.endsWith('/build')) {
      builds.push(request.postDataJSON())
      data = { state: 'PENDING', jobId: 'build-7' }
    } else {
      expect(url.searchParams.get('projectId')).toBe('7')
      if (url.pathname.endsWith('/jobs/build-7')) data = { state: 'READY', environment: { ...definition, ...built } }
      else if (url.pathname.endsWith('/' + built.id + '/publication')) data = { id: '72', status: 'EDITING', snapshotDigest: 'env-72' }
      else throw new Error(url.pathname)
    }
    await route.fulfill({ json: platformResponse(data) })
  })
  await page.route('**/api/rule/governance/requests/72/submit', async route => {
    approvals.push(route.request().postDataJSON())
    await route.fulfill({ json: platformResponse({ id: '72', status: 'PENDING' }) })
  })

  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'python.zip', 'source-model')
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill('授信')
  await page.getByRole('option', { name: '授信项目 / credit' }).click()
  await page.getByRole('button', { name: '预览冲突' }).click()
  await page.getByRole('button', { name: '核对导入资源', exact: true }).click()
  const review = reviewDialog(page)
  await review.getByRole('button', { name: '提交迁移审批（1）' }).click()
  await expect(review).toContainText('请选择已发布的 Python 环境')
  expect(fixture.imports).toHaveLength(0)
  await review.getByRole('button', { name: '配置 Python 环境（1）' }).click()
  const dialog = page.getByRole('dialog', { name: '配置 Python 环境', exact: true })
  await dialog.getByText('核对环境定义及依赖清单').click()
  await expect(dialog).toContainText('example-weights==1.0')
  await dialog.getByRole('textbox', { name: '新环境名称' }).fill(built.name)
  await dialog.getByRole('button', { name: '补齐依赖并构建' }).click()
  await page.getByRole('button', { name: '开始构建' }).click()
  await expect(dialog).toContainText('build-7')
  await dialog.getByRole('button', { name: '提交环境发布审批' }).click()
  expect(builds).toEqual([{ name: built.name, projectId: '7', profile: definition.profile, requirements: definition.requirements,
    pythonVersion: definition.pythonVersion, lockedDependencies: definition.dependencies }])
  await expect(dialog).toContainText('核对申请 72')
  expect(approvals).toEqual([expect.objectContaining({ expectedSnapshotDigest: 'env-72' })])
  await dialog.getByRole('button', { name: '重新预检', exact: true }).click()
  await expect(dialog).toContainText('完全匹配')
  await expect(dialog.locator('.el-select')).toContainText(built.name)
  await dialog.getByRole('combobox', { name: '目标 Python 环境' }).press('ArrowDown')
  await page.getByRole('option', { name: /兼容环境/ }).click()
  await expect(dialog.locator('.el-select')).toContainText(alternate.name)
  await dialog.getByRole('button', { name: '返回核对表' }).click()
  await expect(review.getByRole('button', { name: 'risk_model Python 环境' })).toHaveText(alternate.id.slice(0, 12))
  await submitReview(page, 1)
  const rows = [{ key: 'MODEL:8', action: 'CREATE', delivery: 'DRAFT', pythonEnvironmentVersionId: alternate.id }]
  expect(fixture.previews.at(-1).decisions.rows).toMatchObject(rows)
  expect(fixture.imports[0].decisions.rows).toMatchObject(rows)
  expect(fixture.submissions).toEqual([{ operation: 'PLAN_SUBMIT', digest: 'fixture-digest', file: 'source-model' }])
  fixture.assertClean()
})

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
  await page.getByRole('option', { name: '指定业务版本 v1' }).click()
  await expect(page.getByText('源环境当前血缘', { exact: true })).toBeVisible()
  await expect(page.getByText(/图中版本来自源环境当前配置/)).toBeVisible()
  await control.getByRole('button', { name: '预览' }).click()
  await expect(dialog).toContainText('授信历史 1')
  await expect(dialog).not.toContainText('授信历史 2')
  expect(fixture.exports).toHaveLength(0)
  await page.keyboard.press('Escape')
  const download = page.waitForEvent('download')
  await page.getByRole('button', { name: '生成并下载配置包' }).click()
  await download
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101, versionMode: 'FIXED', versionId: '71' }], includeDependencies: true }])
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
    expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101, versionMode: 'LATEST' }], includeDependencies: true }])
    fixture.assertClean()
  })
}

test('合集按子包切换血缘，返回送审核对后继续显示原图', async ({ page }) => {
  const projects = ['CreditA', 'CreditB'].map(code => ({
    code, resources: 2, settings: 0, issues: [], reviewRows: [{ key: 'MODEL:1', resourceCode: code, resourceType: 'MODEL' }],
    lineage: { roots: ['MODEL:1'], resources: [
      { key: 'MODEL:1', resourceType: 'MODEL', resourceCode: code, references: [{ path: '/functionId', targetKey: 'FUNCTION:1' }] },
      { key: 'FUNCTION:1', resourceType: 'FUNCTION', resourceCode: code + '_score', references: [] },
    ] },
  }))
  const fixture = await installTransferRoutes(page, { ready: true, digest: 'set-digest', projects })
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'credit.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('set') })
  const update = page.getByRole('checkbox', { name: '跳过包内固定用例，保留目标环境用例' })
  await expect(update).not.toBeChecked()
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  const apply = page.getByRole('button', { name: '核对导入资源', exact: true })
  await returnFromReview(page)
  await expect(apply).toBeEnabled()
  await page.getByText('跳过包内固定用例，保留目标环境用例', { exact: true }).click()
  await expect(update).toBeChecked()
  await expect(apply).toBeDisabled()
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  await returnFromReview(page)
  const panel = page.locator('.offline-lineage-panel')
  const current = panel.locator('[data-lineage-model-id="CURRENT"]').first()
  await expect(current).toContainText('CreditA')
  await panel.locator('.el-select').filter({ has: page.getByRole('combobox', { name: '选择血缘项目' }) }).click()
  await page.getByRole('option', { name: 'CreditB', exact: true }).click()
  await expect(current).toContainText('CreditB')
  await expect(panel.locator('[data-lineage-model-id="FUNCTION:1"]').first()).toContainText('CreditB_score')
  await apply.click()
  const review = reviewDialog(page)
  await expect(review).toContainText('已选 2 项')
  await review.getByRole('button', { name: '返回', exact: true }).click()
  await expect(current).toContainText('CreditB')
  expect(fixture.lineages).toEqual([])
  expect(fixture.previews.map(options => !!options.skipTestCases)).toEqual([false, true])
  for (const options of fixture.previews) expect(options).not.toHaveProperty('updateFunctions')
  expect(fixture.imports).toHaveLength(0)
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
  await expect(page.getByText('规则默认发布独立版', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '预览冲突', exact: true })).toBeDisabled()
  await expect(page.getByRole('button', { name: '核对导入资源' })).toBeDisabled()
  await expect(page.locator('.menu-label', { hasText: '离线迁移' })).toBeVisible()
  expect(logRequests).toHaveLength(0)
  await page.getByRole('tab', { name: '迁移日志', exact: true }).click()
  await expect.poll(() => logRequests).toEqual([{ pageNum: '1', pageSize: '30', summaryOnly: 'true' }])
  await page.getByRole('tab', { name: '配置迁移', exact: true }).click()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toBeVisible()
  await assertClean()
})

test('合集首次预检将重复冲突按成员折叠，展开可核对每类问题的数量', async ({ page }) => {
  const message = '目标环境已存在可复用的同编码资源，请确认业务版本或另行新增'
  const collection = { digest: 'issues', ready: false, projects: [
    { code: 'Credit', resources: 121, settings: 0, issues: [...Array(25).fill(message), '目标环境已存在同编码项目'] },
  ] }
  const fixture = await installTransferRoutes(page, collection)
  await page.goto(baseUrl + '#/transfer')
  await page.locator('input[type=file]').setInputFiles({ name: 'credit.project-set.zip', mimeType: 'application/zip', buffer: Buffer.from('set') })
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  const problems = page.locator('details.set-issues')
  await expect(problems.getByRole('list')).toBeHidden()
  await problems.getByText('查看预检问题（26 项）', { exact: true }).click()
  await expect(problems.getByRole('listitem')).toHaveText([message + '（25 项）', '目标环境已存在同编码项目'])
  await expect(page.getByRole('button', { name: '核对导入资源' })).toBeDisabled()
  fixture.assertClean()
})

test('合集绑定项目后按成员核对版本，任何权限均无覆盖选项，送审时绑定原包', async ({ page }) => {
  const project = { id: 7, projectCode: 'CREDIT_LIVE', projectName: '线上授信' }
  const fixture = await installTransferRoutes(page, task => {
    const updating = String(task.options.setTargets.Credit) === '7'
    return { digest: 'set-hash', ready: updating, projects: ['Credit', 'Supplier'].map(code => ({
      code, issues: [], reviewRows: !updating ? [] : [{ key: 'RULE:1', resourceType: 'RULE', resourceCode: code,
        targetId: code === 'Credit' ? '9007199254740995' : '103', targetVersion: 3, targetSnapshotId: '201', targetDigest: 'digest-' + code, canOverwriteVersion: code === 'Credit' }],
      overwriteCandidates: [{ sourceKey: 'RULE:1', token: code + '-review' }]
    })) }
  })
  await page.route('**/api/rule/project/options?*', route => route.fulfill({ json: platformResponse({ records: [project], total: 1 }) }))
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'update.project-set.zip', 'set')
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  await page.locator('.set-target-row').filter({ hasText: 'Credit' }).getByText('更新已有项目', { exact: true }).click()
  await expect(page.getByRole('button', { name: '预检项目合集', exact: true })).toBeDisabled()
  await page.getByRole('combobox', { name: 'Credit 目标项目' }).fill('线上授信')
  await page.getByRole('option', { name: '线上授信 · CREDIT_LIVE' }).click()
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  await reviewDialog(page).getByRole('combobox', { name: 'Credit 迁移操作' }).press('ArrowDown')
  await expect(page.getByRole('option', { name: /覆盖/ })).toHaveCount(0)
  await page.getByRole('option', { name: '仅复用一致版', exact: true }).click()
  const supplier = reviewDialog(page).getByRole('combobox', { name: 'Supplier 迁移操作' })
  await supplier.press('ArrowDown')
  await expect(page.getByRole('option', { name: '覆盖指定版本' })).toHaveCount(0)
  await supplier.press('Escape')
  await submitReview(page, 2)
  expect(fixture.imports[0]).toMatchObject({ setTargets: { Credit: '7' }, decisions: { rows: [
    { member: 'Credit', targetId: '9007199254740995', targetVersion: 3, expectedTargetSnapshot: '201', expectedTargetDigest: 'digest-Credit', action: 'REUSE', latest: false },
    { member: 'Supplier', targetId: '103', targetVersion: null, expectedTargetSnapshot: '201', expectedTargetDigest: 'digest-Supplier', action: 'NEW_VERSION', latest: false },
  ] } })
  expect(fixture.imports[0]).not.toHaveProperty('setOverwriteSelections')
  expect(fixture.submissions).toEqual([{ operation: 'SET_PLAN_SUBMIT', digest: 'set-hash', file: 'set' }])
  fixture.assertClean()
})

test('合集成员共享目标函数时可各自绑定不同业务版本，切换勾选不会丢失映射', async ({ page }) => {
  const projects = ['Credit', 'Supplier'].map(code => ({
    code, resources: 1, settings: 0, issues: [], reviewRows: [{
      key: 'FUNCTION:1', resourceCode: 'SCORE', resourceType: 'FUNCTION', targetId: '65', targetVersion: 2,
      targetSnapshotId: '9007199254740993', targetDigest: 'new', destinationProjectId: 0,
    }],
  }))
  const fixture = await installTransferRoutes(page, { projects, digest: 'set-hash', ready: true })
  await page.route('**/api/rule/resource-versions/FUNCTION/65', route => route.fulfill({ json: platformResponse({
    latestVersionId: '9007199254740993', versions: [
      { versionId: '9007199254740993', version: 2, revision: 8, status: 'ACTIVE' },
      { versionId: '9007199254740992', version: 1, revision: 7, status: 'PUBLISHED' },
    ], history: [{ id: '9007199254740993', snapshotDigest: 'new' }, { id: '9007199254740992', snapshotDigest: 'old' }],
  }) }))
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'shared.project-set.zip', 'shared')
  await page.getByRole('button', { name: '预检项目合集', exact: true }).click()
  const review = reviewDialog(page)
  const versions = review.getByRole('combobox', { name: 'SCORE 目标业务版本' })
  await versions.first().press('ArrowDown')
  await page.locator('[id="' + await versions.first().getAttribute('aria-controls') + '"]').getByRole('option', { name: 'v1 · 修订 7' }).click()
  await versions.last().press('ArrowDown')
  await page.locator('[id="' + await versions.last().getAttribute('aria-controls') + '"]').getByRole('option', { name: /v2 · 修订 8/ }).click()
  await expect(review.getByRole('row').filter({ hasText: 'Credit' })).toContainText('v1 · 修订 7')
  await expect(review.getByRole('row').filter({ hasText: 'Supplier' })).toContainText('v2 · 修订 8')
  await review.getByRole('button', { name: '清空勾选' }).click()
  await review.getByRole('checkbox', { name: '勾选 SCORE' }).first().locator('xpath=ancestor::label').click()
  await returnFromReview(page)
  await page.getByRole('button', { name: '核对导入资源', exact: true }).click()
  await expect(review.getByRole('checkbox', { name: '勾选 SCORE' }).last()).not.toBeChecked()
  await review.getByRole('checkbox', { name: '勾选 SCORE' }).last().locator('xpath=ancestor::label').click()
  await submitReview(page, 2)
  expect(fixture.imports[0].decisions.rows).toMatchObject([
    { member: 'Credit', targetId: '65', targetVersion: 1, expectedTargetSnapshot: '9007199254740992', expectedTargetDigest: 'old' },
    { member: 'Supplier', targetId: '65', targetVersion: 2, expectedTargetSnapshot: '9007199254740993', expectedTargetDigest: 'new' },
  ])
  expect(fixture.imports[0]).not.toHaveProperty('setOverwriteSelections')
  fixture.assertClean()
})

test('普通包版本清单可取消、全选或仅导入新增，窄屏表格独立滚动', async ({ page }) => {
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
  const dialog = reviewDialog(page)
  await expect(dialog).toContainText('已选 3 项')
  await expect(dialog).not.toContainText('private-review-token')
  await dialog.getByRole('button', { name: '清空勾选' }).click()
  await expect(dialog.getByRole('button', { name: '提交迁移审批（0）' })).toBeDisabled()
  await dialog.getByRole('button', { name: '选择全部匹配项' }).click()
  await returnFromReview(page)
  expect(fixture.imports).toHaveLength(0)
  await page.getByRole('button', { name: '核对导入资源', exact: true }).click()
  await page.setViewportSize({ width: 390, height: 844 })
  const widths = await dialog.evaluate(el => {
    const body=el.querySelector('.el-dialog__body'), table=el.querySelector('.review-table .el-scrollbar__wrap')
    return { body: body.scrollWidth - body.clientWidth, table: table.scrollWidth - table.clientWidth }
  })
  expect(widths.body).toBeLessThanOrEqual(1)
  expect(widths.table).toBeGreaterThan(0)
  await dialog.getByRole('button', { name: '清空勾选' }).click()
  await dialog.getByRole('checkbox', { name: '勾选 NEW_RULE' }).locator('xpath=ancestor::label').click()
  await submitReview(page, 1)
  expect(fixture.imports[0].decisions.rows.map(row => row.key)).toEqual(['RULE:3'])
  expect(fixture.imports[0]).not.toHaveProperty('overwriteSelection')
  fixture.assertClean()
})

test('混合配置包逐资源列出目标环境复核结论', async ({ page }) => {
  const resources = [
    { key: 'SFTP:1', resourceType: 'SFTP', resourceName: '合同归档', destinationProjectId: 0, environmentChecks: [
      { field: '/password', status: 'BOUND', message: '目标生效配置已保存该凭据' },
      { field: '/knownHosts', status: 'MISSING', message: '目标生效配置标记该凭据为空' }] },
    { key: 'DATABASE:2', resourceType: 'DATABASE', resourceName: '分析库', destinationProjectId: 0,
      environmentChecks: [{ field: '连接地址', status: 'UNKNOWN', message: '需在目标环境核对' }] },
    { key: 'RULE:3', resourceType: 'RULE', resourceName: '普通规则', environmentChecks: [] },
  ]
  const fixture = await installTransferRoutes(page, null, { roots: ['RULE:3'], resources })
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'mixed.zip', 'mixed')
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await returnFromReview(page)
  const panel = page.getByRole('region', { name: '目标环境复核' })
  await expect(panel.getByRole('row').filter({ hasText: '密码' })).toContainText('已绑定')
  await expect(panel.getByRole('row').filter({ hasText: '主机指纹' })).toContainText('确认缺失')
  await expect(panel.getByRole('row').filter({ hasText: '分析库' })).toContainText('无法检查')
  await expect(panel).not.toContainText('普通规则')
  fixture.assertClean()
})

test('普通包手动改选生产资源与业务版本，优先比对历史快照并登记验证后切换', async ({ page }) => {
  const variable = { key: 'VARIABLE:1', resourceCode: 'LIMIT', resourceType: 'VARIABLE', sourceVersion: 3, sourceLatest: true,
    targetId: '75', targetVersion: 2, targetSnapshotId: '123', targetDigest: 'initial', destinationProjectId: 0,
    reviewable: true, conflictType: 'CONFIG_CONFLICT', canOverwriteVersion: true, selectedAction: 'OVERWRITE' }
  const fixture = await installTransferRoutes(page, null, { resources: [variable] })
  await page.route('**/api/rule/transfer/resources?**', route => route.fulfill({ json: platformResponse({
    records: [{ id: '9007199254740993', displayName: '额度 (NEW_LIMIT)', code: 'NEW_LIMIT', label: '额度', scope: 'GLOBAL' }], total: 1,
  }) }))
  await page.route('**/api/rule/resource-versions/VARIABLE/9007199254740993', route => route.fulfill({ json: platformResponse({
    latestVersionId: '9007199254740996', versions: [
      { versionId: '9007199254740996', version: 4, revision: 6, status: 'ACTIVE' },
      { versionId: '9007199254740995', version: 2, revision: 4, status: 'PUBLISHED' },
      { versionId: '9007199254740994', version: 1, revision: 3, status: 'ACTIVE', deleted: true },
    ], history: [{ id: '9007199254740996', snapshotDigest: 'new' }, { id: '9007199254740995', snapshotDigest: 'old' }],
  }) }))
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'variables.zip', 'variables')
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  const review = reviewDialog(page)
  await expect(review.getByRole('checkbox', { name: 'LIMIT 验证后切换' })).toBeDisabled()
  const picker = review.getByRole('combobox', { name: 'LIMIT 目标资源' })
  await picker.fill('NEW_LIMIT')
  await page.getByRole('option', { name: /额度 .*NEW_LIMIT/ }).click()
  await expect(review).toContainText('当前生产 v4')
  await review.getByRole('combobox', { name: 'LIMIT 目标业务版本' }).press('ArrowDown')
  await expect(page.getByRole('option', { name: /v1 ·/ })).toHaveCount(0)
  await page.getByRole('option', { name: /v2 · 修订 4/ }).click()
  await review.getByRole('button', { name: '待复核' }).click()
  const diff = page.getByRole('dialog', { name: '内容比较' })
  await expect(diff).toContainText('9007199254740995')
  await expect(diff).not.toContainText('initial')
  await page.keyboard.press('Escape')
  await review.getByRole('button', { name: '发布独立版', exact: true }).click()
  const intent = review.getByRole('checkbox', { name: 'LIMIT 验证后切换' })
  await expect(intent).not.toBeChecked()
  await intent.locator('xpath=ancestor::label').click()
  await submitReview(page, 1)
  expect(fixture.imports[0]).toMatchObject({ resourceActions: {}, decisions: { rows: [
    { action: 'NEW_VERSION', delivery: 'PUBLISH', latest: true, targetId: '9007199254740993',
      targetVersion: 2, targetCode: 'NEW_LIMIT', targetName: '额度', expectedTargetSnapshot: '9007199254740995', expectedTargetDigest: 'old' },
  ] } })
  expect(fixture.imports[0]).not.toHaveProperty('overwriteSelection')
  fixture.assertClean()
})

test('所选资源依赖未勾选内容时展示服务端问题并保留核对选择', async ({ page }) => {
  const resources = [{ key: 'VARIABLE:1', resourceCode: 'LIMIT', resourceType: 'VARIABLE' }, { key: 'RULE:2', resourceCode: 'REVIEW', resourceType: 'RULE' }]
  const fixture = await installTransferRoutes(page, null, options => ({
    resources, problems: options.decisions?.rows ? [{ member: '', rowId: '|RULE:2', code: 'REVIEW', field: 'association', message: '缺少外部依赖 LIMIT' }] : []
  }))
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'dependent.zip', 'dependency')
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突' }).click()
  const dialog = reviewDialog(page)
  await dialog.getByRole('checkbox', { name: '勾选 LIMIT' }).locator('xpath=ancestor::label').click()
  await dialog.getByRole('button', { name: '提交迁移审批（1）' }).click()
  await expect(dialog).toContainText('缺少外部依赖 LIMIT')
  await expect(dialog.getByRole('checkbox', { name: '勾选 LIMIT' })).not.toBeChecked()
  expect(fixture.imports).toHaveLength(0)
  fixture.assertClean()
})

test('迁移日志按操作、状态与正文组合查询，跨页匹配并能重置', async ({ page }, testInfo) => {
  const { assertClean } = await installTransferRoutes(page)
  const logs = Array.from({ length: 31 }, (_, i) => ({
    id: i + 1, operationType: i === 30 ? 'IMPORT' : 'EXPORT', status: i === 30 ? 'FAILED' : 'SUCCESS',
    operator: i === 30 ? 'reviewer' : 'admin', packageDigest: 'digest-' + i, resourceCount: 1,
    contentJson: i === 30 ? '{"resourceCode":"risk_%"}' : '{}', createTime: '2026-11-20 12:00:00',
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
  await expect(card.locator('.el-table__body tr')).toHaveCount(30)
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
  await expect(card.getByRole('cell', { name: 'digest-30' })).toBeVisible()
  await card.getByRole('button', { name: '刷新' }).click()
  await expect(card.getByRole('cell', { name: 'reviewer' })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('transfer-log-search.png') })
  await keyword.fill('没有这样的内容')
  await card.getByRole('button', { name: '查询' }).click()
  await expect(card.getByText('暂无匹配的迁移日志')).toBeVisible()
  await card.getByRole('button', { name: '重置' }).click()
  await expect(keyword).toHaveValue('')
  await expect(card).toContainText('共 31 条')
  await expect(card.locator('.el-table__body tr')).toHaveCount(30)
  assertClean()
})

test('离线迁移从下载到绑定项目导入始终使用当前预检选项', async ({ page }, testInfo) => {
  const fixture = await installTransferRoutes(page)
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto(`${baseUrl}#/transfer`)
  await exportAndUpload(page, testInfo)
  await page.getByRole('combobox', { name: '目标项目', exact: true }).fill('授信')
  await page.getByRole('option', { name: '授信项目 / credit', exact: true }).click()
  const apply = page.getByRole('button', { name: '核对导入资源', exact: true })
  await expect(apply).toBeDisabled()
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await returnFromReview(page)
  await expect(apply).toBeEnabled()

  await expect(page.getByRole('combobox', { name: '资源冲突策略' })).toHaveCount(0)
  await expect(page.getByRole('checkbox', { name: '预检已有函数方法变更' })).toHaveCount(0)
  await page.getByText('跳过包内固定用例，保留目标环境用例', { exact: true }).click()
  await expect(apply).toBeDisabled()
  await expect(page.getByRole('heading', { name: '导入预检' })).toHaveCount(0)
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await submitReview(page, 1)
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101, versionMode: 'LATEST' }], includeDependencies: true }])
  expect(fixture.lineages).toContainEqual({ nodeType: 'RULE', nodeId: '101', direction: 'ALL', maxDepth: '2' })
  expect(fixture.submissions).toEqual([{ operation: 'PLAN_SUBMIT', digest: 'fixture-digest', file: 'transfer-test-package' }])
  expect(fixture.imports[0]).toMatchObject({ targetProjectId: 7, targetScope: 'PROJECT', resourcePolicy: 'REUSE', skipTestCases: true })
  expect(fixture.imports[0]).not.toHaveProperty('updateFunctions')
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
  const apply = page.getByRole('button', { name: '核对导入资源', exact: true })
  await expect(apply).toBeDisabled()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toBeHidden()
  await expect(page.getByPlaceholder('新项目名称（可覆盖源名称）')).toBeHidden()
  await expect(page.getByPlaceholder('新项目编码（可覆盖源编码）')).toHaveValue('')
  await expect(page.getByPlaceholder('新项目名称（可覆盖源名称）')).toHaveValue('')
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await returnFromReview(page)
  expect(fixture.imports).toHaveLength(0)
  await expect(apply).toBeEnabled()
  await apply.click()
  await submitReview(page, 1)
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
  await returnFromReview(page)
  await page.keyboard.press('Escape')
  await expect(page.getByRole('button', { name: '核对导入资源', exact: true })).toBeEnabled()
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
  await page.getByText('规则默认发布独立版', { exact: true }).click()
  await page.getByRole('button', { name: '预览冲突', exact: true }).click()
  await submitReview(page, 1)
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
  expect(fixture.exports).toEqual([{ roots: [{ resourceType: 'RULE', resourceId: 101, versionMode: 'LATEST' }, { resourceType: 'MODEL', resourceId: 101, versionMode: 'LATEST' }], includeDependencies: false }])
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
  test(`${scheme} 全量导入对照保留跨页选择和目标编辑，提交后等待审批`, async ({ page }, testInfo) => {
    const items = Array.from({ length: 36 }, (_, index) => ({
      key: 'VARIABLE:' + (index + 1), resourceCode: 'v' + (index + 1), resourceName: '变量 ' + (index + 1),
      sourceProjectCode: 'credit', sourceProjectName: '授信项目', resourceType: 'VARIABLE', scope: 'PROJECT',
      subtype: 'INPUT', builtIn: false, sourceVersion: 1, sourceLatest: null, targetVersion: 1, targetId: String(200 + index), targetSnapshotId: String(300 + index), targetDigest: 'digest' + index,
    }))
    await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)), { ...DEFAULT_THEME_CONFIG, colorScheme: scheme })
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
    await page.setViewportSize({ width: 1440, height: 900 })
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
    await expect.poll(() => table.locator('.el-scrollbar__wrap').first().evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await expect(page.locator('html')).toHaveAttribute('data-theme', scheme.toLowerCase())
    const action = dialog.getByRole('combobox', { name: 'v1 迁移操作', exact: true })
    await action.press('ArrowDown')
    const popper = page.locator('[id="' + await action.getAttribute('aria-controls') + '"]')
    await expect(popper.getByRole('option', { name: '仅复用一致版' })).toBeVisible()
    await expect(popper.getByRole('option', { name: /覆盖/ })).toHaveCount(0)
    await page.screenshot({ path: testInfo.outputPath('transfer-review-' + scheme + '.png') })
    await action.press('Escape')
    await expect(popper).toBeHidden()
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
    await expect(dialog.getByRole('checkbox',{name:'勾选 v30',exact:true})).toHaveCount(1)
    await expect(dialog.getByRole('checkbox',{name:'勾选 v36',exact:true})).toHaveCount(0)
    await dialog.locator('.el-pagination .btn-next').click()
    await dialog.getByRole('checkbox',{name:'勾选 v36',exact:true}).locator('xpath=ancestor::label').click()
    await dialog.locator('.el-pagination .btn-prev').click()
    await expect(dialog.getByRole('checkbox',{name:'勾选 v1',exact:true})).toBeChecked()
    await expect(codeCell).toHaveText('Preserve_Case')
    await dialog.getByRole('button',{name:'提交迁移审批（2）'}).click()
    await expect(page.getByRole('button',{name:'查看审批申请 991'})).toBeVisible()
    expect(pending[0].map(row=>row.key)).toEqual(['VARIABLE:1','VARIABLE:36'])
    expect(pending[0][0].targetCode).toBe('Preserve_Case')
    expect(fixture.imports).toEqual([])
  })
}

test('仅有导入权限的申请人重新登录后，从自己的迁移记录核对驳回原因和整包清单', async ({ page }) => {
  const digest = 'a'.repeat(64)
  const summary = { planId: '33', approvalRequestId: '991', planStatus: 'REJECTED', packageName: '项目.zip', packageSize: 123, packageDigest: digest }
  const { assertClean } = await installDistRoutes(page, {
    origin: new URL(baseUrl).origin, liveStatic: Boolean(process.env.TRANSFER_DEV_URL),
    apiData: new Map([
      ['/api/auth/console/config', { loginEnabled: true }],
      ['/api/auth/console/me', { username: 'applicant', permissions: ['transfer:import'] }],
      ['/api/auth/console/preferences/theme', null],
      ['POST /api/rule/console/activity', null],
      ['/api/rule/transfer/logs', { records: [], total: 0 }],
      ['/api/rule/transfer/plans', { records: [summary], total: 1 }],
      ['/api/rule/transfer/plans/33', { ...summary, packageKind: 'PROJECT_SET', reviewComment: '请补充目标数据源',
        packageEntries: [{ member: 'Credit', key: 'RULE:1', resourceName: '申请评分', resourceCode: 'credit_score', selected: true },
          { restricted: true, selected: false, resourceName: '应隐藏的配置名' }] }]
    ])
  })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(baseUrl + '#/transfer')
  await page.getByRole('tab', { name: '迁移日志' }).click()
  await page.getByText('我提交的导入包', { exact: true }).click()
  await page.getByRole('row').filter({ hasText: '项目.zip' }).getByRole('button', { name: '查看' }).click()
  const detail = page.getByRole('dialog', { name: '迁移申请详情' })
  await expect(detail).toContainText('已驳回')
  await expect(detail).toContainText('请补充目标数据源')
  await expect(detail).toContainText('原始 ZIP项目.zip')
  await expect(detail).toContainText(digest)
  const attachment = detail.getByText('查看原始包清单 · 项目.zip', { exact: true })
  await attachment.click()
  await expect(detail).toContainText('已选 1 项，未选 1 项')
  await expect(detail.getByRole('row').filter({ hasText: '受限资源' })).toContainText('未选')
  await expect(detail).not.toContainText('应隐藏的配置名')
  expect(await detail.evaluate(el => {
    const body = el.querySelector('.el-dialog__body')
    return body.scrollWidth - body.clientWidth
  })).toBeLessThanOrEqual(1)
  assertClean()
})

test('复用必须指定已发布版本，服务端判定内容不一致时不能送审', async ({ page }) => {
  const rule = { key: 'RULE:1', resourceType: 'RULE', resourceCode: 'REQ', targetId: '100', targetVersion: 3,
    targetSnapshotId: '9007199254740993', targetDigest: 'target', sourceDigest: 'source' }
  const fixture = await installTransferRoutes(page, null, options => ({
    resources: [rule],
    problems: options.decisions?.rows?.[0]?.action === 'REUSE'
      ? [{ member: '', rowId: '|RULE:1', field: 'targetVersion', code: 'REQ', message: '所选版本内容不一致，不能复用' }] : [],
  }))
  await page.goto(baseUrl + '#/transfer')
  await upload(page, 'conflict.zip', 'conflict')
  await chooseScope(page, '全局')
  await page.getByRole('button', { name: '预览冲突' }).click()
  await chooseAction(page, 'REQ', '仅复用一致版')
  const dialog = reviewDialog(page)
  await dialog.getByRole('button', { name: '提交迁移审批（1）' }).click()
  await expect(dialog).toContainText('所选版本内容不一致，不能复用')
  expect(fixture.imports).toHaveLength(0)
  expect(fixture.previews.at(-1).decisions.rows).toMatchObject([{
    targetId: '100', targetVersion: 3, expectedTargetSnapshot: '9007199254740993', expectedTargetDigest: 'target', action: 'REUSE',
  }])
  await chooseAction(page, 'REQ', '另行新增')
  await submitReview(page, 1)
  expect(fixture.imports[0].decisions.rows).toMatchObject([{
    targetId: null, targetVersion: null, expectedTargetSnapshot: null, expectedTargetDigest: null, action: 'CREATE', targetCode: 'REQ_imported',
  }])
  fixture.assertClean()
})

test('已发布的独立版本须按回执验证、切换，再允许回滚，每一步单独确认', async ({ page }) => {
  const fixture = await installTransferRoutes(page)
  const id = '9007199254740993'
  const item = { resourceType: 'RULE', resourceCode: 'REQ', targetId: '9007199254740995', previousVersion: 1, businessVersion: 3, projectId: '7' }
  const receipt = {
    planId: id, planStatus: 'APPLIED', packageName: 'frozen.zip',
    resources: [
      { key: 'PROJECT:1', resourceType: 'PROJECT', targetId: '7', plannedAction: 'REUSE', plannedVersion: 1 },
      { key: 'RULE:1', resourceType: 'RULE', resourceCode: 'REQ', targetId: item.targetId, plannedAction: 'NEW_VERSION',
        plannedVersion: 1, delivery: 'PUBLISH', latestRequested: true },
    ],
    execution: { resources: [
      { sourceKey: 'PROJECT:1', targetId: '7', status: 'BOUND' },
      { sourceKey: 'RULE:1', targetId: item.targetId, businessVersion: 3, status: 'PUBLISHED' },
    ] },
    production: { state: 'PENDING', count: 1, items: [item] },
  }
  const calls = []
  await page.route('**/api/rule/transfer/plans**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (path === '/api/rule/transfer/plans')
      return route.fulfill({ json: platformResponse({ records: [receipt], total: 1 }) })
    if (request.method() === 'POST') {
      const action = path.split('/').at(-1)
      expect(path).toBe('/api/rule/transfer/plans/' + id + '/' + action)
      calls.push([action, request.postDataJSON()])
      receipt.production.state = { verify: 'VERIFIED', activate: 'ACTIVE', rollback: 'ROLLED_BACK' }[action]
      receipt.production.comment = request.postDataJSON().comment
    } else expect(path).toBe('/api/rule/transfer/plans/' + id)
    await route.fulfill({ json: platformResponse(receipt) })
  })
  await page.goto(baseUrl + '#/transfer')
  await page.getByRole('button', { name: '查看我的申请' }).click()
  await page.getByRole('row').filter({ hasText: 'frozen.zip' }).getByRole('button', { name: '查看' }).click()
  const detail = page.getByRole('dialog', { name: '迁移申请详情' })
  await expect(detail).toContainText('优先对照 v1')
  await expect(detail).toContainText('0 项待核对')
  await expect(detail).not.toContainText('实际版本与计划不符')
  await expect(detail).not.toContainText('未记录实际版本')
  await expect(detail.getByRole('button', { name: '切换生产' })).toHaveCount(0)
  await expect(detail.getByRole('button', { name: '回滚生产' })).toHaveCount(0)
  for (const [label, path, result] of [['确认验证', 'verify', '已验证'], ['切换生产', 'activate', '已切换生产'], ['回滚生产', 'rollback', '已回滚']]) {
    const action = detail.getByRole('button', { name: label, exact: true })
    const dialog = page.getByRole('dialog', { name: label, exact: true })
    const confirm = dialog.getByRole('button', { name: '确认', exact: true })
    const count = calls.length
    await action.click()
    await expect(confirm).toBeDisabled()
    await dialog.getByRole('button', { name: '取消' }).click()
    await expect(dialog).toBeHidden()
    expect(calls).toHaveLength(count)
    await action.click()
    await dialog.getByRole('textbox', { name: '操作说明' }).fill('   ')
    await expect(confirm).toBeDisabled()
    await dialog.getByRole('textbox', { name: '操作说明' }).fill('  回放样例核对通过 · ' + label)
    await confirm.click()
    await expect(dialog).toBeHidden()
    await expect(detail).toContainText(result)
    await expect(action).toHaveCount(0)
    expect(calls).toHaveLength(count + 1)
    expect(calls.at(-1)).toEqual([path, { comment: '回放样例核对通过 · ' + label }])
  }
  fixture.assertClean()
})
