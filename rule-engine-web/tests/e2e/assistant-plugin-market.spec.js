const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
const useAi = 'account:ai-use'

test('插件管理嵌入 dsh-market 原生页面', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false })
  apiData.set('GET /api/rule/ai/plugins', { entries: [] })
  await installDistRoutes(page, { origin, liveStatic, apiData })
  let nativeCalls = 0
  await page.route(origin + '/api/rule/ai/plugins/native', route => {
    nativeCalls += 1
    if (nativeCalls === 1) return route.fulfill({ status: 404, body: 'native fixture disabled for the shell test' })
    return route.fulfill({ json: platformResponse({ url: origin + '/__native-dsh-market/?token=fixture' }) })
  })
  await page.route(origin + '/__native-dsh-market/**', route => route.fulfill({
    status: 200,
    contentType: 'text/html',
    body: `<!doctype html><html lang="zh-CN"><body>
      <h1>插件市场</h1><p>发现社区为 DeepSeek Harness 开发的插件</p>
      <nav><button>发现</button><button>主题</button><button>收藏</button><button>已安装</button></nav>
      <input placeholder="搜索插件，例如：通知、终端、记忆…" />
      <button>安装</button>
    </body></html>`,
  }))
  await page.goto(origin + '/#/ai')
  await page.getByRole('button', { name: '进入临时旧版' }).click()
  await page.getByRole('button', { name: '助手设置' }).click()
  const dialog = page.getByRole('dialog', { name: '助手配置' })
  await dialog.getByRole('button', { name: '插件管理' }).click()
  const frame = dialog.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await expect(frame.getByRole('heading', { name: '插件市场' })).toBeVisible()
  await expect(frame.getByRole('button', { name: '发现' })).toBeVisible()
  await expect(frame.getByPlaceholder('搜索插件，例如：通知、终端、记忆…')).toBeVisible()
  await expect(dialog).not.toContainText('搜索 dsh-market 插件')
})

test('AI 工作台默认使用官方 Harness Web', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/plugins/native', route =>
    route.fulfill({ json: platformResponse({ url: origin + '/__native-dsh-market/?token=fixture' }) }),
  )
  await page.route(origin + '/__native-dsh-market/**', route => route.fulfill({
    status: 200,
    contentType: 'text/html',
    body: '<!doctype html><html lang="zh-CN"><body><h1>DeepSeek Harness Web</h1><nav>插件市场</nav></body></html>',
  }))
  await page.goto(origin + '/#/ai')
  const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await expect(frame.getByRole('heading', { name: 'DeepSeek Harness Web' })).toBeVisible({ timeout: 15000 })
})

test('官方 Harness iframe 收到天枢下拉主题变量', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/plugins/native', route =>
    route.fulfill({ json: platformResponse({ url: origin + '/__native-dsh-market/?token=fixture' }) }),
  )
  await page.route(origin + '/__native-dsh-market/**', route => route.fulfill({
    status: 200,
    contentType: 'text/html',
    body: `<!doctype html><html lang="zh-CN"><body><h1>DeepSeek Harness Web</h1>
      <select><option selected>已选选项</option><option>其他选项</option></select>
      <script>
        window.__tianshuThemeSync = null
        window.addEventListener('message', (event) => {
          if (event.data?.channel !== 'tianshu-dsh-context' || event.data.type !== 'theme-sync') return
          window.__tianshuThemeSync = event.data.theme
        })
      </script>
    </body></html>`,
  }))
  await page.goto(origin + '/#/ai')
  const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await expect(frame.getByRole('heading', { name: 'DeepSeek Harness Web' })).toBeVisible()
  const nativeFrame = page.frames().find(item => item.url().includes('/__native-dsh-market/'))
  await expect.poll(async () => nativeFrame.evaluate(() => Boolean(window.__tianshuThemeSync))).toBe(true)
  const theme = await nativeFrame.evaluate(() => window.__tianshuThemeSync)
  expect(theme.vars['--dsw-alias-brand-primary']).toBeTruthy()
  expect(theme.vars['--dsw-alias-font-family']).toBeTruthy()
})

