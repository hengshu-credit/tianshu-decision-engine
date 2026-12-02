const fs = require('node:fs')
const assert = require('node:assert/strict')
const path = require('node:path')
const { createRequire } = require('node:module')
const requireUi = createRequire(path.resolve(__dirname, '../../rule-engine-web/package.json'))
const { chromium, expect } = requireUi('@playwright/test')
const { installDistRoutes } = require('../../rule-engine-web/tests/e2e/support/distRoutes.cjs')
const { withTestExecutionIdentity } = require('../../rule-engine-web/tests/e2e/support/testExecutionFixtures.cjs')
const { platformResponse } = require('../../rule-engine-web/tests/e2e/support/platformResponse.cjs')
const { createDocsApiData } = require('../../rule-engine-web/tests/e2e/support/docsFixtures.cjs')
const { screenshotRoot, screenshotViewport, captureFileName, referencedScreenshots } = require('./screenshot-files.cjs')
const root = path.resolve(__dirname, '../..')
const { recordCapture } = require('./capture-manifest.cjs')
const fixturePages = new Set([
  '18-dashboard', '19-theme-presets', '19-theme-dark', '19-theme-custom', '19-theme-top',
  '21-approval', '22-transfer', '23-account', '03-data-object', '08-rule-release-preflight'
].map(name => `project-usage-${name}.png`))
const publishedScreenshots = new Set([...referencedScreenshots()].filter(name =>
  fixturePages.has(name) || /^project-usage-(designer-|rule-.*-trace\.png$)/.test(name)))
const examples = JSON.parse(fs.readFileSync(path.join(root, 'rule-engine-core/target/docs/executed-examples.json'), 'utf8'))
for (const example of examples) assert.deepEqual(example.execution.result, example.expectedOutput, example.ruleCode)
const output = fs.mkdtempSync(path.join(root, 'rule-engine-core/target/docs/gallery-'))
const captures = []

