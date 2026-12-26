const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createOperationsApiData } = require('./support/operationsFixtures.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const permissions = ['account:ai-use', 'project:view', 'rule:view', 'rule:create', 'rule:edit', 'log:view', 'lineage:view']
const button = (root, name) => root.getByRole('button', { name, exact: true })

async function prepare(page, grants = permissions) {
  const apiData = createOperationsApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 8, username: 'reader', permissionVersion: 1, permissions: grants })
  apiData.set('/api/auth/console/preferences/theme', { ...DEFAULT_THEME_CONFIG, colorScheme: grants.includes('rule:create') ? 'LIGHT' : 'DARK' })
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/variable/project/0', [])
  apiData.set('/api/rule/function/project/0/all', [])
  return installDistRoutes(page, { origin, apiData, includePopups: true, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL) })
}

// 替换 Harness 服务和模型应答，浏览器按真实协议领取已预检的菜单查询并返回结果。
async function ask(page, question) {
  const action = { id: 'job', tool: 'inspect_navigation', mode: 'inspect', arguments: { keyword: question } }
  const bridge = origin + '/api/rule/ai/native-actions/'
  const reply = (route, data) => route.fulfill({ json: platformResponse(data) })
  await page.route(origin + '/api/rule/ai/plugins/native', r => reply(r, { channel: 'guide', url: origin + '/fixture' }))
  await page.route(origin + '/fixture', r => r.fulfill({ contentType: 'text/html', body: '<main>天枢</main>' }))
  // 没有后续任务，下一次长轮询保持等待。
  await page.route(bridge + 'next?*', () => {})
  await page.route(bridge + 'next?*', r => reply(r, action.id), { times: 1 })
  await page.route(bridge + 'claim', r => reply(r, { ...action, expiresAt: Date.now() + 30000 }))
  await page.route(bridge + 'complete', r => reply(r, null))
  return { response: page.waitForRequest(bridge + 'complete') }
}

for (const [entry, question, path, texts] of [
  ['/ai', '演示怎么新建一条规则', '/rule?aiGuide=create-rule', ['规则编码', '作用范围', '模型类型', '仅创建']],
  ['/rule', '演示单笔离线测试', '/test?aiGuide=offline-test', ['离线测试', '版本来源', 'JSON 编辑', '执行结果']],
  ['/ai', '为什么被拒绝', '/log?aiGuide=trace', ['执行明细', 'Trace ID', '查询', '表达式追踪树']],
  ['/rule', '查看上游依赖', '/lineage?aiGuide=lineage', ['节点类型', '起点', '方向', '业务 ID']],
]) {
  test(question + '，从助手查询到分步演示不写入业务数据', async ({ page }) => {
    const harness = await prepare(page)
    const { response } = await ask(page, question)
    await page.goto(origin + '/#' + entry)
    if (entry !== '/ai') await button(page, 'AI 助手').click()
    const receipt = (await response).postDataJSON()
    expect(receipt.success, receipt.error).toBe(true)
    const guide = receipt.data.data.pages[0]
    expect(guide.demoUrl).toBe(origin + '/#' + path)
    const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]:visible')
    await frame.locator('main').evaluate((main, url) => {
      const link = document.createElement('a')
      link.href = url
      link.target = '_blank'
      link.rel = 'noopener noreferrer'
      link.textContent = '分步演示'
      main.append(link)
    }, guide.demoUrl)
    const popup = page.waitForEvent('popup')
    await frame.getByRole('link', { name: '分步演示' }).click()
    const demoPage = await popup
    const tour = demoPage.locator('.ts-ai-tour')
    await expect(tour).toContainText(guide.why)
    for (const [index, text] of texts.entries()) {
      await expect(tour).toContainText(text)
      await expect(tour).toContainText('演示 ' + (index + 1) + ' / 4')
      await expect(tour.locator('small')).toHaveCount(0)
      const box = await tour.locator('.el-tour__content').boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width).toBeLessThanOrEqual(demoPage.viewportSize().width + 1)
      if (index === 2) {
        await button(tour, '上一步').click()
        await expect(tour).toContainText('演示 2 / 4')
        await button(tour, '下一步').click()
      }
      await button(tour, index === 3 ? '结束演示' : !index && path.startsWith('/rule') ? '查看新建表单' : '下一步').click()
    }
    await expect(tour).toBeHidden()
    if (path.startsWith('/rule')) {
      const dialog = demoPage.getByRole('dialog', { name: '新建规则' })
      await expect(dialog).toBeVisible()
      await button(dialog, '取消').click()
    }
    await demoPage.close()
    await expect(page).toHaveURL(origin + '/#' + entry)
    expect(harness.requests.filter(req => req.method !== 'GET' && !req.url.endsWith('/console/activity'))).toEqual([])
    harness.assertClean()
  })
}

test('无创建权限或链接与页面不匹配时不展示操作，窄屏可用 Esc 退出', async ({ page }) => {
  const harness = await prepare(page, ['account:ai-use', 'rule:view', 'lineage:view'])
  await page.setViewportSize({ width: 390, height: 780 })
  await page.goto(origin + '/#/rule?aiGuide=create-rule')
  await expect(button(page, 'AI 助手')).toBeVisible()
  await expect(page.locator('.ts-ai-tour')).toHaveCount(0)
  await page.goto(origin + '/#/rule?aiGuide=lineage')
  await expect(page.locator('.ts-ai-tour')).toHaveCount(0)
  await page.goto(origin + '/#/lineage?aiGuide=lineage')
  const tour = page.locator('.ts-ai-tour')
  await expect(tour).toContainText('节点类型')
  await page.keyboard.press('Escape')
  await expect(tour).toHaveCount(0)
  harness.assertClean()
})
