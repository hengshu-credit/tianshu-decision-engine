const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')
const { withTestExecutionIdentity } = require('./support/testExecutionFixtures.cjs')
const { archivedStrategyDrawing } = require('../fixtures/archivedStrategyDrawing.cjs')

const designers = [
  ['table', 101, 'TABLE', '添加行'], ['tree', 102, 'TREE', '结束'],
  ['flow', 103, 'FLOW', '结束'], ['ruleset', 104, 'RULE_SET', '添加规则'],
  ['cross', 105, 'CROSS', '添加行'], ['score', 106, 'SCORE', '添加评分项'],
  ['cross-adv', 107, 'CROSS_ADV', '添加行维度'], ['score-adv', 108, 'SCORE_ADV', '添加维度组'],
  ['script', 109, 'SCRIPT', null],
]

function fixtures(id) {
  const apiData = createDesignerApiData()
  const base = `/api/rule/definition/${id}`
  const saved = [], compiled = [], executed = [], published = []
  const drafts = new Map()
  const versions = [{ id: '81', version: 1, bindingId: '8001', generation: 3 }]
  const versionModelJson = id === 108
    ? JSON.stringify({ initialScore: 0, resultVar: { varCode: 'score' }, dimensionGroups: [], thresholds: [] })
    : '{}'
  apiData.set(`${base}/published-versions`, versions)
  apiData.set(`${base}/versions/81`, { ...versions[0], definitionId: id, modelJson: versionModelJson })
  apiData.set(`${base}/revisions`, () => [...drafts.values()])
  apiData.set(`POST ${base}/designer/compile`, ({ request }) => {
    compiled.push(request.postDataJSON())
    return { compileSuccess: true, compiledScript: 'result = 1;', preflightReport: { valid: true, errors: [], warnings: [] } }
  })
  apiData.set(`POST ${base}/designer/drafts`, ({ request }) => {
    const body = request.postDataJSON()
    saved.push(body)
    const revisionId = body.saveMode === 'NEW' ? String(9001 + drafts.size) : body.revisionId
    const draft = { id: revisionId, definitionId: id, state: 'DRAFT', revisionNo: drafts.get(revisionId)?.revisionNo || drafts.size + 1, lockVersion: (drafts.get(revisionId)?.lockVersion || 0) + 1, modelJson: body.modelJson, sourceType: body.sourceType, sourceId: body.sourceId }
    drafts.set(revisionId, draft)
    return { revision: draft, compileSuccess: true, issues: [], designVersion: 999 }
  })
  for (const revisionId of ['9001', '9002']) {
    apiData.set(`${base}/revisions/${revisionId}`, () => drafts.get(revisionId))
    apiData.set(`POST ${base}/revisions/${revisionId}/preflight`, () => ({
      revisionId, lockVersion: drafts.get(revisionId).lockVersion, valid: true, errors: [], warnings: [],
    }))
  }
  apiData.set('POST /api/rule/test-schema', withTestExecutionIdentity({ inputs: [], runtimeNodes: [], sampleParams: {}, diagnostics: [] }))
  apiData.set('POST /api/rule/definition/execute', withTestExecutionIdentity(({ request }) => {
    executed.push(request.postDataJSON())
    return { success: true, result: { result: 1 }, executeTimeMs: 1 }
  }))
  apiData.set(`POST ${base}/designer/publish`, ({ request }) => {
    const body = request.postDataJSON()
    published.push(body)
    return { revision: { ...drafts.get(body.revisionId), state: 'REVIEW' }, approvalRequestId: '91' }
  })
  return { apiData, saved, compiled, executed, published, drafts }
}

async function editScript(page, text) {
  const editor = page.locator('.se-main').getByRole('textbox', { name: /Editor content/ })
  const target = await editor.count() ? editor : page.getByRole('textbox', { name: /Editor content/ }).first()
  await target.click()
  await target.press('ControlOrMeta+A')
  await target.fill(text)
}

