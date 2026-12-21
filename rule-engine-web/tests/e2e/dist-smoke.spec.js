const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')

test('登录页账密初始为空，填入后只有主动提交才发送登录请求', async ({ page }) => {
  let loginRequests = 0
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const { assertClean } = await installDistRoutes(page, {
    origin,
    liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([
      ['/api/auth/console/config', { loginEnabled: true, initializationRequired: false }],
      ['/api/auth/console/me', { userId: 1, username: 'e2e-user', permissions: ['project:view'], defaultPermissions: ['project:view'], projectAccessMode: 'ALL', globalEditable: true }],
      ['/api/auth/console/preferences/theme', null],
      ['POST /api/rule/console/activity', null],
      ['POST /api/auth/console/login', ({ request }) => {
        loginRequests++
        expect(request.postDataJSON()).toEqual({ username: 'e2e-user', password: 'E2E-only-password-123' })
        return null
      }],
    ]),
  })
  await page.goto(`${origin}/#/login`)
  const username = page.getByRole('textbox', { name: /用户名$/ })
  const password = page.getByLabel(/密码$/)
  await expect(username).toHaveValue('')
  await expect(password).toHaveValue('')
  expect(loginRequests).toBe(0)
  await username.fill('e2e-user')
  await password.fill('E2E-only-password-123')
  await password.blur()
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeEnabled()
  expect(loginRequests).toBe(0)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(/#\/project$/)
  expect(loginRequests).toBe(1)
  assertClean()
})

test('DSH 登录在新标签页完成后关闭回调页，原页面和未发送的内容保持不变', async ({ page, context }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const state = 'a'.repeat(43)
  const { assertClean } = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), includePopups: true,
    apiData: new Map([
      ['/api/auth/console/config', { loginEnabled: true }],
      ['/api/auth/console/me', { userId: 7, username: 'reader', permissions: ['account:ai-use', 'rule:view'] }],
      ['/api/auth/console/preferences/theme', null],
      ['/api/rule/definition/project-list/1', { records: [], total: 0 }],
      ['POST /api/rule/console/activity', true],
      ['/api/rule/ai/plugins/native', { url: origin + '/dsh-native/18767/?token=fixture' }],
    ]),
  })
  // 仿照 DSH 的 BrowserLogin.begin 预开标签页并切断 opener。
  await context.route(origin + '/dsh-native/18767/?token=fixture', route => route.fulfill({
    contentType: 'text/html; charset=utf-8',
    body: `<input placeholder="DSH 草稿"><button onclick="window.open('about:blank', '_blank').opener = null">登录</button>`,
  }))
  const callbacks = []
  await context.route(origin + '/dsh-native/18767/oauth/callback**', route => {
    callbacks.push(route.request().url())
    return route.fulfill({ status: 302, headers: { Location: origin + '/dsh/authorized' } })
  })
  const original = origin + '/#/rule?projectId=1'
  await page.goto(original)
  await expect(page.locator('[data-menu-path="/rule"]')).toHaveClass(/is-active/)
  await page.getByRole('button', { name: 'AI 助手', exact: true }).click()
  const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await frame.getByPlaceholder('DSH 草稿').fill('保留原文')
  const [popup] = await Promise.all([
    page.waitForEvent('popup'),
    frame.getByRole('button', { name: '登录' }).click(),
  ])
  const closed = popup.waitForEvent('close')
  await popup.goto(origin + '/oauth/callback?code=test%2B%2F%3D&state=' + state + '&port=18761&next=/dashboard')
  await closed
  expect(callbacks).toEqual([origin + '/dsh-native/18767/oauth/callback?code=test%2B%2F%3D&state=' + state])
  await expect(page).toHaveURL(original)
  await expect(frame.getByPlaceholder('DSH 草稿')).toHaveValue('保留原文')
  assertClean()
})

