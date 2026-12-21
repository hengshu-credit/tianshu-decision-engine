const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')
const { samples, snapshot, traceFrame, tieredScoreSample } = require('./support/rulePreviewFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')
const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

function install(page, apiData) {
  return installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
}

async function checkExecutionEdges(canvas, hits, others, neutral) {
  const draw = canvas.locator('.lf-edge [marker-end]')
  await expect(draw).toHaveCount(hits.length + others.length)
  const lines = await draw.evaluateAll(edges => edges.map(el => {
    const id = el.getAttribute('marker-end').slice(5, -1)
    const arrow = el.closest('.lf-edge').querySelector('marker[id="' + id + '"] path')
    return [id.slice('marker-end-'.length), getComputedStyle(el).stroke, getComputedStyle(arrow).fill,
      el.getAnimations().some(animation => animation.playState === 'running')]
  }))
  const lime = 'rgb(186, 220, 88)'
  expect(lines.sort()).toEqual([...hits.map(id => [id, lime, lime, true]),
    ...others.map(id => [id, neutral, neutral, false])].sort())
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
    if (type === 'TABLE') await area.getByText('查看画布').click()
    if (type === 'TREE') {
      await expect(area.locator('.mv-tree .dt-path')).toContainText('收入达标')
      await expect(area.locator('.mv-tree .dt-body')).toContainText('未成年拒绝')
    }
    if (['TREE','TABLE','FLOW'].includes(type)) {
      const canvas = area.locator('.flow-trace-canvas')
      await expect(canvas.locator('.lf-node').first()).toBeVisible()
      await expect(canvas.locator('.lf-node').filter({ hasText: '已执行' })).toHaveCount(0)
      if (type !== 'TABLE') {
        const flow = type === 'FLOW'
        const expected = flow ? ['fe1','fe2','fe3','fe5'] : ['te0','te1','te3']
        const other = flow ? ['fe4','fe6'] : ['te2','te4']
        await checkExecutionEdges(canvas, expected, other, 'rgb(23, 32, 51)')
        await canvas.locator('.lf-node').filter({ hasText: flow ? '准入判断' : '收入判断' }).click()
        await expect(area.locator('.fc-step')).toHaveCount(1)
        await expect(area.locator('.fc-step')).toContainText(flow ? '712' : '5500')
        await expect(area.locator('.fc-step')).not.toContainText('最终结果汇总')
        await canvas.locator('.lf-edge').getByText('其他情况', { exact: true }).click()
        await expect(area.locator('.graph-focus')).toContainText('未执行')
        await expect(area.locator('.fc-step')).toHaveCount(0)
        await checkExecutionEdges(canvas, expected, other, 'rgb(23, 32, 51)')
        await area.getByRole('button', { name: '查看全部执行过程' }).click()
        await expect(area.locator('.graph-focus')).toHaveCount(0)
        const hit = canvas.locator('.lf-edge').filter({ hasText: flow ? '自动准入' : '收入达标' })
        await hit.locator('.lf-line-text').click()
        await expect(area.locator('.graph-focus')).toContainText('已命中')
        await expect(area.locator('.fc-step')).toContainText(flow ? '712' : '5500')
        await hit.locator('.lf-line-text').click()
        await expect(area.locator('.graph-focus')).toHaveCount(0)
        if (flow) await expect(area.locator('.fc-step')).toHaveCount(4)
        else await expect(area.locator('.dt-path')).toContainText('成年')
      }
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

for (const type of ['FLOW', 'TREE']) {
  test(type + ' 结果字段与赋值只显示一次业务结果', async ({ page }, info) => {
    const data = createOperationsApiData()
    const row = data.get('/api/rule/log/list').records[0]
    const frame = structuredClone(traceFrame(type))
    const flow = type === 'FLOW'
    const longCode = 'review.' + 'riskLevel'.repeat(30)
    const output = flow ? { limit: 30000, grade: null, pass: false, count: 0, [longCode]: '完整值'.repeat(70) }
      : { decision: '通过' }
    if (!flow) {
      const body = frame.expressionTrace[0].children[1].children[0].children[1]
      body.children.push({ type: 'FUNCTION', token: 'setRuntimeValue', value: '通过', evaluated: true,
        children: [{ type: 'VALUE', value: 'decision', evaluated: true }, body.children[0].children[0]] })
    }
    Object.assign(row, { modelType: type, traceInfo: JSON.stringify(frame), outputResult: JSON.stringify(output) })
    const harness = await install(page, data)
    await page.setViewportSize({ width: 1600, height: 940 })
    await page.goto(origin + '/#/log')
    await page.getByRole('row').filter({ hasText: row.traceId }).getByRole('button', { name: '详情' }).click()
    await page.getByRole('tab', { name: '表达式追踪树' }).click()
    const area = page.locator('.rule-trace-expression').first()
    const canvas = area.locator('.flow-trace-canvas')
    if (flow) {
      const summary = area.locator('.fc-expr-row--result-only .trace-results')
      await expect(summary.locator('[data-content-part="code"]')).toHaveText(Object.keys(output))
      await expect(summary.locator('[data-content-part="name"]').first()).toHaveText('授信额度')
      await expect(summary.locator('[data-content-part="version"]').first()).toHaveText('v2')
      await expect(summary.locator('.result-value')).toHaveText(['30000', '空', '否', '0', output[longCode]])
      await summary.screenshot({ path: info.outputPath('result-fields.png') })
      await canvas.locator('.lf-node').filter({ hasText: '返回' }).click()
      const detail = area.locator('.flow-trace-detail .trace-results')
      await expect(detail.locator('[data-content-part="code"]')).toHaveText(Object.keys(output))
      await page.setViewportSize({ width: 760, height: 840 })
      for (const result of [summary, detail]) {
        await expect.poll(() => result.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
      }
    } else {
      const branch = area.locator('.dtt-leaf--hit')
      await expect(branch.locator('[data-content-part="code"]')).toHaveText('decision')
      await expect(branch.locator('.dtt-leaf-val')).toHaveText('通过')
      await expect(area.locator('.mv-tree .runtime-write')).toHaveCount(0)
      await canvas.locator('.lf-node').filter({ hasText: '准入通过' }).click()
      await expect(area.locator('.fc-step')).toHaveCount(1)
      await expect(area.locator('.fc-step')).toContainText('通过')
      await expect(area.locator('.runtime-write')).toHaveCount(0)
    }
    harness.assertClean()
  })
}

test('深色执行图按实际条件走默认分支，选择其他连线、重排和取消都保持路径', async ({ page }) => {
  await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)),
    { ...DEFAULT_THEME_CONFIG, colorScheme: 'DARK' })
  const data = createOperationsApiData()
  const row = data.get('/api/rule/log/list').records[0]
  const frame = structuredClone(traceFrame('FLOW'))
  const [calc, gate, output] = frame.expressionTrace
  calc.value = 650
  gate.children[0].children[0].value = 650
  gate.children[0].value = false
  gate.children[1].evaluated = false
  output.value = { decision: '复核' }
  Object.assign(row, { modelType: 'FLOW', traceInfo: JSON.stringify(frame), outputResult: JSON.stringify(output.value) })
  const harness = await install(page, data)
  await page.setViewportSize({ width: 1720, height: 1030 })
  await page.goto(origin + '/#/log')
  await page.getByRole('row').filter({ hasText: row.traceId }).getByRole('button', { name: '详情' }).click()
  await page.getByRole('tab', { name: '表达式追踪树' }).click()
  const area = page.locator('.rule-trace-expression').first()
  const canvas = area.locator('.flow-trace-canvas')
  const check = () => checkExecutionEdges(canvas, ['fe1','fe2','fe4','fe6'], ['fe3','fe5'], 'rgb(255, 255, 255)')
  await check()
  await canvas.locator('.lf-edge').filter({ hasText: '自动准入' }).locator('.lf-line-text').click()
  await expect(area.locator('.graph-focus')).toContainText('条件不满足')
  await expect(area.locator('.fc-step')).toContainText('650')
  await check()
  await area.getByRole('button', { name: '一键美化' }).click()
  await check()
  await canvas.locator('.lf-edge').getByText('其他情况', { exact: true }).click()
  await expect(area.locator('.graph-focus')).toContainText('已命中')
  await expect(area.locator('.fc-step')).toContainText('条件不满足')
  await canvas.locator('.lf-node').filter({ hasText: '人工审核' }).click()
  await expect(area.locator('.fc-step')).toContainText('复核')
  await canvas.click({ position: { x: 12, y: 12 } })
  await expect(area.locator('.graph-focus')).toHaveCount(0)
  await expect(area.locator('.fc-step')).toHaveCount(4)
  await check()
  harness.assertClean()
})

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