for (const [route, id, modelType, add] of designers) {
  test(`${modelType} 旧版本无制品时可读取并保存独立草稿`, async ({ page }) => {
    const data = fixtures(id)
    const catalogPath = `/api/rule/definition/${id}/reference-catalog`
    const catalog = data.apiData.get(catalogPath)
    data.apiData.set(catalogPath, context => ({ ...catalog(context), referenceNamespace: 'LOCAL' }))
    const originalVersion = data.apiData.get(`/api/rule/definition/${id}/versions/81`)
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}`)
    await expect(page.getByTestId('designer-info')).toContainText('当前环境资源')
    await expect(page.getByTestId('draft-read-only')).toHaveCount(0)
    const save = page.getByRole('button', { name: '保存', exact: true })
    await expect(save).toBeEnabled()
    expect(data.saved).toHaveLength(0)
    await save.click()
    await expect(page).toHaveURL(/sourceType=REVISION&sourceId=9001/)
    expect(data.saved).toHaveLength(1)
    expect(data.saved[0]).toMatchObject({ saveMode: 'NEW', sourceType: 'VERSION', sourceId: '81' })
    expect(data.published).toHaveLength(0)
    await page.reload()
    await expect(page.getByTestId('designer-version-select')).toContainText('草稿')
    await expect(save).toBeEnabled()
    expect(data.saved).toHaveLength(1)
    expect(data.apiData.get(`/api/rule/definition/${id}/versions/81`)).toEqual(originalVersion)
    harness.assertClean()
  })

  if (route !== 'script') test(`${modelType} 重开发布版本直接展示该版本编译源码`, async ({ page }) => {
    const data = fixtures(id)
    const script = `return "frozen-${modelType}";`
    const original = data.apiData.get(`/api/rule/definition/${id}/versions/81`)
    data.apiData.set(`/api/rule/definition/${id}/versions/81`, { ...original, compiledScript: script, compiledType: 'QLEXPRESS' })
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}?projectId=1`)
    const panel = page.locator('.script-panel')
    await expect(panel).toContainText('已保存源码')
    await panel.getByRole('button', { name: '展开脚本面板', exact: true }).click()
    await expect.poll(async () => await panel.locator('textarea.sp-editor').count()
      ? panel.locator('textarea.sp-editor').inputValue()
      : panel.locator('.view-lines').innerText().then(text => text.replace(/\u00a0/g, ' '))).toBe(script)
    await page.reload()
    await expect(panel).toContainText('已保存源码')
    expect(data.compiled).toHaveLength(0)
    expect(data.saved).toHaveLength(0)
    harness.assertClean()
  })

  test(`${modelType} 五按钮使用当前配置，检查编译测试零保存，保存产生独立草稿`, async ({ page }) => {
    const data = fixtures(id)
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.setViewportSize({ width: 1600, height: 1000 })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}?projectId=1`)
    const bar = page.locator('main .rule-designer-actions')
    await expect(bar.locator('[data-action="test"]')).toBeEnabled()
    expect(await bar.locator('.rule-designer-actions__buttons [data-action]').evaluateAll(elements => elements.map(element => element.dataset.action))).toEqual(['check', 'compile', 'save', 'publish', 'test'])
    await expect(bar.locator('[data-action="show-report"]')).toHaveCount(0)
    await bar.locator('[data-action="check"]').click()
    const checkReport = page.getByRole('dialog', { name: '校验报告' })
    await expect(checkReport).toContainText('格式、Schema 与依赖校验均已通过')
    expect(data.saved).toHaveLength(0)
    expect(data.published).toHaveLength(0)
    await checkReport.getByRole('button', { name: '关闭', exact: true }).click()
    if (modelType === 'TREE' || modelType === 'FLOW') {
      await page.locator('.tree-canvas .lf-node, .flow-canvas .lf-node').first().click()
      const name=page.getByPlaceholder('节点名称', {exact:true})
      await name.fill('已调整的节点名称')
      await name.press('Tab')
    } else if (add) await page.getByRole('button', { name: add, exact: true }).first().click()
    else await editScript(page, 'result = age;')
    await expect(page.getByTestId('designer-info')).toContainText('有未保存修改')
    await bar.locator('[data-action="test"]').click()
    await page.getByRole('dialog', { name: '测试执行' }).getByRole('button', { name: '执行测试', exact: true }).click()
    await expect(page.getByRole('dialog', { name: '测试执行' })).toContainText('执行成功')
    expect(data.executed[0]).toMatchObject({ definitionId: String(id), projectId: 1, executionSource: { sourceType: 'PREVIEW' }, modelType, modelJson: expect.any(String) })
    expect(data.saved).toHaveLength(0)
    await page.getByRole('dialog', { name: '测试执行' }).getByRole('button', { name: '关闭', exact: true }).click()
    await expect(page.getByRole('dialog', { name: '测试执行' })).toBeHidden()
    const beforeCompile = await bar.boundingBox()
    await bar.locator('[data-action="compile"]').click()
    await expect(page.getByTestId('designer-info')).toContainText('编译与发布前检查通过')
    const afterCompile = await bar.boundingBox()
    expect(afterCompile.height).toBe(beforeCompile.height)
    expect(afterCompile.y).toBe(beforeCompile.y)
    await expect(page.getByRole('dialog', { name: '校验报告' })).toBeHidden()
    expect(data.compiled.at(-1)).toMatchObject({ sourceType: 'VERSION', sourceId: '81', modelJson: data.executed[0].modelJson })
    expect(data.saved).toHaveLength(0)
    await bar.locator('[data-action="save"]').click()
    await expect(page).toHaveURL(/sourceType=REVISION&sourceId=9001/)
    expect(data.saved).toHaveLength(1)
    expect(data.saved[0]).toMatchObject({ saveMode: 'NEW', sourceType: 'VERSION', sourceId: '81', requestId: expect.any(String) })
    expect(data.saved[0]).not.toHaveProperty('revisionId')
    await expect(page.getByTestId('designer-version-select')).toContainText('草稿')
    await expect(page.getByTestId('designer-version-select')).not.toContainText('999')
    await page.getByTestId('designer-version-select').click()
    const draftOption = page.getByRole('option', { name: /草稿 · 1/ })
    await expect(draftOption.getByRole('button', { name: /删除草稿/ })).toBeVisible()
    // 下拉层入场有缩放动画，父子矩形必须在同一帧读取。
    await expect(async () => {
      const { verticalOffset, rightOverflow } = await draftOption.evaluate(option => {
        const optionBox = option.getBoundingClientRect()
        const deleteBox = option.querySelector('.delete-draft').getBoundingClientRect()
        return {
          verticalOffset: Math.abs(deleteBox.y + deleteBox.height / 2 - optionBox.y - optionBox.height / 2),
          rightOverflow: deleteBox.right - optionBox.right
        }
      })
      expect(verticalOffset).toBeLessThanOrEqual(1)
      expect(rightOverflow).toBeLessThanOrEqual(0)
    }).toPass()
    await page.getByRole('combobox', { name: '选择规则版本' }).press('Escape')
    await page.reload()
    await expect(page.getByTestId('designer-version-select')).toContainText('草稿')
    expect(data.saved).toHaveLength(1)
    harness.assertClean()
  })
}

for (const route of ['table', 'flow', 'tree', 'script']) {
  test(`${route} 编译错误在弹窗展示，关闭报告后操作栏保持高度`, async ({ page }) => {
    const [, id] = designers.find(item => item[0] === route)
    const data = fixtures(id)
    const issue = { code: 'COMPILE_FAILED', message: '表达式缺少右括号', path: '$.script' }
    data.apiData.set(`POST /api/rule/definition/${id}/designer/compile`, {
      compileSuccess: false, compileMessage: issue.message,
      preflightReport: { valid: false, errors: [issue], warnings: [] }
    })
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.setViewportSize({ width: 1600, height: 1000 })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}`)
    const bar = page.locator('main .rule-designer-actions')
    await expect(bar.locator('[data-action="compile"]')).toBeEnabled()
    const before = await bar.boundingBox()
    await bar.locator('[data-action="compile"]').click()
    const report = page.getByRole('dialog', { name: '校验报告' })
    await expect(report).toContainText(issue.message)
    await expect(bar.locator('.validation-report')).toHaveCount(0)
    await report.getByRole('button', { name: '关闭', exact: true }).click()
    await expect(report).toBeHidden()
    const after = await bar.boundingBox()
    expect(after.height).toBe(before.height)
    expect(after.y).toBe(before.y)
    expect(data.saved).toHaveLength(0)
    harness.assertClean()
  })
}

