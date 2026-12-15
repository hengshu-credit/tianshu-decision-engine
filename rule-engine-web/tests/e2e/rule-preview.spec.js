const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')
const { samples, snapshot, traceFrame, tieredScoreSample } = require('./support/rulePreviewFixtures.cjs')
const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

function install(page, apiData) {
  return installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
}

async function checkScorePalette(formula, type) {
  const colors = await formula.evaluate(el => {
    const theme = getComputedStyle(el)
    const swatch = document.createElement('span').style
    const color = name => {
      swatch.color = theme.getPropertyValue('--tianshu-' + name)
      return swatch.color
    }
    return {
      panel: color('warning-bg'), border: color('warning-border'), label: color('warning-text'),
      group: color('designer-alt-bg'), groupBorder: color('designer-alt-border'),
      dimension: color('primary-text'), score: color('success-bg'),
    }
  })
  await expect(formula).toHaveCSS('background-color', colors.panel)
  await expect(formula).toHaveCSS('border-top-color', colors.border)
  await expect(formula.locator('.formula-start .formula-literal').first()).toHaveCSS('color', colors.label)
  if (type === 'SCORE_ADV') await expect(formula.locator('.operand small').first()).toHaveCSS('color', colors.label)
  await expect(formula.locator('.formula-dimension').first()).toHaveCSS('color', type === 'SCORE_ADV' ? colors.dimension : colors.label)
  return colors
}