test('官方 Harness 的引用页面和点选元素桥接可用', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi, 'rule:view'] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/plugins/native', route =>
    route.fulfill({ json: platformResponse({ url: origin + '/__native-dsh-market/?token=fixture' }) }),
  )
  await page.route(origin + '/__native-dsh-market/**', route => route.fulfill({
    status: 200,
    contentType: 'text/html',
    body: `<!doctype html><html lang="zh-CN"><body><h1>DeepSeek Harness Web</h1>
      <button id="list-pages">引用页面</button><button id="begin-pick">点选元素</button>
      <script>
        window.__bridgeResponses = []
        window.addEventListener('message', (event) => {
          if (event.data?.channel !== 'tianshu-dsh-context' || !event.data.requestId) return
          window.__bridgeResponses.push(event.data)
        })
        document.querySelector('#list-pages').onclick = () => window.parent.postMessage({ channel: 'tianshu-dsh-context', type: 'list-pages', requestId: 'pages-test' }, '*')
        document.querySelector('#begin-pick').onclick = () => window.parent.postMessage({ channel: 'tianshu-dsh-context', type: 'begin-pick', requestId: 'pick-test', sessionId: 'session-test' }, '*')
      </script>
    </body></html>`,
  }))
  await page.goto(origin + '/#/rule')
  await page.getByRole('button', { name: 'AI 工作台', exact: true }).click()
  await page.waitForURL('**/#/ai')
  const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await expect(frame.getByRole('heading', { name: 'DeepSeek Harness Web' })).toBeVisible({ timeout: 15000 })
  const nativeFrame = page.frames().find(item => item.url().includes('/__native-dsh-market/'))

  await frame.getByRole('button', { name: '引用页面' }).click()
  await expect.poll(async () => nativeFrame.evaluate(() => window.__bridgeResponses.at(-1)?.pages?.some(item => item.fullPath === '/rule'))).toBe(true)

  await frame.getByRole('button', { name: '点选元素' }).click()
  await page.waitForURL('**/#/rule')
  await expect(page.locator('[data-ai-picker-toolbar]')).toBeVisible()
  await page.getByRole('navigation', { name: '主导航' }).getByRole('button', { name: '规则管理', exact: true }).click()
  await expect.poll(async () => {
    const active = page.frames().find(item => item.url().includes('/__native-dsh-market/'))
    return active ? active.evaluate(() => window.__bridgeResponses.at(-1)?.requestId === 'pick-test').catch(() => false) : false
  }, { timeout: 15000 }).toBe(true)
  const activeNativeFrame = page.frames().find(item => item.url().includes('/__native-dsh-market/'))
  const picked = await activeNativeFrame.evaluate(() => window.__bridgeResponses.at(-1))
  expect(picked.ok).toBe(true)
  expect(picked.quote?.summary?.title).toBe('规则管理')
  const payload = JSON.parse(picked.quote.text.split('```json')[1].split('```')[0])
  expect(payload.selection[0].html).toContain('规则管理')
  expect(payload.selection[0].html).not.toMatch(/onclick=|href=|data-v-/)
  expect(payload.selection[0].css).toContain('font-family')
  expect(payload.selection[0].javascript).toBeTruthy()
})

test('关闭侧栏后再次打开复用同一个官方 Harness 页面', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi, 'rule:view'] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  await installDistRoutes(page, { origin, liveStatic, apiData })

  let nativeCalls = 0
  let stopCalls = 0
  await page.route(origin + '/api/rule/ai/plugins/native', (route) => {
    nativeCalls += 1
    return route.fulfill({ json: platformResponse({ url: origin + '/__native-dsh-market/?token=fixture' }) })
  })
  await page.route(origin + '/api/rule/ai/plugins/native/stop', (route) => {
    stopCalls += 1
    return route.fulfill({ json: platformResponse(null) })
  })
  await page.route(origin + '/__native-dsh-market/**', (route) => route.fulfill({
    status: 200,
    contentType: 'text/html',
    body: '<!doctype html><html lang="zh-CN"><body><h1>DeepSeek Harness Web</h1></body></html>',
  }))

  await page.goto(origin + '/#/rule')
  const launch = page.getByRole('button', { name: 'AI 助手', exact: true })
  await launch.click()
  const side = page.locator('.ts-ai-side')
  const frame = page.frameLocator('iframe[title="DeepSeek Harness Web"]')
  await expect(frame.getByRole('heading', { name: 'DeepSeek Harness Web' })).toBeVisible()

  const nativeFrame = page.frames().find((item) => item.url().includes('/__native-dsh-market/'))
  const contextPages = await nativeFrame.evaluate(() => new Promise((resolve) => {
    const requestId = 'context-pages-test'
    const receive = (event) => {
      if (event.data?.channel !== 'tianshu-dsh-context' || event.data.requestId !== requestId) return
      window.removeEventListener('message', receive)
      resolve(event.data)
    }
    window.addEventListener('message', receive)
    window.parent.postMessage({ channel: 'tianshu-dsh-context', type: 'list-pages', requestId }, location.origin)
  }))
  expect(contextPages.ok).toBe(true)
  expect(contextPages.pages.some((item) => item.fullPath === '/rule')).toBe(true)

  await side.getByRole('button', { name: '关闭', exact: true }).click()
  await expect(side).toBeHidden()
  await launch.click()
  await expect(frame.getByRole('heading', { name: 'DeepSeek Harness Web' })).toBeVisible()

  expect(nativeCalls).toBe(1)
  expect(stopCalls).toBe(0)
})