for (const route of ['flow', 'tree']) {
  test(`${route} 切换全局或单边线型时标签随实际路径移动并随草稿保存`, async ({ page }) => {
    const [, id] = designers.find(item => item[0] === route)
    const data = fixtures(id)
    const nodes = [
      { id: 'source', type: 'exclusive-gateway', x: 200, y: 200 },
      { id: 'a', type: 'script-task', x: 600, y: 380 },
      { id: 'b', type: 'script-task', x: 600, y: 100 },
    ]
    const edges = ['a', 'b'].map(target => ({
      id: target + '-edge', type: 'polyline', sourceNodeId: 'source', targetNodeId: target,
      sourceAnchorId: 'source_1', targetAnchorId: target + '_0',
      text: { value: target, x: 330, y: target === 'a' ? 260 : 140 },
      properties: { conditionName: target, ...(target === 'b' ? { edgeLineType: 'polyline' } : {}) },
    }))
    data.apiData.set(`/api/rule/definition/${id}/versions/81`, { id: 81, version: 1, modelJson: JSON.stringify({ logicflow: { nodes, edges } }) })
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}`)
    const edge = target => page.locator(`.${route}-canvas .lf-edge:not(.lf-mini-map .lf-edge)`)
      .filter({ has: page.locator(`[marker-end="url(#marker-end-${target}-edge)"]`) })
    const geometry = target => edge(target).evaluate(element => {
      const label = element.querySelector('.lf-line-text text')
      const x = Number(label.getAttribute('x')), y = Number(label.getAttribute('y'))
      const shape = element.querySelector('[marker-end]')
      const length = shape.getTotalLength()
      let distance = Infinity
      for (let i = 0; i <= 512; i++) {
        const point = shape.getPointAtLength(length * i / 512)
        distance = Math.min(distance, Math.hypot(x - point.x, y - point.y))
      }
      return { x, y, tag: shape.tagName, distance }
    })
    const choose = async (select, name) => {
      await select.click()
      const list = await select.getByRole('combobox').getAttribute('aria-controls')
      await page.locator(`[id="${list}"]`).getByRole('option', { name, exact: true }).click()
    }
    const globalSelect = page.locator('.toolbar-edge-select')
    const pinned = await geometry('b')
    for (const [name, tag] of [['直线', 'line'], ['弧线', 'path'], ['折线', 'polyline']]) {
      await choose(globalSelect, name)
      const position = await geometry('a')
      expect(position.tag).toBe(tag)
      expect(position.distance).toBeLessThan(1)
      expect(await geometry('b')).toEqual(pinned)
    }

    await edge('b').locator('.lf-line-text').click()
    const singleSelect = page.locator('.edge-properties-editor:visible .el-select').first()
    for (const [name, tag] of [['弧线', 'path'], ['跟随全局', 'polyline']]) {
      await choose(singleSelect, name)
      const position = await geometry('b')
      expect(position.tag).toBe(tag)
      expect(position.distance).toBeLessThan(1)
    }
    const saved = await geometry('b')
    await page.locator('main .rule-designer-actions [data-action="save"]').click()
    await expect(page).toHaveURL(/sourceId=9001/)
    await page.reload()
    expect(await geometry('b')).toEqual(saved)
    harness.assertClean()
  })
}

for (const route of ['flow', 'tree']) for (const direction of ['right', 'bottom']) {
  test(`${route} ${direction} 美化后分支在实际网格画布中等距居中`, async ({ page }) => {
    const [, id] = designers.find(item => item[0] === route)
    const data = fixtures(id)
    const nodes = [
      { id: 'root', type: 'exclusive-gateway', x: 300, y: 300, properties: { nodeName: '分支中心' } },
      { id: 'a', type: 'script-task', x: 520, y: 300, properties: { nodeName: '分支 A' } },
      { id: 'b', type: 'script-task', x: 520, y: 460, properties: { nodeName: '分支 B' } },
    ]
    const edges = ['a', 'b'].map(target => ({
      id: `root-${target}`, type: 'polyline', sourceNodeId: 'root', targetNodeId: target,
      sourceAnchorId: `root_${direction === 'right' ? 1 : 2}`,
      targetAnchorId: `${target}_${direction === 'right' ? 3 : 0}`,
      properties: target === 'a' ? { conditionName: '达标', conditionExpr: 'score >= 600' } : {}
    }))
    data.apiData.set(`/api/rule/definition/${id}/versions/81`, { id: 81, version: 1, modelJson: JSON.stringify({ logicflow: { nodes, edges } }) })
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}`)
    const canvasNodes = page.locator(`.${route}-canvas .lf-node:not(.lf-mini-map .lf-node)`)
    await expect(canvasNodes).toHaveCount(3)
    await page.getByRole('button', { name: '一键美化', exact: true }).click()
    const readPositions = () => canvasNodes.evaluateAll(elements => Object.fromEntries(elements.map(element => {
      const box = element.querySelector('circle, rect, polygon').getBBox()
      return [element.querySelector('title').textContent, { x: box.x + box.width / 2, y: box.y + box.height / 2 }]
    })))
    const axis = direction === 'right' ? 'y' : 'x'
    const positions = await readPositions()
    expect((positions['分支 A'][axis] + positions['分支 B'][axis]) / 2).toBe(positions['分支中心'][axis])
    expect(positions['分支 A'][axis]).not.toBe(positions['分支 B'][axis])
    await page.getByRole('button', { name: '一键美化', exact: true }).click()
    expect(await readPositions()).toEqual(positions)
    const label = page.locator(`.${route}-canvas .lf-line-text:not(.lf-mini-map .lf-line-text)`).filter({ hasText: '达标' })
    await expect(label.locator('rect')).toHaveCSS('fill', 'none')
    await expect(label.locator('text').first()).toHaveCSS('paint-order', /^stroke/)
    await expect(label.locator('text').first()).not.toHaveCSS('stroke', 'none')
    await label.hover()
    await expect(label.locator('rect')).toHaveCSS('fill', 'none')
    await label.click()
    await expect(page.getByPlaceholder('如：是、否、金额>500')).toHaveValue('达标')
    await expect(label.locator('rect')).toHaveCSS('fill', 'none')
    expect(data.saved).toHaveLength(0)
    harness.assertClean()
  })
}

