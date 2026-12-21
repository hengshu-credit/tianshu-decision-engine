const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDesignerApiData } = require('./support/designerFixtures.cjs')

for (const [type, id] of [['tree', 102], ['flow', 103]]) {
  test(type + ' 分支按 P 值判断，编辑完成才排序，兜底锁定并保留到重载', async ({ page }) => {
    const apiData = createDesignerApiData()
    const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
    const route = '/api/rule/definition/' + id
    const revision = apiData.get(route + '/revisions')[0]
    const nodes = [
      { id: 'start', type: 'start-event', x: 80, y: 280, properties: { nodeName: '开始' } },
      { id: 'gate', type: 'exclusive-gateway', x: 240, y: 280, properties: { nodeName: '年龄判断' } },
      ...['other', 'young', 'adult'].map((key, i) => ({
        id: key, type: 'end-event', x: 640, y: 120 + 160 * i, properties: { nodeName: '返回' + i },
      })),
    ]
    const edges = [
      { id: 'entry', sourceNodeId: 'start', targetNodeId: 'gate' },
      ...[['other', '', 1], ['young', 'age >= 16', 20], ['adult', 'age >= 18', 10]].map(([target, expr, priority]) => ({
        id: 'to-' + target, sourceNodeId: 'gate', targetNodeId: target,
        properties: { conditionName: target, conditionExpr: expr, priority },
      })),
    ]
    revision.modelJson = JSON.stringify({ logicflow: { nodes, edges } })
    apiData.get('/api/rule/definition/content/' + id).modelJson = revision.modelJson
    apiData.set(route + '/revisions/' + revision.id, () => revision)
    apiData.set('POST ' + route + '/designer/drafts', ({ request }) => {
      revision.modelJson = request.postDataJSON().modelJson
      revision.lockVersion++
      return { revision, issues: [] }
    })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
    await page.setViewportSize({ width: 1740, height: 960 })
    await page.goto(origin + '/#/designer/' + type + '/' + id)
    const canvas = page.locator('.' + type + '-canvas')
    const gate = canvas.locator('.lf-node:not(.lf-mini-map .lf-node)').filter({ hasText: '年龄判断' })
    const captions = canvas.locator('.lf-edge:not(.lf-mini-map .lf-edge) text')
    const cards = page.locator('.gateway-branch')
    const order = () => cards.evaluateAll(items => items.map(item => item.dataset.edgeId))
    const card = key => page.locator('[data-edge-id="to-' + key + '"]')
    const priority = key => card(key).getByRole('spinbutton')
    const initial = ['to-adult', 'to-young', 'to-other']
    await expect(captions.filter({ hasText: 'P10 · adult' })).toHaveCount(1)
    await gate.click()
    await expect.poll(order).toEqual(initial)
    await expect(priority('other')).toBeDisabled()
    for (const action of ['上移', '下移']) await expect(card('other').getByRole('button', { name: action })).toBeDisabled()
    await expect(card('young').getByRole('button', { name: '下移' })).toBeDisabled()
    await priority('young').fill('1')
    await expect(priority('young')).toBeFocused()
    await expect(card('young').locator('.edge-priority')).toHaveText('P20')
    expect(await order()).toEqual(initial)
    await priority('young').press('5')
    await priority('young').press('Enter')
    await expect(captions.filter({ hasText: 'P15 · young' })).toHaveCount(1)
    await priority('adult').fill('30')
    expect(await order()).toEqual(initial)
    await priority('adult').press('Tab')
    await expect.poll(order).toEqual(['to-young', 'to-adult', 'to-other'])
    await expect(captions.filter({ hasText: 'P30 · adult' })).toHaveCount(1)
    await card('adult').getByRole('button', { name: '上移' }).click()
    await expect.poll(order).toEqual(initial)
    await expect(captions.filter({ hasText: 'P10 · adult' })).toHaveCount(1)
    await expect(captions.filter({ hasText: 'P20 · young' })).toHaveCount(1)
    await priority('young').fill('5')
    await priority('young').press('Enter')
    await expect.poll(order).toEqual(['to-young', 'to-adult', 'to-other'])
    await page.getByRole('button', { name: '保存', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: '保存草稿', exact: true })
    await dialog.getByText('覆盖当前草稿', { exact: true }).click()
    await dialog.locator('[data-action="confirm-save"]').click()
    await expect(dialog).toBeHidden()
    const saved = JSON.parse(revision.modelJson)
    expect(saved.edges.find(e => e.id === 'to-young')).toMatchObject({ priority: 5, name: 'young', conditionExpression: 'age >= 16' })
    expect(saved.edges.find(e => e.id === 'to-other')).toMatchObject({ priority: 1, conditionExpression: '' })
    await page.reload()
    await expect(captions.filter({ hasText: 'P5 · young' })).toHaveCount(1)
    await gate.click()
    await expect.poll(order).toEqual(['to-young', 'to-adult', 'to-other'])
    await expect(priority('other')).toBeDisabled()
    await captions.filter({ hasText: 'other' }).click({ force: true })
    await expect(page.locator('.edge-properties-editor').getByRole('spinbutton')).toBeDisabled()
    assertClean()
  })
}