function fixtures(example) {
  const data = createDocsApiData()
  const scoreVariable = { id: 15, projectId: 1, varCode: 'totalScore', scriptName: 'totalScore', varLabel: '核验总分', varType: 'NUMBER', varSource: 'INPUT', status: 1 }
  const vars = data.get('/api/rule/variable/project/1')
  if (Array.isArray(vars)) vars.push(scoreVariable)
  for (const variable of vars || []) data.set(`/api/rule/variable/picker-versions/${variable.id}`, [])
  if (example) {
    data.set(`/api/rule/definition/${example.id}`, example)
    data.set(`/api/rule/definition/content/${example.id}`, { definitionId: example.id, modelJson: example.modelJson, scriptMode: example.slug === 'script' ? 'script' : 'visual' })
    const revision = { id: 2000 + example.id, definitionId: example.id, revisionNo: 1, state: 'DRAFT', lockVersion: example.lockVersion || 0, modelJson: example.modelJson }
    data.set(`/api/rule/definition/${example.id}/revisions`, [revision])
    data.set(`/api/rule/definition/${example.id}/revisions/${revision.id}`, revision)
    data.set(`/api/rule/definition/versions/${example.id}`, [])
    data.set(`/api/rule/definition/${example.id}/api-scenarios`, [])
    if (['tree', 'flow'].includes(example.slug)) {
      data.set(`POST /api/rule/definition/${example.id}/designer/drafts`, ({ request }) => {
        const { modelJson } = request.postDataJSON()
        const saved = JSON.parse(modelJson)
        const original = JSON.parse(example.modelJson)
        // The traces use the compiled example; only carry the saved canvas positions across.
        const positions = new Map(saved.nodes.map(node => [node.id, [node.x, node.y]]))
        assert.deepEqual([...positions.keys()].sort(), original.nodes.map(node => node.id).sort())
        for (const node of original.nodes) [node.x, node.y] = positions.get(node.id)
        example.modelJson = JSON.stringify(original)
        example.lockVersion = revision.lockVersion + 1
        Object.assign(revision, { lockVersion: example.lockVersion, modelJson })
        return { revision, issues: [] }
      })
    }
    const fields = Object.entries(example.params).map(([code, value]) => ({ fieldName: code, scriptName: code, fieldType: typeof value === 'number' ? 'NUMBER' : 'STRING', defaultValue: String(value) }))
    const selected = { ...example, status: 1, currentVersion: 1, inputFields: fields, outputFields: [] }
    data.set('/api/rule/definition/list', { records: [selected], total: 1 })
    data.set('/api/rule/definition/project-list/1', { records: [selected], total: 1 })
    data.set(`/api/rule/definition/detail/${example.id}`, selected)
    data.set(`/api/rule/definition/inputFields/${example.id}`, fields)
    data.set(`/api/rule/definition/outputFields/${example.id}`, [])
    data.set('POST /api/rule/test-schema', withTestExecutionIdentity({
      inputs: fields.map(field => ({ ...field, code: field.fieldName, valueType: field.fieldType })),
      outputs: [], sampleParams: example.params, modelJson: example.modelJson, diagnostics: []
    }))
    data.set(`POST /api/rule/definition/${example.id}/api-scenarios/execute-validated`, async context => {
      const body = context.request.postDataJSON()
      assert.deepEqual(JSON.parse(body.requestJson).params, example.params, 'UI inputs must match the executed example')
      assert.equal(body.executionSource.sourceId, String(2000 + example.id), 'UI must execute the selected revision')
      const execution = await withTestExecutionIdentity(example.execution)(context)
      return { execution, responseJson: JSON.stringify(platformResponse(execution)), validation: { status: 'NOT_CONFIGURED' } }
    })
  }
  data.set('/api/rule/console/accounts', [
    { id: 1, username: 'strategy_editor', displayName: '策略配置员', roleCodes: ['STRATEGY_EDITOR'], effectivePermissions: ['rule:view', 'rule:edit', 'field:view'], status: 1 },
    { id: 2, username: 'risk_reviewer', displayName: '风险审核员', roleCodes: ['RISK_REVIEWER'], effectivePermissions: ['rule:view', 'approval:view', 'approval:approve'], status: 1 }
  ])
  data.set('/api/rule/console/roles', [
    { id: 1, roleCode: 'STRATEGY_EDITOR', roleName: '策略配置', permissions: ['rule:view', 'rule:edit', 'field:view'], status: 1 },
    { id: 2, roleCode: 'RISK_REVIEWER', roleName: '风险审核', permissions: ['rule:view', 'approval:view', 'approval:approve'], status: 1 }
  ])
  data.set('/api/rule/console/permissions', [])
  data.set('/api/rule/governance/requests', { records: [{ id: 1, resourceId: 101, requestNo: 'DEMO-20260930-001', resourceType: 'RULE', action: 'UPDATE', status: 'PENDING', applicant: 'strategy_editor', submitTime: '2026-09-30 10:00:00', submittedSnapshotJson: JSON.stringify({ ruleName: '人脸阈值决策表', ruleCode: 'face_threshold_table' }) }], total: 1 })
  data.set('/api/rule/governance/requests/summary', { pendingCount: 1, myDraftCount: 0, myRequestCount: 1, completedCount: 0 })
  return data
}