for (const [type, sample] of Object.entries(samples)) {
  test('业务预览 · ' + sample.label + ' 通过审批界面查看具体差异', async ({ page }, info) => {
    const request = { id: '900', requestNo: 'AUDIT-900', resourceType: type === 'EXPERIMENT' ? 'EXPERIMENT' : 'RULE',
      resourceId: '101', action: 'UPDATE', status: 'EDITING', applicant: 'e2e', baseVersionId: '8', baseVersionNo: 1,
      draftSnapshotJson: snapshot(type, sample.after) }
    const versions = [{ id: '8', versionNo: 1, revisionNo: 1, snapshotJson: snapshot(type, sample.before) }]
    const harness = await install(page, new Map([
      ['/api/rule/governance/requests/900', { request, diff: { fields: [] }, versions, dependencies: [], events: [] }],
      ['/api/rule/lineage/graph', { nodes: [], edges: [] }],
    ]))
    await page.setViewportSize({ width: 1720, height: 980 })
    await page.goto(origin + '/#/approval/900')
    const preview = page.locator('.version-preview-summary .rule-preview').first()
    await expect(preview).toBeVisible()
    await expect(page.locator('.version-preview-summary .preview-section').first().locator('.rule-preview')).toBeVisible()
    await expect(preview).not.toContainText('未记录追踪')
    if (type === 'SCRIPT') {
      await expect(preview.locator('del')).toHaveText('700')
      await expect(preview.locator('ins')).toHaveText('680')
      await preview.getByText('只看差异', { exact: true }).click()
      await expect(preview.locator('.code-row')).toHaveCount(2)
      await preview.getByText('显示引用名称与版本', { exact: true }).click()
      await expect(preview.locator('.content-ref')).toHaveCount(0)
      await expect(preview.locator('del')).toHaveText('700')
      await preview.getByText('只看差异', { exact: true }).click()
    }
    if (type.startsWith('SCORE')) {
      await expect(preview.locator('.sc-table thead tr')).toHaveCount(4)
      await expect(preview.locator('.right th.condition-column')).toHaveText('评估条件')
      await expect(preview.locator('.right th.condition-column')).toHaveAttribute('rowspan', '2')
      const condition = preview.locator('.right td.evaluation').first()
      await expect(condition).toContainText('月收入')
      await expect(condition.locator('.comparison b')).toHaveText('≥')
      await expect(condition.locator('.comparison strong')).toHaveText('5000')
      await expect(preview.locator('.right thead th').filter({ hasText: /^(评估字段|维度字段|判断关系|阈值)$/ })).toHaveCount(0)
      await expect(preview.locator('.score-formula')).toHaveCount(2)
      await expect(preview.locator('.score-formula .operand.changed')).toHaveCount(2)
      await expect(preview.locator('.score-formula .is-hit, .score-formula .branch-hit')).toHaveCount(0)
      const formula = preview.locator('.right .score-formula')
      const colors = await checkScorePalette(formula, type)
      const unchanged = formula.locator('.operand:not(.changed)')
      await expect(unchanged).toHaveCSS('background-color', colors.group)
      await expect(unchanged).toHaveCSS('border-top-color', colors.groupBorder)
      await expect(formula.locator('.operand.changed')).not.toHaveCSS('background-color', colors.group)
      await expect(preview.locator('.left .expression code')).toHaveText(type === 'SCORE'
        ? ['满足（月收入 ≥ 5000）时计 40 × 2', '满足（逾期次数 > 0）时计 -20'] : ['0.8 × (月收入 × 2)', '(逾期次数)'])
      await expect(preview.locator('.right .expression code')).toHaveText(type === 'SCORE'
        ? ['满足（月收入 ≥ 5000）时计 50 × 2', '满足（逾期次数 > 0）时计 -20'] : ['1 × (月收入 × 2)', '(逾期次数)'])
      await expect(preview.locator('.right .changed.weighted').first()).toHaveText(type === 'SCORE' ? '+100' : '+80')
      const leftTable = preview.locator('.left .sc-table')
      const rightTable = preview.locator('.right .sc-table')
      expect(Math.abs((await leftTable.boundingBox()).y - (await rightTable.boundingBox()).y)).toBeLessThan(2)
      if (type === 'SCORE_ADV') {
        const oldWeight = await leftTable.locator('.group-weight.changed').evaluate(el => getComputedStyle(el).backgroundColor)
        await expect(rightTable.locator('.group-weight.changed')).not.toHaveCSS('background-color', oldWeight)
      }
    }
    if (type.startsWith('CROSS')) {
      await expect(preview.locator('.right .column-field')).toHaveText('申请期数')
      await expect(preview.locator('.right .row-field')).toHaveCount(type === 'CROSS' ? 1 : 2)
      await expect(preview.locator('.right td[data-change]')).toHaveText(type === 'CROSS' ? '6000' : '8000')
    }
    if (type === 'EXPERIMENT') {
      await expect(preview.locator('.right')).toContainText('挑战组')
      await expect(preview.locator('.right')).toContainText('20%')
      await expect(preview.locator('.right')).toContainText('空跑测试组')
    }
    if (type === 'TABLE' || type === 'TREE') await preview.getByText('查看画布').click()
    if (['FLOW','TREE','TABLE'].includes(type)) {
      await expect(preview.locator('.lf-node').first()).toBeVisible()
      await expect(preview.locator('[data-change=modified]').first()).toBeVisible()
      await preview.locator('.graph-changes button').first().click()
      await expect(preview.locator('.flow-trace-detail')).toContainText('修改')
      await preview.getByText('基准画布', { exact: true }).click()
      await expect(preview.locator('.lf-node').first()).toBeVisible()
      await expect(preview.locator('.flow-trace-detail')).toContainText('修改')
    }
    if (type === 'RULE_SET') {
      await expect(preview.locator('.right .rs-trace-group-op')).toContainText(['且', '或'])
      await expect(preview.locator('.right .rs-trace-leaf[data-change]')).toHaveCount(1)
    }
    await preview.screenshot({ path: info.outputPath(type + '-approval.png'), animations: 'disabled' })
    await page.setViewportSize({ width: 390, height: 850 })
    await expect.poll(() => preview.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    if (type.startsWith('SCORE')) {
      await expect.poll(() => preview.evaluate(el => el.querySelector('.right').getBoundingClientRect().top >=
        el.querySelector('.left').getBoundingClientRect().bottom)).toBe(true)
    }
    harness.assertClean()
  })
}

for (const type of ['TABLE','RULE_SET','FLOW','TREE','SCORE','SCORE_ADV','CROSS','CROSS_ADV','SCRIPT']) {
  test('业务预览 · ' + type + ' 从执行日志打开追踪树', async ({ page }, info) => {
    const data = createOperationsApiData()
    const row = data.get('/api/rule/log/list').records[0]
    const run = samples[type].run
    Object.assign(row, { modelType: type, traceInfo: JSON.stringify(traceFrame(type)),
      inputParams: JSON.stringify(run.input), outputResult: JSON.stringify(run.output) })
    const harness = await install(page, data)
    await page.setViewportSize({ width: 1720, height: 1030 })
    await page.goto(origin + '/#/log')
    await page.getByRole('row').filter({ hasText: row.traceId }).getByRole('button', { name: '详情' }).click()
    await page.getByRole('tab', { name: '表达式追踪树' }).click()
    const area = page.locator('.rule-trace-expression').first()
    await expect(area).toBeVisible()
    if (type === 'TREE') await expect(area).toContainText('5500')
    if (type === 'TABLE') await expect(area).toContainText('首次命中后终止')
    if (type === 'RULE_SET') await expect(area.locator('.rs-hit-pill')).toHaveCount(2)
    if (type === 'SCRIPT') await expect(area.locator('.trace-field__actual')).toHaveText('= 712')
    if (type.startsWith('CROSS')) await expect(area.locator('.trace-cross-cell--hit')).toHaveText(type === 'CROSS' ? '6000' : '8000')
    if (type.startsWith('SCORE')) {
      await expect(area.locator('.score-headline .total b')).toHaveText(type === 'SCORE' ? '600' : '400')
      await expect(area.locator('tr.hit')).toHaveCount(type === 'SCORE' ? 1 : 2)
      const formula = area.locator('.score-formula .expression')
      await expect(formula.locator('.formula-reading')).toHaveText(type === 'SCORE' ? ['5500'] : ['5500', '0'])
      await expect(formula).toContainText('月收入(5500) ≥ 5000')
      await expect(formula).not.toContainText(type === 'SCORE' ? '逾期次数' : '3000')
      await expect(area.locator('.sc-table')).toContainText(type === 'SCORE' ? '逾期次数' : '3000')
      await expect(formula.locator('.chosen')).toHaveText(type === 'SCORE' ? ['50'] : ['40', '20'])
      const hits = formula.locator('.operand.is-hit')
      await expect(hits).toHaveCount(type === 'SCORE' ? 1 : 2)
      await expect(hits.locator('.branch-hit')).toHaveText(type === 'SCORE'
        ? ['月收入(5500) ≥ 5000 → 50']
        : ['月收入(5500) ≥ 5000 → 40', '逾期次数(0) = 0 → 20'])
      const colors = await checkScorePalette(area.locator('.score-formula'), type)
      for (const hit of await hits.all()) {
        await expect(hit).toHaveCSS('background-color', colors.group)
        await expect(hit).toHaveCSS('box-shadow', 'none')
        await expect(hit).toHaveCSS('border-top-width', '1px')
        await expect(hit).not.toHaveCSS('border-top-color', 'rgba(0, 0, 0, 0)')
        await expect(hit).not.toHaveCSS('border-top-color', colors.groupBorder)
        await expect(hit.locator('.branch-hit .chosen')).toHaveCSS('background-color', colors.score)
      }
      await expect(formula.locator('.term-value')).toHaveText(type === 'SCORE' ? ['100'] : ['80', '20'])
      await expect(formula.locator('.formula-total')).toHaveText(type === 'SCORE' ? '= 600' : '= 400')
      await expect(area.locator('.substitution')).toHaveCount(0)
      if (type === 'SCORE_ADV') {
        await expect(area.locator('tr.skipped td:nth-last-child(2)')).toHaveText('0')
        await expect(area.locator('tr.skipped .reading')).toHaveCount(0)
        await expect(area.locator('tr.hit .reading b')).toHaveText(['5500', '0'])
      }
    }
    if (['TREE','TABLE'].includes(type)) await area.getByText('查看画布').click()
    if (['TREE','TABLE','FLOW'].includes(type)) {
      const canvas = area.locator('.flow-trace-canvas')
      await expect(canvas.locator('.lf-node').first()).toBeVisible()
      await expect(canvas.locator('.lf-node').filter({ hasText: '已执行' })).toHaveCount(0)
      if (type === 'FLOW') {
        await canvas.locator('.lf-node').filter({ hasText: '自动授信' }).click()
        await expect(area.locator('.runtime-write .write-value strong')).toHaveText(['30,000','30,000'])
        await area.locator('.flow-trace-detail .runtime-write > details > summary').click()
        await expect(area.locator('.flow-trace-detail .runtime-write')).toContainText('setRuntimeValue("limit", 30000)')
      }
      const grip = area.getByRole('separator', { name: '调整画布宽度' })
      await grip.scrollIntoViewIfNeeded()
      const width = await canvas.evaluate(el => el.clientWidth)
      const pos = await grip.boundingBox()
      await page.mouse.move(pos.x + 5, pos.y + 50)
      await page.mouse.down()
      await page.mouse.move(pos.x - 95, pos.y + 50, { steps: 6 })
      await page.mouse.up()
      await expect.poll(() => canvas.evaluate(el => el.clientWidth)).toBe(width - 100)
      await grip.dblclick()
      await expect.poll(() => canvas.evaluate(el => el.clientWidth)).toBe(width)
      await area.getByRole('separator', { name: '调整画布高度' }).press('ArrowDown')
      await expect(canvas).toHaveCSS('height','502px')
    }
    await area.screenshot({ path: info.outputPath(type + '-trace.png'), animations: 'disabled' })
    harness.assertClean()
  })
}

test('复杂评分卡 · 16 项明细只有一项命中时只将该项代入公式', async ({ page }, info) => {
  const data = createOperationsApiData()
  const row = data.get('/api/rule/log/list').records[0]
  const { run } = tieredScoreSample
  Object.assign(row, { modelType: 'SCORE_ADV', traceInfo: JSON.stringify(traceFrame('SCORE_ADV', tieredScoreSample)),
    inputParams: JSON.stringify(run.input), outputResult: JSON.stringify(run.output) })
  const harness = await install(page, data)
  await page.goto(origin + '/#/log')
  await page.getByRole('row').filter({ hasText: row.traceId }).getByRole('button', { name: '详情' }).click()
  await page.getByRole('tab', { name: '表达式追踪树' }).click()
  const area = page.locator('.rule-trace-expression').first()
  const formula = area.locator('.score-formula')
  await expect(area.locator('.group-weight')).toHaveText(['× 0.5', '× 1'])
  await expect(area.locator('.dimension-weight')).toHaveText(['× 2', '× 1', '× 1'])
  await expect(area.locator('tr.hit .weighted')).toHaveText('+40')
  await expect.poll(() => area.locator('.score-scroll').evaluate(scroll => {
    const row = scroll.querySelector('tr.hit').getBoundingClientRect()
    return row.top >= scroll.querySelector('thead').getBoundingClientRect().bottom &&
      row.bottom <= scroll.getBoundingClientRect().bottom + 1
  })).toBe(true)
  await expect(area.locator('tr.miss')).toHaveCount(14)
  await expect(area.locator('tr.skipped')).toHaveCount(1)
  await expect(formula.locator('.term')).toHaveCount(1)
  await expect(formula.locator('.operand.is-hit code')).toHaveText('0.5 × (月收入(5500) ≥ 5000 → 40 × 2)')
  await expect(formula.locator('.formula-dimension')).toHaveCount(1)
  await expect(formula.locator('.term-value')).toHaveText('40')
  await expect(formula.locator('.formula-total')).toHaveText('= 340')
  await expect(formula).not.toContainText(/信用分|履约记录|逾期次数|未命中|跳过|3000|15000|IF\(/)
  await formula.screenshot({ path: info.outputPath('mixed-score.png'), animations: 'disabled' })
  await page.setViewportSize({ width: 390, height: 850 })
  await expect.poll(() => formula.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  harness.assertClean()
})

test('业务预览 · 从规则版本抽屉切换两版脚本', async ({ page }) => {
  const data = createDocsApiData()
  const rule = data.get('/api/rule/definition/list').records[0]
  const versions = [2,1].map(v => ({ versionId: String(v), version: v, revision: 1, latest: v === 2 }))
  const history = versions.map(v => ({ id: v.versionId, versionNo: v.version, revisionNo: 1,
    snapshotJson: snapshot('SCRIPT', v.latest ? samples.SCRIPT.after : samples.SCRIPT.before) }))
  const base = '/api/rule/resource-versions/RULE/' + rule.id
  data.set(base, { latestVersionId: '2', drafts: [], versions, history })
  data.set(base + '/events', [])
  const harness = await install(page,data)
  await page.goto(origin + '/#/rule')
  await page.getByRole('button', { name: '版本', exact: true }).first().click()
  const drawer = page.getByRole('dialog', { name: '版本管理', exact: true })
  await drawer.locator('.version-comparison-toolbar .el-select').click()
  await page.getByRole('option', { name: 'v1 · 修订 1', exact: true }).click()
  await expect(drawer.locator('.script-diff del')).toHaveText('700')
  await drawer.getByRole('button', { name: '交换左右' }).click()
  await expect(drawer.locator('.script-diff del')).toHaveText('680')
  harness.assertClean()
})

test('业务预览 · 版本管理优先展示复杂评分卡，对比基础分时两侧原位标出变更', async ({ page }, info) => {
  const data = createDocsApiData()
  const rule = data.get('/api/rule/definition/list').records[0]
  rule.modelType = 'SCORE_ADV'
  const current = tieredScoreSample.after
  const versions = [2, 1].map(v => ({ versionId: String(v), version: v, revision: 1, latest: v === 2 }))
  const history = versions.map(v => ({ id: v.versionId, versionNo: v.version, revisionNo: 1,
    snapshotJson: snapshot('SCORE_ADV', v.latest ? current : { ...current, initialScore: 260 }) }))
  const base = '/api/rule/resource-versions/RULE/' + rule.id
  data.set(base, { latestVersionId: '2', drafts: [], versions, history })
  data.set(base + '/events', [])
  const harness = await install(page, data)
  await page.setViewportSize({ width: 1600, height: 980 })
  await page.goto(origin + '/#/rule')
  await page.getByRole('button', { name: '版本', exact: true }).first().click()
  const drawer = page.getByRole('dialog', { name: '版本管理', exact: true })
  const main = drawer.locator('.version-preview-summary .preview-section').first()
  await expect(main).toHaveAttribute('data-section', 'rule:dimensionGroups')
  await expect(main.locator('.expression code')).toHaveText(['0.5 × (月收入 × 2 + 信用分)', '(逾期次数)'])
  await expect(main.locator('.sc-table tbody tr')).toHaveCount(16)
  await expect(main.locator('.score-formula .chosen')).toHaveCount(0)
  await main.screenshot({ path: info.outputPath('score-version.png'), animations: 'disabled' })
  await drawer.locator('.version-comparison-toolbar .el-select').click()
  await page.getByRole('option', { name: 'v1 · 修订 1', exact: true }).click()
  await expect(main.locator('.formula-start .changed')).toHaveText(['260', '300'])
  await expect(main.locator('.base.changed b')).toHaveText(['260', '300'])
  await expect(main.locator('.operand.changed')).toHaveCount(0)
  await expect(main.locator('.field-summary')).toContainText('初始分')
  await drawer.getByRole('button', { name: '交换左右' }).click()
  await expect(main.locator('.formula-start .changed')).toHaveText(['300', '260'])
  harness.assertClean()
})

test('业务预览 · 日志回溯按执行帧还原命中公式并从原始日志补全输出差异', async ({ page }, info) => {
  const data = createOperationsApiData()
  const row = data.get('/api/rule/log/list').records[0]
  Object.assign(row, { traceAvailable: false, modelType: 'TABLE', ruleVersion: 1 })
  const { run } = tieredScoreSample
  const replayFrame = traceFrame('SCORE_ADV', tieredScoreSample)
  replayFrame.modelJson = JSON.stringify(replayFrame.modelJson)
  data.set('/api/rule/log/' + row.id, { ...row, outputResult: '{"totalScore":320}' })
  data.set('POST /api/rule/log/' + row.id + '/replay', {
    replayed: true, replaySource: 'HISTORICAL_ARTIFACT', ruleVersion: 2, success: 1,
    traceInfo: JSON.stringify([replayFrame]), inputParams: JSON.stringify(run.input), outputResult: JSON.stringify(run.output),
  })
  const harness = await install(page, data)
  await page.setViewportSize({ width: 1600, height: 980 })
  await page.goto(origin + '/#/log')
  await page.getByRole('row').filter({ hasText: row.traceId }).getByRole('button', { name: '回溯' }).click()
  const drawer = page.getByRole('dialog', { name: '日志详情' })
  await expect(drawer).toContainText('离线回溯 · 历史制品 v2')
  await expect(drawer.locator('.score-headline .hit-count')).toHaveText('命中 1 项')
  await expect(drawer.locator('.score-scroll tr.hit')).toBeInViewport()
  await expect(drawer.locator('.expression code')).toHaveText('0.5 × (月收入(5500) ≥ 5000 → 40 × 2)')
  await expect(drawer.locator('.formula-total')).toHaveText('= 340')
  await expect(drawer.locator('.json-version-diff')).toHaveCount(0)
  await drawer.screenshot({ path: info.outputPath('score-replay.png'), animations: 'disabled' })
  await drawer.getByText('核对原执行与回溯输出').click()
  const comparison = drawer.locator('.json-version-diff')
  await expect(comparison).toContainText('原执行 v1')
  await expect(comparison).toContainText('本次回溯 v2')
  await expect(comparison).toContainText('内容有差异')
  await expect(comparison).toContainText('320')
  await expect(comparison).toContainText('340')
  harness.assertClean()
})
