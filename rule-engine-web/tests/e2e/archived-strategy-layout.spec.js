const { expect, test } = require('@playwright/test')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { archivedStrategyDrawing, checkArchivedMerge } = require('../fixtures/archivedStrategyDrawing.cjs')

// LogicFlow renders rounded corners as sampled polylines. Intersect the two
// adjacent straight SVG legs to recover each orthogonal bend in canvas coordinates.
function branchCorners(points) {
  const legs = points.slice(1).flatMap((end, index) => {
    const start = points[index]
    if (start.x === end.x && start.y !== end.y) return [{ axis: 'x', value: start.x }]
    if (start.y === end.y && start.x !== end.x) return [{ axis: 'y', value: start.y }]
    return []
  })
  return [points[0], ...legs.slice(1).flatMap((leg, index) => {
    const before = legs[index]
    return before.axis === leg.axis ? [] : [{ [leg.axis]: leg.value, [before.axis]: before.value }]
  }), points.at(-1)]
}

for (const name of ['legacy-CREDIT_ADMISSION', 'legacy-CREDIT_ADMISSION_PLUS', 'current-LLDJ', 'kyc-KYC_FACE_LIVENESS']) {
  test(name + ' 实际画布分支连线及条件标签可独立辨认', async ({ page }, testInfo) => {
    const graph = archivedStrategyDrawing(name)
    const modelJson = JSON.stringify({ logicflow: graph, defaultEdgeLineType: 'polyline' })
    const tree = name === 'current-LLDJ'
    const id = tree ? 102 : 103
    const apiData = createDesignerApiData()
    const revisions = apiData.get(`/api/rule/definition/${id}/revisions`)
    revisions[0].modelJson = modelJson
    apiData.get(`/api/rule/definition/content/${id}`).modelJson = modelJson
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const { assertClean } = await installDistRoutes(page, { apiData, origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
    await page.setViewportSize({ width: 1600, height: 1000 })
    await page.goto(`${origin}/#/designer/${tree ? 'tree' : 'flow'}/${id}`)
    const canvas = page.locator(tree ? '.tree-canvas' : '.flow-canvas')
    const edges = canvas.locator('.lf-edge:not(.lf-mini-map .lf-edge) polyline[marker-end]')
    await expect(edges).toHaveCount(graph.edges.length, { timeout: 25000 })
    const rendered = await edges.evaluateAll(lines => lines.map(line => {
      const text = line.closest('.lf-edge').querySelector('text'), label = text?.getBBox()
      return {
        id: line.getAttribute('marker-end').slice('url(#marker-end-'.length, -1),
        points: Array.from(line.points, p => ({ x: p.x, y: p.y })),
        center: text ? { x: Number(text.getAttribute('x')), y: Number(text.getAttribute('y')) } : null,
        label: label ? [label.x, label.y, label.width, label.height] : null,
      }
    }))
    const branches = new Map(rendered.map(e => [e.id, branchCorners(e.points)]))
    const onTrunk = checkArchivedMerge(expect, name, graph, branches)
    const segments = rendered.flatMap(({ points, id, center }) => {
      const parts = points.slice(1).map((end, i) => ({ id, start: points[i], end }))
      if (center) {
        const edge = graph.edges.find(e => e.id === id)
        const split = graph.nodes.find(n => n.id === edge.sourceNodeId).type === 'exclusive-gateway'
        const corners = branches.get(id)
        const segments = corners.slice(1).map((end, i) => ({ start: corners[i], end }))
        expect((split ? segments.slice(-1) : segments).some(({ start, end }) =>
          (start.x + end.x) / 2 === center.x && (start.y + end.y) / 2 === center.y), '实际画布标签须位于支段中点').toBe(true)
      }
      return parts
    })
    for (const [i, segment] of segments.entries()) {
      const { start, end } = segment
      for (const other of segments.slice(i + 1)) {
        if (other.id === segment.id) continue
        const cross = start.x === end.x ? 'x' : 'y'
        if (start[cross] !== other.start[cross] || start[cross] !== other.end[cross]) continue
        const axis = cross === 'x' ? 'y' : 'x'
        const low = Math.max(Math.min(start[axis], end[axis]), Math.min(other.start[axis], other.end[axis]))
        const high = Math.min(Math.max(start[axis], end[axis]), Math.max(other.start[axis], other.end[axis]))
        if (!onTrunk(segment.id, other.id, axis, start[cross], low, high)) {
          expect(high - low, '两条业务连线在汇合干线外重合过长').toBeLessThanOrEqual(30)
        }
      }
    }
    const labels = rendered.map(({ label }) => label).filter(label => label && label[2] > 0 && label[3] > 0)
    expect(labels.length).toBe(graph.edges.filter(e => e.text?.value).length)
    for (const [i, [x, y, w, h]] of labels.entries()) {
      for (const [ox, oy, ow, oh] of labels.slice(i + 1)) {
        expect(x + w <= ox || ox + ow <= x || y + h <= oy || oy + oh <= y, '条件标签相互遮挡').toBe(true)
      }
    }
    await canvas.screenshot({ path: testInfo.outputPath(name + '.png') })
    const branch = canvas.locator('.lf-edge:not(.lf-mini-map .lf-edge) text').filter({ hasText: graph.edges.find(e => e.text?.value).text.value }).first()
    await branch.click({ force: true })
    await expect(page.getByText('连线属性', { exact: true }).first()).toBeVisible()
    assertClean()
  })
}