async function main() {
  const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL })
  try {
    const capture = async (name, route, action, example) => {
      const fileName = captureFileName(name)
      if (!publishedScreenshots.has(fileName)) return
      const page = await browser.newPage({ viewport: screenshotViewport, deviceScaleFactor: 1 })
      const data = fixtures(example)
      const checks = await installDistRoutes(page, { apiData: data })
      try {
        await page.goto(`http://tianshu.local/index.html#${route}`)
        await expect(page.locator('#app').first()).not.toBeEmpty()
        if (action) await action(page)
        await expect(page.locator('.el-loading-mask:visible')).toHaveCount(0)
        await expect(page.locator('.el-message:visible')).toHaveCount(0)
        await page.waitForTimeout(900)
        checks.assertClean()
        await page.screenshot({ path: path.join(output, fileName), animations: 'disabled' })
        captures.push(fileName)
        console.log(`CAPTURE ${name}`)
      } catch (error) {
        await page.screenshot({ path: path.join(root, 'rule-engine-core/target/docs/failed.png') })
        fs.writeFileSync(path.join(root, 'rule-engine-core/target/docs/failed.txt'), await page.locator('body').innerText())
        console.error(checks.unmatchedRequests, checks.pageErrors)
        throw error
      } finally { await page.close() }
    }
    for (const [name, route] of [['dashboard', '/dashboard'], ['transfer', '/transfer'],
      ['account', '/account'], ['approval', '/approval']]) await capture(name, route)
    await capture('data-object', '/variable', async page => {
      await page.getByRole('tab', { name: '数据对象', exact: true }).click()
      await page.getByRole('button', { name: '展开或收起 FaceVerifyRequest' }).click()
      await expect(page.getByText('deviceId', { exact: true }).first()).toBeVisible()
    })
    await capture('08-rule-release-preflight', '/rule/101', async page => {
      await page.getByTestId('preflight').click()
      await expect(page.getByText('可继续', { exact: true })).toBeVisible()
    })
    const openTheme = async page => {
      await page.locator('.layout-account-trigger').click()
      await page.locator('[data-account-command="theme"]').click()
      await expect(page.getByRole('dialog', { name: '主题设置' })).toBeVisible()
    }
    await capture('theme-light', '/dashboard', openTheme)
    await capture('theme-dark', '/dashboard', async page => {
      await openTheme(page)
      await page.locator('[data-theme-scheme="DARK"]').click()
      await page.locator('[data-accent="LIQUID_PURPLE_GRADIENT"]').click()
    })
    await capture('theme-custom', '/dashboard', async page => {
      await openTheme(page)
      await page.locator('[data-accent-mode="CUSTOM_GRADIENT"]').click()
      await page.locator('[data-gradient-count="3"]').click()
      await page.locator('[data-gradient-type="RADIAL"]').click()
    })
    await capture('theme-top', '/dashboard', async page => {
      await openTheme(page)
      await page.locator('[data-navigation-layout="TOP"]').click()
      await page.locator('[data-action="save"]').click()
      await page.reload()
      await expect(page.locator('.top-navigation__menu')).toBeVisible()
    })
    const runTest = async (page, example) => {
      await page.locator('.test-left .el-form-item').filter({ hasText: /^规则/ }).locator('.el-select').click()
      await page.getByRole('option', { name: new RegExp(example.ruleCode) }).click()
      await page.getByRole('button', { name: '执行测试', exact: true }).click()
      await expect(page.getByText('执行成功', { exact: true }).first()).toBeVisible()
    }
    const showTrace = async (page, example) => {
      await runTest(page, example)
      await page.getByRole('tab', { name: '表达式追踪树', exact: true }).click()
      const projections = { table: '.rt-table', tree: '.dt-body .dtt', flow: '.fc-steps', ruleset: '.rs-table',
        cross: '.trace-cross-matrix', score: '.sc-table', 'cross-adv': '.trace-cross-matrix',
        'score-adv': '.sc-table', script: '.fc-steps, .trace-step-list' }
      const trace = page.locator('.trace-tabs')
      await expect(trace.getByRole('tab', { name: '表达式追踪树' })).toHaveAttribute('aria-selected', 'true')
      await expect(trace.locator(projections[example.slug]).first()).toBeVisible()
      if (example.slug === 'score') await expect(trace.getByText('基础分', { exact: true })).toBeVisible()
      await trace.evaluate(el => el.scrollIntoView({ block: 'nearest' }))
      return trace
    }
    for (const example of examples) {
      await capture(`rule-${example.slug}-config`, `/designer/${example.slug}/${example.id}?sourceType=REVISION&sourceId=${2000 + example.id}`, async page => {
        await expect(page.locator('.rule-designer-actions__compile')).toBeVisible()
        if (['tree', 'flow'].includes(example.slug)) {
          await page.getByRole('button', { name: '一键美化', exact: true }).click()
          await expect(page.getByText('画布已根据连线锚点自动排布，请点击保存后生效', { exact: true })).toBeVisible()
          await page.getByRole('button', { name: '保存', exact: true }).click()
          const dialog = page.getByRole('dialog', { name: '保存草稿' })
          await dialog.getByText('覆盖当前草稿', { exact: true }).click()
          await dialog.locator('[data-action="confirm-save"]').click()
          await expect(page.getByText('草稿已保存', { exact: true })).toBeVisible()
        }
        if (example.slug === 'table') await expect(page.locator('.dt-rule-card').first()).toBeVisible()
      }, example)
      await capture(`rule-${example.slug}-trace`, '/test', page => showTrace(page, example), example)
    }
    const images = captures.sort()
    const required = [...publishedScreenshots].filter(name => name.startsWith('project-usage-')).sort()
    assert.deepEqual(images, required, 'Each published fixture screenshot must be captured')
    for (const name of images) fs.copyFileSync(path.join(output, name), path.join(screenshotRoot, name))
    recordCapture('examples', '当前前端构建与文档 API 夹具。九种规则样例的结果和追踪由本地 QLExpress 实际编译、执行。', images)
    console.log(`PASS ${captures.length} screenshots, no unmatched API requests or browser errors`)
  } finally { await browser.close() }
}
main().catch(error => { console.error(error); process.exitCode = 1 })

