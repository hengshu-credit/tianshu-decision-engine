const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')

test('规则血缘双向定位父子关系并按节点显示草稿和线上版本', async ({ page }) => {
  const apiData = createOperationsApiData()
  const child = { id: 'RULE:10', type: 'RULE', refId: 10, label: '评分子规则', code: 'child', hasDownstream: true }
  const parent = { id: 'RULE:11', type: 'RULE', refId: 11, label: '准入父规则', code: 'parent', hasUpstream: true }
  apiData.set('/api/rule/lineage/options', [child, parent].map(node => ({ ...node, id: node.refId, displayName: node.label })))
  apiData.set('/api/rule/lineage/graph', ({ url }) => ({
    startNode: url.searchParams.get('nodeId') === '10' ? child : parent, nodes: [child, parent],
    edges: ['工作区', '线上 v2'].map(label => ({ from: child.id, to: parent.id, label: '调用规则 · ' + label })),
  }))
  const harness = await installDistRoutes(page, { apiData })
  for (const [start, direction, relation] of [[child, 'DOWNSTREAM', '下游准入父规则'], [parent, 'UPSTREAM', '上游评分子规则']]) {
    await page.goto('http://tianshu.local/#/lineage?nodeType=RULE&nodeId=' + start.refId + '&direction=' + direction)
    await page.locator('.graph-canvas [data-node-id="' + start.id + '"]').click()
    const rows = page.getByTestId('lineage-node-info-panel').locator('.lineage-node-panel__related li')
    await expect(rows).toHaveCount(1)
    await expect(rows).toContainText([relation])
    await expect(rows).toContainText(['调用规则 · 工作区、调用规则 · 线上 v2'])
    await page.getByRole('button', { name: '关闭节点信息' }).click()
  }
  harness.assertClean()
})

test('血缘节点可多选、对齐和等距，连线随节点移动且美化可恢复原图', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createOperationsApiData()
  const graph = apiData.get('/api/rule/lineage/graph')
  graph.startNode.hasUpstream = true
  graph.nodes.push(
    { id: 'API:3', type: 'API', refId: 3, code: 'source', label: '来源' },
    { id: 'RULE:102', type: 'RULE', refId: 102, code: 'other', label: '另一规则' },
  )
  graph.edges.push(
    { from: 'API:3', to: 'VARIABLE:1', label: '取数' },
    { from: 'VARIABLE:1', to: 'RULE:102', label: '引用' },
  )
  const { assertClean } = await installDistRoutes(page, { origin, apiData, liveStatic: !!process.env.E2E_DEV_BASE_URL })
  await page.setViewportSize({ width: 1680, height: 1000 })
  await page.goto(`${origin}/#/lineage`)
  await page.getByRole('combobox', { name: '起点', exact: true }).click()
  await page.getByRole('option', { name: '年龄 (age)' }).click()
  await page.getByRole('button', { name: '生成血缘图' }).click()

  const node = id => page.locator(`.graph-canvas [data-node-id="${id}"]`)
  const source = node('API:3'), current = node('VARIABLE:1'), rule = node('RULE:101'), other = node('RULE:102')
  const position = elem => elem.evaluate(el => {
    const shape = el.closest('foreignObject')
    return [shape.x.baseVal.value, shape.y.baseVal.value]
  })
  await expect(current).toBeVisible()
  const original = await position(current)
  const unaffected = await position(other)
  const rect = await current.boundingBox()
  await page.mouse.move(rect.x + rect.width / 2, rect.y + rect.height / 2)
  await page.mouse.down()
  await page.mouse.move(rect.x + rect.width / 2 + 90, rect.y + rect.height / 2 + 75, { steps: 4 })
  await page.mouse.up()
  await expect.poll(() => position(current)).not.toEqual(original)

  const menu = page.getByRole('button', { name: '对齐与分布' })
  const item = name => page.getByRole('menuitem', { name, exact: true })
  await menu.click()
  await expect(item('顶对齐')).toBeDisabled()
  await page.keyboard.press('Escape')
  await source.click({ modifiers: ['Shift'] })
  await current.click({ modifiers: ['Control'] })
  await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(2)
  await menu.click()
  await expect(item('顶对齐')).toBeEnabled()
  await expect(item('横向等距')).toBeDisabled()
  await page.keyboard.press('Escape')
  await rule.click({ modifiers: ['Shift'] })
  const before = await Promise.all([source, current, rule].map(position))
  const top = Math.min(...before.map(([, y]) => y))
  await menu.click()
  await item('顶对齐').click()
  for (const [i, elem] of [source, current, rule].entries()) {
    await expect.poll(() => position(elem)).toEqual([before[i][0], top])
  }
  // 读取真实 SVG 端点，确认两段水平连线分别接到三个节点的侧面中心。
  const segments = await page.locator('.graph-canvas .lf-edge line').evaluateAll(lines =>
    lines.map(line => ['x1', 'y1', 'x2', 'y2'].map(attr => Number(line.getAttribute(attr)))),
  )
  expect(segments).toEqual(expect.arrayContaining([
    [before[0][0] + 200, top + 44, before[1][0], top + 44],
    [before[1][0] + 200, top + 44, before[2][0], top + 44],
  ]))

  const middle = (before[0][0] + before[2][0]) / 2
  expect(before[1][0]).not.toBe(middle)
  await menu.click()
  await item('横向等距').click()
  await expect.poll(() => position(current)).toEqual([middle, top])
  expect(await position(other)).toEqual(unaffected)
  await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(3)
  await page.locator('.toolbar-edge-select').click()
  await page.getByRole('option', { name: '弧线', exact: true }).click()
  await expect(page.locator('.graph-canvas .lf-edge:has(path[d*="C"])')).toHaveCount(3)
  expect(await position(current)).toEqual([middle, top])
  await page.getByRole('button', { name: '一键美化' }).click()
  await expect.poll(() => position(current)).toEqual(original)
  await current.click()
  await expect(page.getByTestId('lineage-node-info-panel')).toContainText('年龄')
  await page.getByRole('button', { name: '关闭节点信息' }).click()
  await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(0)
  await source.focus()
  await page.keyboard.press('Shift+Space')
  await current.focus()
  await page.keyboard.press('Shift+Enter')
  await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(2)
  await page.locator('.el-radio-button').filter({ hasText: '下游' }).click()
  await expect(source).toHaveCount(0)
  await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(1)
  await menu.click()
  await expect(item('顶对齐')).toBeDisabled()
  assertClean()
})
