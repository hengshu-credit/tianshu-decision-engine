const { expect, test } = require('@playwright/test')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { archivedStrategyDrawing } = require('../fixtures/archivedStrategyDrawing.cjs')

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
    const rendered = await edges.evaluateAll(lines => lines.map(line => ({
      points: Array.from(line.points, p => [p.x, p.y]),
      label: line.closest('.lf-edge').querySelector('text')?.getBBox(),
    })).map(e => ({
      points: e.points,
      label: e.label ? [e.label.x, e.label.y, e.label.width, e.label.height] : null,
    })))
    const segments = rendered.flatMap(({ points }, id) => points.slice(1).map((end, i) => ({ id, start: points[i], end })))
    for (const [i, segment] of segments.entries()) {
      const { start, end } = segment
      for (const other of segments.slice(i + 1)) {
        if (other.id === segment.id) continue
        const cross = start[0] === end[0] ? 0 : 1
        if (start[cross] !== other.start[cross] || start[cross] !== other.end[cross]) continue
        const axis = 1 - cross
        const shared = Math.min(Math.max(start[axis], end[axis]), Math.max(other.start[axis], other.end[axis])) -
          Math.max(Math.min(start[axis], end[axis]), Math.min(other.start[axis], other.end[axis]))
        expect(shared, '两条业务连线重合过长').toBeLessThanOrEqual(30)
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