test('DSH 回调拒绝重复参数和跨域实例，授权失败时保留重试提示并清除地址中的授权码', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  let url = 'https://other.example.test/dsh-native/18767/'
  const { requests } = await installDistRoutes(page, {
    origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL),
    apiData: new Map([['/api/rule/ai/plugins/native', () => ({ url })]]),
  })
  const callbacks = []
  await page.route('**/dsh-native/**', route => {
    callbacks.push(route.request().url())
    // DSH 换取凭据失败时也会返回 HTTP 200 的说明页。
    return route.fulfill({ status: 200, contentType: 'text/html', body: '登录失败' })
  })
  const callback = origin + '/oauth/callback?code=fixture&state=' + 'b'.repeat(43)
  for (const suffix of ['&state=other', '&code=other', '&error=access_denied']) {
    await page.goto(callback + suffix)
    await expect(page.getByRole('status')).toContainText('重新登录')
    await expect(page).toHaveURL(origin + '/oauth/callback')
  }
  expect(requests).toHaveLength(0)
  await page.goto(callback)
  await expect(page.getByRole('status')).toContainText('重新登录')
  expect(callbacks).toHaveLength(0)
  url = origin + '/dsh-native/18767/'
  await page.goto(callback)
  await expect(page.getByRole('status')).toContainText('重新登录')
  await expect(page).toHaveURL(origin + '/oauth/callback')
  expect(callbacks).toHaveLength(1)
})

test('根路由默认进入数据看板并完成三分区加载', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page)
  await page.goto('http://tianshu.local/index.html#/')

  await expect(page).toHaveURL(/#\/dashboard$/)
  await expect(page.locator('[data-menu-path="/dashboard"]')).toHaveClass(/is-active/)
  await expect(page.getByText('进件数', { exact: true })).toBeVisible()
  await expect(page.getByText('规则执行耗时分布', { exact: true })).toBeVisible()
  await expect(page.getByText('规则集命中规则 TOP', { exact: true })).toBeVisible()
  assertClean()
})

test('生产构建可加载并完成核心管理页面导航', async ({ page }) => {
  const pageErrors = []
  const consoleErrors = []
  page.on('pageerror', error => pageErrors.push(error.message))
  page.on('console', message => {
    if (message.type() === 'error') consoleErrors.push(message.text())
  })

  const { assertClean } = await installDistRoutes(page)
  await page.goto('http://tianshu.local/index.html#/project')

  await expect(page.locator('.sidebar-brand')).toContainText('天枢决策引擎')
  await expect(page.locator('[data-menu-path="/project"]')).toHaveClass(/is-active/)
  await expect(page.getByText('E2E 项目', { exact: true })).toBeVisible()

  await page.locator('[data-menu-path="/rule"]').click()
  await expect(page).toHaveURL(/#\/rule$/)
  await expect(page.locator('[data-menu-path="/rule"]')).toHaveClass(/is-active/)

  await page.locator('[data-menu-path="/model"]').click()
  await expect(page).toHaveURL(/#\/model$/)
  await expect(page.locator('[data-menu-path="/model"]')).toHaveClass(/is-active/)
  await expect(page.getByText('模型管理', { exact: true }).last()).toBeVisible()

  expect(pageErrors).toEqual([])
  expect(consoleErrors).toEqual([])
  assertClean()
})

test('未配置的模拟接口会被严格验收检出', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page)
  await page.goto('http://tianshu.local/index.html#/project')
  await page.evaluate(() => fetch('/api/e2e-unexpected'))

  expect(() => assertClean()).toThrow('/api/e2e-unexpected')
})

test('模拟接口会校验 HTTP 方法', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, {
    apiData: new Map([['/api/e2e-method', { ok: true }]])
  })
  await page.goto('http://tianshu.local/index.html#/project')
  await page.evaluate(() => fetch('/api/e2e-method', { method: 'POST' }))

  expect(() => assertClean()).toThrow('POST /api/e2e-method (expected GET)')
})