test('规则集命中统计 · 规则集与内部规则复用批量追踪树，按原查询范围定位不同调用', async ({ page }, info) => {
  const data = createOperationsApiData()
  const stats = data.get('/api/rule/log/rule-set-stats')
  const original = stats.ruleSets[0]
  const key = 'ID:9007199254740993'
  Object.assign(original, { traceKey: key, items: [
    { ruleName: '年龄判断', ruleCode: 'AGE', itemKey: 'a'.repeat(64), evaluationCount: 10, hitCount: 8, hitRate: 0.8 },
  ] })
  stats.ruleSets.push({ ...original, traceKey: 'ID:11', ruleName: '二次审核', ruleCode: 'review', items: [] })
  const queries = []
  data.set('/api/rule/log/71', data.get('/api/rule/log/list').records[0])
  data.set('/api/rule/log/rule-set-stats', ({ url }) => {
    queries.push(Object.fromEntries(url.searchParams))
    return stats
  })
  const requests = []
  data.set('/api/rule/log/rule-set-trace', ({ url }) => {
    const params = Object.fromEntries(url.searchParams)
    requests.push(params)
    const item = Boolean(params.itemKey)
    const empty = params.traceKey === 'ID:11'
    const children = ['自动审批', '人工复核'].map((site, i) => ({
      pathId: 'node' + i, name: '风险规则集', ruleId: key.slice(3), ruleVersion: 3, revisionId: 12 + i,
      site, modelType: 'RULE_SET', kind: 'rule', calls: 5, rootCount: 4, success: 5, failed: 0, focused: !item,
      matchedCalls: 4, noHitCalls: 1, durationSamples: 5, avgMs: 3.2, p95Ms: 6, p99Ms: 6,
      children: [{ pathId: 'child' + i, name: '年龄判断', kind: 'item', calls: 5, rootCount: 4,
        evaluated: 5, hit: 4, miss: 1, skip: 0, unknown: 0, hitRoots: 3, focused: item, children: [] }],
    }))
    const score = { pathId: 'score', kind: 'rule', modelType: 'SCORE_ADV', name: '综合行为评分', site: '额度核定',
      ruleVersion: 3, revisionId: 2, success: 4, failed: 0, calls: 4, rootCount: 4, durationSamples: 4, avgMs: 7.5, p95Ms: 13, p99Ms: 13,
      initialScore: 300, scoreCount: 4, avgScore: 350, scoreMedian: 345, scoreP95: 380,
      scoreBins: [2,0,0,1,0,1].map((count,k) => ({ label: '[' + (330 + k*10) + ', ' + (340 + k*10) + ')', count })),
      children: ['偿付能力','履约记录'].map((name,i) => ({
        pathId: 'g' + i, name, kind: 'group', calls: 4, rootCount: 4, weight: i ? 1 : 0.5,
        children: [{ pathId: 'd' + i, name: i ? '逾期次数' : '月收入', kind: 'dimension', calls: 4, rootCount: 4,
          scoreCount: 4, avgScore: i ? 10 : 40, weight: i ? 1 : 2, children: (i ? [0] : [10000,5000,3000]).map((threshold,j) => ({
            pathId: 'b' + i + j, name: '档位 ' + (j+1), kind: 'band', calls: 4-j, rootCount: 4-j, evaluated: 4-j, skip: j, hit: i || j === 2 ? 2 : 1,
            points: i ? 20 : [60,40,30][j], conditions: [{ field: { kind: 'REFERENCE', refType: 'VARIABLE', refId: i+1,
              valueType: 'NUMBER', code: i ? 'overdue' : 'income', label: i ? '逾期次数' : '月收入', resolvedVersion: 2 },
            operator: i ? '==' : '>=', threshold }], children: [],
          })) }],
      })) }
    const timeline = { recent: [{ id: '71', createTime: '2026-07-23 12:30:00', success: true, calls: 2, durationMs: 6 }],
      trend: { '2026-07-23': { calls: 2, roots: 1, failedRoots: 0 }, '2026-07-24': { calls: 3, roots: 3, failedRoots: 0 } } }
    return {
      root: { executions: empty ? 0 : 8, childCalls: 14, success: 8, failed: 0, avgMs: 20, p95Ms: 27 },
      coverage: { ready: empty ? 0 : 8, noTrace: 0, invalid: 0, truncated: 0, pending: 0 },
      activity: empty ? {} : { node0: timeline, node1: timeline, score: { ...timeline, trend: { '2026-07-23': { calls: 4, roots: 4, failedRoots: 0 } } } },
      rootPaths: empty ? [] : [{ pathId: 'root', kind: 'rule', name: '授信流程', modelType: 'FLOW', calls: 8, rootCount: 8, children: [...children, score] }],
    }
  })
  const harness = await install(page, data)
  await page.setViewportSize({ width: 1600, height: 1040 })
  await page.goto(origin + '/#/log')
  await page.getByRole('tab', { name: '规则集命中统计' }).click()
  const panel = page.locator('.rule-set-stats')
  const row = name => panel.getByRole('row').filter({ hasText: name }).last()
  const open = name => row(name).getByRole('button', { name: '执行追踪树', exact: true }).click()
  const drawer = page.getByRole('dialog', { name: '执行追踪树', exact: true })
  await expect(panel.getByRole('button', { name: '执行追踪树', exact: true })).toHaveCount(2)
  expect(requests).toHaveLength(0)
  await panel.screenshot({ path: info.outputPath('rule-set-list.png'), animations: 'disabled' })
  const applied = queries.at(-1)
  const filter = panel.getByPlaceholder('全部规则集')
  await filter.fill('未提交的新筛选')
  await filter.press('Tab')
  await expect(filter).toHaveValue('未提交的新筛选')
  await open('风险规则集')
  await expect(drawer.locator('.batch-trace .node-select[aria-current=true]')).toHaveAttribute('data-path', 'node0')
  await expect(drawer.locator('.trace-detail')).toContainText('自动审批')
  expect(requests[0]).toEqual({ ...applied, traceKey: key })
  await drawer.getByRole('button', { name: /下一处匹配/ }).click()
  await expect(drawer.locator('.trace-detail')).toContainText('人工复核')
  await expect(drawer.locator('.breadcrumb')).toHaveCSS('border-radius', '0px')
  await drawer.screenshot({ path: info.outputPath('rule-set-trace.png'), animations: 'disabled' })
  await expect(drawer.locator('.trace-rate')).toHaveText('80%')
  await drawer.getByRole('button', { name: '时段趋势' }).click()
  await expect(drawer.locator('.trend-bars')).toHaveText(['2', '3'])
  await drawer.getByRole('button', { name: '执行明细' }).click()
  await drawer.getByRole('button', { name: '查看日志' }).click()
  const detail = page.getByRole('dialog', { name: '日志详情' })
  await expect(detail).toContainText('trace_rule_001')
  await page.keyboard.press('Escape')
  await expect(detail).toBeHidden()
  await drawer.locator('[data-path="score"]').click()
  await expect(drawer.locator('.score-bins > div')).toHaveCount(6)
  await expect(drawer.locator('.score-table .content-ref').first()).toContainText('月收入')
  await expect(drawer.locator('.score-condition').last()).toContainText('= 0')
  await expect(drawer.locator('.score-formula')).toContainText('≈ 350')
  await drawer.screenshot({ path: info.outputPath('trace-score.png'), animations: 'disabled' })
  const download = page.waitForEvent('download')
  await drawer.getByRole('button', { name: '导出统计' }).click()
  expect((await download).suggestedFilename()).toBe('执行追踪统计.csv')
  await page.setViewportSize({ width: 390, height: 844 })
  await expect.poll(() => drawer.locator('.rule-trace-content').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  await drawer.screenshot({ path: info.outputPath('trace-mobile.png'), animations: 'disabled' })
  await drawer.locator('.trace-detail').scrollIntoViewIfNeeded()
  await drawer.locator('.trace-detail').screenshot({ path: info.outputPath('trace-mobile-score.png'), animations: 'disabled' })
  await page.setViewportSize({ width: 1600, height: 910 })
  await page.keyboard.press('Escape')
  await expect(drawer).toBeHidden()
  await row('风险规则集').locator('.el-table__expand-icon').click()
  await open('年龄判断')
  await expect(drawer.locator('.node-select[aria-current=true]')).toHaveAttribute('data-path', 'child0')
  await expect(drawer.locator('.trace-detail')).toContainText('命中率 80%')
  expect(requests[1]).toEqual({ ...applied, traceKey: key, itemKey: 'a'.repeat(64) })
  await page.keyboard.press('Escape')
  await expect(drawer).toBeHidden()
  await open('二次审核')
  await expect(drawer).toContainText('没有执行记录')
  await expect(drawer.locator('.node-select')).toHaveCount(0)
  await expect(drawer).not.toContainText('年龄判断')
  expect(requests[2].traceKey).toBe('ID:11')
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