for (const route of ['flow', 'tree']) for (const direction of ['right', 'bottom']) {
  test(`${route} ${direction} 美化统一折线主干并将中间节点居中，保存重载保留路径`, async ({ page }) => {
    const [, id] = designers.find(item => item[0] === route)
    const data = fixtures(id)
    const point = (main, cross) => direction === 'right' ? { x: main, y: cross } : { x: cross, y: main }
    const nodes = [
      { id: 'root', type: 'exclusive-gateway', ...point(300, 300), properties: { nodeName: '是否有违' } },
      { id: 'd', type: 'script-task', ...point(540, 180), properties: { nodeName: '信用等级D' } },
      { id: 'middle', type: 'exclusive-gateway', ...point(540, 420), properties: { nodeName: '合规评分' } },
      ...['a', 'b', 'c'].map((id, index) => ({ id, type: 'script-task', ...point(780, 260 + index * 160), properties: { nodeName: `信用等级${id.toUpperCase()}` } }))
    ]
    const edges = [['root', 'd'], ['root', 'middle'], ['middle', 'a'], ['middle', 'b'], ['middle', 'c']]
      .map(([source, target]) => ({
        id: `${source}-${target}`, type: 'polyline', sourceNodeId: source, targetNodeId: target,
        sourceAnchorId: `${source}_${direction === 'right' ? 1 : 2}`,
        targetAnchorId: `${target}_${direction === 'right' ? 3 : 0}`, properties: {}
      }))
    data.apiData.set(`/api/rule/definition/${id}/versions/81`, { id: 81, version: 1, modelJson: JSON.stringify({ logicflow: { nodes, edges } }) })
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.setViewportSize({ width: 1600, height: 1000 })
    await page.goto(`http://tianshu.local/index.html#/designer/${route}/${id}`)
    const canvas = page.locator(`.${route}-canvas`)
    await expect(canvas.locator('.lf-node:not(.lf-mini-map .lf-node)')).toHaveCount(6)
    const geometry = () => canvas.evaluate(element => {
      const paths = Object.fromEntries([...element.querySelectorAll('.lf-edge polyline[marker-end]')]
        .filter(edge => !edge.closest('.lf-mini-map'))
        .map(edge => [edge.getAttribute('marker-end').match(/#marker-end-(.+)\)/)[1], edge.getAttribute('points').trim().split(/\s+/).map(point => point.split(',').map(Number))]))
      const middle = [...element.querySelectorAll('.lf-node')].find(node => !node.closest('.lf-mini-map') && node.querySelector('title')?.textContent === '合规评分')
      const bounds = middle.querySelector('polygon').getBBox()
      return { paths, center: [bounds.x + bounds.width / 2, bounds.y + bounds.height / 2] }
    })
    const axis = direction === 'right' ? 0 : 1
    const cross = 1 - axis
    const lane = points => points.slice(1).map((p, i) => ({ p, previous: points[i] }))
      .filter(({ p, previous }) => p[axis] === previous[axis])
      .sort((a, b) => Math.abs(b.p[cross] - b.previous[cross]) - Math.abs(a.p[cross] - a.previous[cross]))[0]?.p[axis]
    await page.getByRole('button', { name: '一键美化', exact: true }).click()
    const result = await geometry()
    const before = lane(result.paths['root-middle'])
    const after = lane(result.paths['middle-a'])
    expect(lane(result.paths['root-d'])).toBe(before)
    expect(lane(result.paths['middle-c'])).toBe(after)
    expect(result.center[axis]).toBe((before + after) / 2)
    await page.getByRole('button', { name: '一键美化', exact: true }).click()
    expect(await geometry()).toEqual(result)
    await page.locator('main .rule-designer-actions [data-action="save"]').click()
    await expect(page).toHaveURL(/sourceId=9001/)
    await page.reload()
    await expect(canvas.locator('.lf-node:not(.lf-mini-map .lf-node)')).toHaveCount(6)
    expect(await geometry()).toEqual(result)
    harness.assertClean()
  })
}

async function openFlowDrawing(page, graph) {
  const data = fixtures(103)
  data.apiData.set('/api/rule/definition/103/versions/81', {
    id: 81, version: 1, modelJson: JSON.stringify({ logicflow: graph, defaultEdgeLineType: 'polyline' })
  })
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const harness = await installDistRoutes(page, { apiData: data.apiData, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
  await page.setViewportSize({ width: 1920, height: 1200 })
  await page.goto(`${origin}/#/designer/flow/103`)
  const canvas = page.locator('.flow-canvas')
  await expect(canvas.locator('.lf-node:not(.lf-mini-map .lf-node)')).toHaveCount(graph.nodes.length, { timeout: 25000 })
  return { canvas, harness }
}

test('历史授信流程一键美化后八条入边共用汇合通道，各自标签可点选并随草稿重开', async ({ page }) => {
  const graph = archivedStrategyDrawing('legacy-CREDIT_ADMISSION')
  const target = graph.nodes.find(node => node.properties.nodeName === '授信结论分层')
  const branches = graph.edges.filter(edge => edge.targetNodeId === target.id)
  expect(graph.nodes).toHaveLength(33)
  expect(branches).toHaveLength(8)
  const { canvas, harness } = await openFlowDrawing(page, graph)
  const beautify = page.getByRole('button', { name: '一键美化', exact: true })
  const shape = id => canvas.locator(`.lf-edge:not(.lf-mini-map .lf-edge) polyline[marker-end="url(#marker-end-${id})"]`)
  const readBranch = id => shape(id).evaluate(line => {
    const points = Array.from(line.points, ({ x, y }) => ({ x, y }))
    // 忽略圆角采样点，从 SVG 直接读取各直线段所在的水平行和垂直列。
    const legs = points.slice(1).flatMap((point, i) => {
      const prev = points[i]
      if (point.x === prev.x && point.y !== prev.y) return [{ x: point.x }]
      if (point.y === prev.y && point.x !== prev.x) return [{ y: point.y }]
      return []
    })
    const label = line.closest('.lf-edge').querySelector('.lf-line-text text')
    return {
      start: points[0], end: points.at(-1), legs,
      label: label && { x: Number(label.getAttribute('x')), y: Number(label.getAttribute('y')), value: label.textContent },
    }
  })
  const readBranches = () => Promise.all(branches.map(edge => readBranch(edge.id)))
  await beautify.click()
  const paths = await readBranches()
  const port = paths[0].end
  const verticalLeg = paths.flatMap(path => path.legs).find(leg => 'x' in leg)
  expect(verticalLeg).toBeDefined()
  const trunk = verticalLeg.x
  expect(port.x - trunk).toBeGreaterThanOrEqual(80)
  for (const { start, end, legs } of paths) {
    expect(start.x).toBeLessThan(trunk)
    expect(end).toEqual(port)
    expect(legs).toEqual(start.y === port.y ? [{ y: port.y }] : [{ y: start.y }, { x: trunk }, { y: port.y }])
  }
  // 原图的八条汇入连线都没有文字；业务人员可在每条独立支段上选中该边并命名。
  const conditionName = page.getByPlaceholder('如：是、否、金额>500')
  const names = branches.map(edge => graph.nodes.find(node => node.id === edge.sourceNodeId).properties.nodeName)
  for (const [i, edge] of branches.entries()) {
    const { start } = paths[i]
    const { x, y } = await shape(edge.id).evaluate((line, p) => {
      const screen = new DOMPoint(p.x, p.y).matrixTransform(line.getScreenCTM())
      return { x: screen.x, y: screen.y }
    }, { x: (start.x + trunk) / 2, y: start.y })
    await page.mouse.click(x, y)
    await expect(conditionName).toHaveValue('')
    await conditionName.fill(names[i])
    await page.getByRole('button', { name: '关闭属性面板' }).click()
    await expect(conditionName).toBeHidden()
  }
  await beautify.click()
  const labeled = await readBranches()
  for (const [i, branch] of labeled.entries()) {
    expect(branch).toEqual({ ...paths[i], label: { x: (paths[i].start.x + trunk) / 2, y: paths[i].start.y, value: names[i] } })
  }
  for (const name of [names[0], names.at(-1)]) {
    await canvas.locator('.lf-line-text:not(.lf-mini-map .lf-line-text)').getByText(name, { exact: true }).click()
    await expect(conditionName).toHaveValue(name)
    await page.getByRole('button', { name: '关闭属性面板' }).click()
    await expect(conditionName).toBeHidden()
  }
  await page.locator('main .rule-designer-actions [data-action="save"]').click()
  await expect(page).toHaveURL(/sourceId=9001/)
  await page.reload()
  expect(await readBranches()).toEqual(labeled)
  harness.assertClean()
})

test('一键美化后直线、混向折线及弧线标签落在实际 SVG 路径的弧长中点', async ({ page }) => {
  const types = ['line', 'polyline', 'bezier']
  const graph = {
    nodes: [
      { id: 'gate', type: 'exclusive-gateway', x: 200, y: 200 },
      ...types.map((id, i) => ({ id, type: 'script-task', x: 520, y: 200 + 120 * i }))
    ],
    edges: types.map(type => ({
      id: type + '-edge', type, sourceNodeId: 'gate', targetNodeId: type, sourceAnchorId: 'gate_1', targetAnchorId: type + '_0',
      properties: { edgeLineType: type, conditionName: type }, text: { value: type, x: 10, y: 10 }
    }))
  }
  const { canvas, harness } = await openFlowDrawing(page, graph)
  await page.getByRole('button', { name: '一键美化', exact: true }).click()
  await expect(page.getByText(/画布已根据连线锚点自动排布/)).toBeVisible()
  for (const [i, expectedTag] of ['line', 'polyline', 'path'].entries()) {
    const shape = canvas.locator(`.lf-edge:not(.lf-mini-map .lf-edge) [marker-end="url(#marker-end-${types[i]}-edge)"]`)
    expect(await shape.evaluate(path => path.tagName)).toBe(expectedTag)
    await expect.poll(() => shape.evaluate(path => {
      const center = path.getPointAtLength(path.getTotalLength() / 2)
      const text = path.closest('.lf-edge').querySelector('.lf-line-text text')
      return Math.hypot(Number(text.getAttribute('x')) - center.x, Number(text.getAttribute('y')) - center.y)
    }), { message: types[i] + ' 标签与实际中点的像素偏差' }).toBeLessThan(1)
  }
  harness.assertClean()
})

for (const mode of ['NEW', 'NEW_FIXED']) test(`规则新增发布 ${mode}，取消后重开默认设为最新版`, async ({ page }) => {
  const data = fixtures(109)
  const harness = await installDistRoutes(page, { apiData: data.apiData })
  await page.goto('http://tianshu.local/index.html#/designer/script/109?projectId=1')
  const bar = page.locator('main .rule-designer-actions')
  await expect(bar.locator('[data-action="save"]')).toBeEnabled()
  await editScript(page, 'return 17;')
  await bar.locator('[data-action="save"]').click()
  await expect(page).toHaveURL(/sourceId=9001/)
  const dialog = page.getByRole('dialog', { name: '发布规则', exact: true })
  const check = dialog.getByRole('checkbox', { name: '设为最新版' })
  for (const retry of [false, true]) {
    await bar.locator('[data-action="publish"]').click()
    await expect(check).toBeChecked()
    if (!retry || mode === 'NEW_FIXED') {
      await dialog.getByText('设为最新版', { exact: true }).click()
      await expect(check).not.toBeChecked()
      await expect(dialog).toContainText('保留原最新版')
    }
    if (!retry) {
      await dialog.locator('[data-action="cancel-choice"]').click()
      await expect(dialog).toBeHidden()
      expect(data.published).toHaveLength(0)
    }
  }
  await dialog.locator('[data-action="confirm-publish"]').click()
  await expect.poll(() => data.published.length).toBe(1)
  expect(data.published[0]).toEqual({ revisionId: '9001', lockVersion: 1, publishMode: mode, comment: '' })
  harness.assertClean()
})

test('草稿新增与覆盖、取消切版、保存并切换、发布绑定请求', async ({ page }) => {
  const data = fixtures(109)
  const harness = await installDistRoutes(page, { apiData: data.apiData })
  await page.goto('http://tianshu.local/index.html#/designer/script/109?projectId=1')
  const bar = page.locator('main .rule-designer-actions')
  await expect(bar.locator('[data-action="save"]')).toBeEnabled()
  await editScript(page, 'result = 1;')
  await bar.locator('[data-action="save"]').click()
  await expect(page).toHaveURL(/sourceId=9001/)
  await editScript(page, 'result = 2;')
  await bar.locator('[data-action="save"]').click()
  const save = page.getByRole('dialog', { name: '保存草稿', exact: true })
  await save.getByText('覆盖当前草稿', { exact: true }).click()
  await save.locator('[data-action="confirm-save"]').click()
  await expect(page.getByTestId('designer-info')).toContainText('草稿已保存')
  expect(data.saved[1]).toMatchObject({ saveMode: 'OVERWRITE', revisionId: '9001', lockVersion: 1, sourceType: 'REVISION', sourceId: '9001' })
  await editScript(page, 'result = 3;')
  await page.getByTestId('designer-version-select').click()
  await page.getByRole('option', { name: '生产 · 1', exact: true }).click()
  const switching = page.getByRole('dialog', { name: '切换版本', exact: true })
  await switching.locator('[data-action="cancel-choice"]').click()
  await expect(page).toHaveURL(/sourceId=9001/)
  expect(data.saved).toHaveLength(2)
  await page.getByTestId('designer-version-select').click()
  await page.getByRole('option', { name: '生产 · 1', exact: true }).click()
  await switching.getByText('另存为新草稿', { exact: true }).click()
  await expect(switching.getByRole('radio', { name: '另存为新草稿', exact: true })).toBeChecked()
  await switching.locator('[data-action="confirm-save"]').click()
  await expect(page).toHaveURL(/sourceType=VERSION&sourceId=81/)
  expect(data.saved[2]).toMatchObject({ saveMode: 'NEW', sourceId: '9001' })
  await page.getByTestId('designer-version-select').click()
  await page.getByRole('option', { name: /草稿 · 2/ }).click()
  await expect(page).toHaveURL(/sourceId=9002/)
  await bar.locator('[data-action="publish"]').click()
  const publish = page.getByRole('dialog', { name: '发布规则', exact: true })
  await publish.getByText('覆盖已有版本', { exact: true }).click()
  await publish.getByText('选择覆盖版本', { exact: true }).click()
  await page.getByRole('option', { name: '版本 v1', exact: true }).click()
  await expect(publish).toContainText('指定 v1 的引用将使用新修订')
  await expect(publish).toContainText('固定快照保持不变')
  await publish.getByRole('textbox', { name: '变更说明' }).fill('调整额度')
  await publish.locator('[data-action="confirm-publish"]').click()
  await expect(page.getByRole('dialog', { name: '已提交发布审批', exact: true }))
    .toContainText('当前配置已提交发布审批，审批通过后才会生效。已有生效版本保持不变。')
  expect(data.published[0]).toEqual({ revisionId: '9002', lockVersion: 1, publishMode: 'OVERWRITE', targetVersionId: '8001', targetGeneration: 3, comment: '调整额度' })
  expect(data.saved).toHaveLength(3)
  harness.assertClean()
})

for (const scheme of ['LIGHT', 'DARK']) test(`${scheme} 字段在左状态在右，按钮文字对比度达标`, async ({ page }) => {
  await page.addInitScript(colorScheme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({ schemaVersion: 1, colorScheme, accentPreset: 'LIQUID_PURPLE', sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false })), scheme)
  const data = fixtures(109)
  const harness = await installDistRoutes(page, { apiData: data.apiData })
  await page.goto('http://tianshu.local/index.html#/designer/script/109')
  await expect(page.locator('html')).toHaveAttribute('data-theme', scheme.toLowerCase())
  await expect(page.locator('main .rule-designer-actions [data-action="test"]')).toBeEnabled()
  const layout = await page.getByTestId('designer-info').evaluate(element => {
    const fields = element.firstElementChild.getBoundingClientRect(), status = element.lastElementChild.getBoundingClientRect()
    return { fieldsLeft: fields.left, statusLeft: status.left, fieldsTop: fields.top, statusTop: status.top }
  })
  expect(layout.fieldsLeft).toBeLessThan(layout.statusLeft)
  expect(layout.fieldsTop).toBe(layout.statusTop)
  const contrasts = await page.locator('main .rule-designer-actions button').evaluateAll(buttons => buttons.map(button => {
    const style = getComputedStyle(button)
    // color-mix 可能返回 color(srgb ...)，由浏览器解析后再计算对比度。
    const luminance = color => { const context = document.createElement('canvas').getContext('2d'); context.fillStyle = color; context.fillRect(0, 0, 1, 1); return [...context.getImageData(0, 0, 1, 1).data].slice(0, 3).map(n => n / 255).map(n => n <= .04045 ? n / 12.92 : ((n + .055) / 1.055) ** 2.4).reduce((sum, n, index) => sum + n * [.2126, .7152, .0722][index], 0) }
    const a = luminance(style.color), b = luminance(style.backgroundColor)
    return (Math.max(a, b) + .05) / (Math.min(a, b) + .05)
  }))
  contrasts.forEach(contrast => expect(contrast).toBeGreaterThanOrEqual(4.5))
  harness.assertClean()
})

test('改动草稿发布时连续完成保存选择和发布选择，取消发布保留已保存草稿', async ({ page }) => {
  const data = fixtures(109)
  const harness = await installDistRoutes(page, { apiData: data.apiData })
  await page.goto('http://tianshu.local/index.html#/designer/script/109')
  const bar = page.locator('main .rule-designer-actions')
  await expect(bar.locator('[data-action="save"]')).toBeEnabled()
  await editScript(page, 'return 1;')
  await bar.locator('[data-action="save"]').click()
  await expect(page).toHaveURL(/sourceId=9001/)
  await editScript(page, 'return 2;')
  await bar.locator('[data-action="publish"]').click()
  const save = page.getByRole('dialog', { name: '保存草稿', exact: true })
  await save.getByText('覆盖当前草稿', { exact: true }).click()
  await save.locator('[data-action="confirm-save"]').click()
  const publish = page.getByRole('dialog', { name: '发布规则', exact: true })
  await expect(publish).toBeVisible()
  await publish.locator('[data-action="cancel-choice"]').click()
  expect(data.saved).toHaveLength(2)
  expect(JSON.parse(data.saved[1].modelJson).script).toBe('return 2;')
  expect(data.published).toHaveLength(0)
  harness.assertClean()
})

for (const colorScheme of ['LIGHT', 'DARK']) for (const accentMode of ['CUSTOM_SOLID', 'CUSTOM_GRADIENT']) {
  test(`${colorScheme} ${accentMode} 操作按钮背景、文字、hover 和 focus 跟随主题`, async ({ page }, testInfo) => {
    const theme = { schemaVersion: 2, colorScheme, accentMode, accentPreset: 'THEME_BLUE', customSolidColor: '#FFE066', customGradientColors: ['#2639E9', '#873FF2'], customGradientType: 'LINEAR', customGradientAngle: 135, navigationLayout: 'LEFT', sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false }
    await page.addInitScript(theme => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme)), theme)
    const data = fixtures(109)
    data.apiData.set('/api/auth/console/preferences/theme', theme)
    const harness = await installDistRoutes(page, { apiData: data.apiData })
    await page.goto('http://tianshu.local/index.html#/designer/script/109')
    const bar = page.locator('main .rule-designer-actions')
    await expect(bar.locator('[data-action="test"]')).toBeEnabled()
    for (const button of await bar.locator('[data-action]').all()) {
      for (const state of ['normal', 'hover', 'focus']) {
        if (state === 'hover') await button.hover()
        if (state === 'focus') await button.focus()
        const colors = await button.evaluate(element => {
          const style = getComputedStyle(element)
          const luminance = color => { const context = document.createElement('canvas').getContext('2d'); context.fillStyle = color; context.fillRect(0, 0, 1, 1); return [...context.getImageData(0, 0, 1, 1).data].slice(0, 3).map(n => n / 255).map(n => n <= .04045 ? n / 12.92 : ((n + .055) / 1.055) ** 2.4).reduce((sum, n, i) => sum + n * [.2126, .7152, .0722][i], 0) }
          const a = luminance(style.color), b = luminance(style.backgroundColor)
          return { contrast: (Math.max(a, b) + .05) / (Math.min(a, b) + .05), image: style.backgroundImage, border: style.borderTopStyle }
        })
        expect(colors.contrast).toBeGreaterThanOrEqual(4.5)
        expect(colors.border).toBe('solid')
        if (await button.getAttribute('data-action') === 'publish' && accentMode === 'CUSTOM_GRADIENT') expect(colors.image).toContain('linear-gradient')
      }
    }
    await page.screenshot({ path: testInfo.outputPath('designer-theme.png') })
    harness.assertClean()
  })
}
