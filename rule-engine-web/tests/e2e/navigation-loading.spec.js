const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
function deferred() {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

for (const navigationLayout of ['LEFT', 'TOP']) {
  test(`${navigationLayout} 菜单、详情和工作区页签可在新标签页打开，原页面保留输入`, async ({ page }) => {
    const apiData = createDetailApiData()
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData, includePopups: true })
    await page.addInitScript(theme => {
      localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify(theme))
    }, { ...DEFAULT_THEME_CONFIG, navigationLayout })
    await page.goto(`${origin}/#/rule?projectId=1`)
    const input = page.getByPlaceholder('规则编码', { exact: true })
    await input.fill('保留筛选')
    const openTab = async (link, options, path, visible) => {
      await expect(link).toHaveAttribute('href', '#' + path)
      const popupPromise = page.context().waitForEvent('page')
      await link.click(options)
      const popup = await popupPromise
      try {
        await expect(popup).toHaveURL(origin + '/#' + path)
        await expect(popup.locator(visible).first()).toBeVisible()
        await expect(page).toHaveURL(origin + '/#/rule?projectId=1')
        await expect(input).toHaveValue('保留筛选')
      } finally { await popup.close() }
    }
    const menu = page.locator(`${navigationLayout === 'TOP' ? '.top-navigation__menu' : '.sidebar-menu'} [data-menu-path="/variable"]`)
    await menu.hover()
    await menu.evaluate(el => {
      document.addEventListener('contextmenu', event => { el.dataset.nativeMenu = String(!event.defaultPrevented) }, { once: true })
    })
    await menu.click({ button: 'right' })
    await expect(menu).toHaveAttribute('data-native-menu', 'true')
    await openTab(menu, { modifiers: ['ControlOrMeta'] }, '/variable?projectId=1', '[placeholder="变量编码"]')
    await expect(page.locator('a[data-testid="view-rule"]').first()).toHaveAttribute('href', '#/designer/script/101')
    const detail = page.locator('.layout-main a[data-action="detail"]').first()
    await openTab(detail, { button: 'middle' }, '/rule/101', '[data-testid="rule-detail-content"]')
    const tab = page.locator('a.workspace-tab__main')
    await tab.click({ button: 'right' })
    await openTab(page.getByRole('menuitem', { name: '在新标签页中打开' }), {}, '/rule?projectId=1', '[placeholder="规则编码"]')
    await expect(page.locator('.workspace-tabs__context-menu')).toBeHidden()
    await expect(page.locator('.workspace-tab')).toHaveCount(1)
    assertClean()
  })

  for (const initialPath of ['/project', '/rule/101']) {
    test(`${navigationLayout} 从 ${initialPath} 首次点击菜单无需再下载页面代码，直接显示目标页面`, async ({ page }) => {
      // 禁止空闲预热，避免缓存掩盖首次切换时的路由下载等待。
      await page.addInitScript(() => {
        window.requestIdleCallback = () => 1
        window.cancelIdleCallback = () => {}
      })
      const apiData = createDetailApiData()
      apiData.set('/api/auth/console/config', { loginEnabled: true })
      apiData.set('/api/auth/console/me', { username: 'admin', permissions: ['project:view', 'rule:view', 'variable:view', 'lineage:view'] })
      apiData.set('/api/auth/console/preferences/theme', { ...DEFAULT_THEME_CONFIG, navigationLayout })
      apiData.set('POST /api/rule/console/activity', true)
      const harness = await installDistRoutes(page, { origin, liveStatic, apiData })
      await page.goto(`${origin}/#${initialPath}`)
      if (initialPath === '/project') await expect(page.getByRole('cell', { name: 'e2e_project', exact: true })).toBeVisible()
      else await expect(page.getByTestId('rule-detail-content')).toHaveAttribute('aria-busy', 'false')
      await expect(page.getByRole('button', { name: 'admin的账户菜单' })).toBeVisible()
      const download = deferred()
      const pendingScripts = []
      await page.route(/\.(?:js|vue)(?:\?.*)?$/, async route => {
        pendingScripts.push(route.request().url())
        await download.promise
        await route.fallback()
      })
      try {
        for (const [path, selector] of [
          ['/rule', '[placeholder="规则编码"]'], ['/lineage', '.query-panel'],
          ['/test', '.test-left'], ['/variable', '[placeholder="变量编码"]'],
          ['/project', '.layout-main .uiue-filter-toolbar'], ['/rule', '[placeholder="规则编码"]'],
        ]) {
          await page.locator(`[data-menu-path="${path}"]`).click()
          await expect(page).toHaveURL(`${origin}/#${path}`, { timeout: 1500 })
          await expect(page.locator(selector)).toBeVisible({ timeout: 1500 })
          await expect(page.getByTestId('route-loading-status')).toHaveCount(0)
          await expect(page.locator('.layout-main .el-loading-mask')).toHaveCount(0)
        }
        expect(pendingScripts).toEqual([])
        harness.assertClean()
      } finally { download.resolve() }
    })
  }

  test(`${navigationLayout} 慢会话复核和数据请求直接显示分流实验内容，不添加蒙版`, async ({ page }, testInfo) => {
    const auth = deferred(), data = deferred()
    let holdAuth = false, dataReturned = false
    const apiData = createDetailApiData()
    const experiments = apiData.get('/api/rule/experiment/list')
    apiData.set('/api/auth/console/config', { loginEnabled: true })
    apiData.set('/api/auth/console/me', async () => {
      if (holdAuth) await auth.promise
      return { username: 'admin', permissions: ['project:view', 'experiment:view', 'experiment:create', 'experiment:edit'] }
    })
    apiData.set('/api/auth/console/preferences/theme', { ...DEFAULT_THEME_CONFIG, navigationLayout, colorScheme: navigationLayout === 'TOP' ? 'DARK' : 'LIGHT' })
    apiData.set('POST /api/rule/console/activity', true)
    apiData.set('/api/rule/experiment/list', async () => { await data.promise; dataReturned = true; return experiments })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
    await page.goto(`${origin}/#/project`)
    await expect(page.getByRole('button', { name: 'admin的账户菜单' })).toBeVisible()
    await expect(page.getByRole('cell', { name: 'e2e_project', exact: true })).toBeVisible()
    holdAuth = true
    try {
      await page.locator('[data-menu-path="/experiment"]').click()
      await expect(page).toHaveURL(/#\/experiment$/, { timeout: 1500 })
      await expect(page.locator('.workspace-tab__main[data-path="/experiment"]')).toBeVisible()
      await expect(page.getByRole('heading', { name: '分流实验', exact: true })).toHaveCount(0)
      await expect(page.getByRole('button', { name: '新建实验', exact: true })).toBeVisible()
      await expect(page.getByPlaceholder('编码或名称')).toBeVisible()
      await expect(page.getByRole('columnheader', { name: '实验编码', exact: true })).toBeVisible()
      await expect(page.getByTestId('route-page-skeleton')).toHaveCount(0)
      const table = page.locator('.experiment-page .el-table')
      await expect(table).toHaveAttribute('aria-busy', 'true')
      await expect(page.locator('.layout-main .el-loading-mask')).toHaveCount(0)
      await expect(table.locator('.el-table__empty-text')).toBeHidden()
      expect(dataReturned).toBe(false)
      await page.screenshot({ path: testInfo.outputPath(`real-page-loading-${navigationLayout}.png`) })
      await page.locator('.workspace-tab__main[data-path="/project"]').click()
      await expect(page).toHaveURL(/#\/project$/, { timeout: 1500 })
      expect(dataReturned).toBe(false)
      auth.resolve()
      data.resolve()
      await expect.poll(() => dataReturned).toBe(true)
      await page.locator('[data-menu-path="/experiment"]').click()
      await expect(page.getByRole('cell', { name: 'risk_ab', exact: true })).toBeVisible()
      await expect(page.locator('.experiment-page .el-loading-mask')).toHaveCount(0)
      assertClean()
    } finally { auth.resolve(); data.resolve() }
  })
}

const pages = [
  ['/rule', '/api/rule/definition/list'], ['/variable', '/api/rule/variable/list'],
  ['/model', '/api/rule/model/list'], ['/function', '/api/rule/function/list'],
  ['/database', '/api/rule/database/list'], ['/datasource', '/api/rule/datasource/list'],
  ['/list', '/api/rule/list/library'], ['/billing', '/api/rule/billing/config/list'],
  ['/log', '/api/rule/log/list'],
]
for (const [path, endpoint] of pages) {
  test(`${path} 首次进入直接展示筛选栏和表头，异步填充数据且没有蒙版`, async ({ page }) => {
    const data = deferred()
    let requested = false
    const apiData = createDetailApiData()
    const result = apiData.get(endpoint)
    apiData.set(endpoint, async args => { requested = true; await data.promise; return typeof result === 'function' ? result(args) : result })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
    try {
      await page.goto(`${origin}/#/project`)
      await page.locator(`[data-menu-path="${path}"]`).click()
      await expect(page).toHaveURL(`${origin}/#${path}`)
      await expect.poll(() => requested).toBe(true)
      await expect(page.locator('.layout-main .uiue-filter-toolbar:visible, .layout-main .tab-filter-row:visible').first()).toBeVisible()
      const table = page.locator('.layout-main .el-table[aria-busy="true"]:visible').first()
      await expect(table.locator('thead')).toBeVisible()
      await expect(page.locator('.layout-main .el-loading-mask')).toHaveCount(0)
      await expect(table.locator('.el-table__empty-text')).toBeHidden()
      await expect(page.getByTestId('route-page-skeleton')).toHaveCount(0)
      await page.locator('.workspace-tab__main[data-path="/project"]').click({ timeout: 1500 })
      await expect(page).toHaveURL(/#\/project$/)
      data.resolve()
      assertClean()
    } finally { data.resolve() }
  })
}

test('数据看板慢请求期间直接显示指标和地图区域，数据返回后原位更新', async ({ page }, testInfo) => {
  const data = deferred()
  let requested = false
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: new Map([
    ['/api/rule/dashboard/applications', async () => {
      requested = true
      await data.promise
      return { visible: true, summary: { applicationCount: 37, passCount: 30 }, geo: { points: [] } }
    }]
  ]) })
  try {
    await page.goto(`${origin}/#/project`)
    await page.locator('[data-menu-path="/dashboard"]').click()
    await expect.poll(() => requested).toBe(true)
    const section = page.locator('.dashboard-section[aria-label="进件与决策"]')
    await expect(section).toHaveAttribute('aria-busy', 'true')
    await expect(section.locator('.dashboard-metrics')).toBeVisible()
    await expect(section.getByText('进件数', { exact: true })).toBeVisible()
    await expect(section.getByText('行政区进件分布地图', { exact: true })).toBeVisible()
    await expect(page.locator('.el-loading-mask, [data-testid="route-page-skeleton"]')).toHaveCount(0)
    await expect(section.getByText('正在加载', { exact: true })).toHaveCount(0)
    await page.screenshot({ path: testInfo.outputPath('dashboard-before-data.png') })
    data.resolve()
    await expect(section).toHaveAttribute('aria-busy', 'false')
    await expect(section.locator('.dashboard-metrics')).toContainText('37')
    assertClean()
  } finally { data.resolve() }
})

for (const [path, endpoint] of [
  ['/sftp', '/api/rule/sftp/list'],
  ['/approval', '/api/rule/governance/requests'],
  ['/account', '/api/rule/console/accounts'],
]) {
  test(`${path} 数据请求等待期间展示真实表头且无蒙版`, async ({ page }) => {
    const data = deferred()
    const apiData = createDocsApiData()
    const response = apiData.get(endpoint) || { records: [], total: 0 }
    apiData.set(endpoint, async () => { await data.promise; return response })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
    try {
      await page.goto(`${origin}/#/project`)
      await page.locator(`[data-menu-path="${path}"]`).click()
      const table = page.locator('.layout-main .el-table[aria-busy="true"]:visible').first()
      await expect(table.locator('thead')).toBeVisible()
      await expect(page.locator('.layout-main .el-loading-mask')).toHaveCount(0)
      data.resolve()
      await expect(page.locator('.layout-main .el-table[aria-busy="true"]')).toHaveCount(0)
      assertClean()
    } finally { data.resolve() }
  })
}

for (const [path, endpoint] of [
  ['/database/31', '/api/rule/database/31'],
  ['/datasource/source/21', '/api/rule/datasource/21'],
  ['/datasource/api/22', '/api/rule/datasource/api-config/22'],
]) {
  test(`${path} 详情慢请求先展示表单，数据就绪后才允许编辑`, async ({ page }) => {
    const data = deferred()
    const apiData = createDetailApiData()
    const response = apiData.get(endpoint)
    apiData.set(endpoint, async () => { await data.promise; return response })
    const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData })
    try {
      await page.goto(`${origin}/#${path}`)
      const form = page.locator('.detail-form')
      await expect(form).toBeVisible()
      await expect(form).toHaveAttribute('aria-busy', 'true')
      await expect(form.locator('input').first()).toBeDisabled()
      await expect(page.locator('.el-loading-mask')).toHaveCount(0)
      data.resolve()
      await expect(form).toHaveAttribute('aria-busy', 'false')
      await expect(form.locator('input').first()).toBeEnabled()
      assertClean()
    } finally { data.resolve() }
  })
}

test('首次未验证会话不请求业务数据，已登录会话失效仍返回登录页', async ({ page }) => {
  const auth = deferred()
  let expire = false
  const { requests } = await installDistRoutes(page, { origin, liveStatic, apiData: new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', async () => {
      await auth.promise
      return expire ? null : { username: 'admin', permissions: ['project:view', 'rule:view'] }
    }],
    ['/api/auth/console/preferences/theme', null], ['POST /api/rule/console/activity', true],
  ]) })
  try {
    await page.goto(`${origin}/#/project`)
    await expect(page.locator('.app-bootstrap')).toBeVisible()
    expect(requests.some(request => new URL(request.url).pathname === '/api/rule/project/list')).toBe(false)
    await expect(page.getByTestId('route-page-skeleton')).toHaveCount(0)
    auth.resolve()
    await expect(page.getByRole('cell', { name: 'e2e_project', exact: true })).toBeVisible()
    await expect(page.getByRole('button', { name: 'admin的账户菜单' })).toBeVisible()
    expire = true
    await page.locator('[data-menu-path="/rule"]').click()
    await expect(page).toHaveURL(/#\/login\?redirect=\/rule$/)
    await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
  } finally { auth.resolve() }
})

test('详情代码冷下载只在页签反馈，不挤动当前内容，完成后显示真实详情', async ({ page }, testInfo) => {
  const download = deferred()
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData: createDetailApiData() })
  await page.route(/\/(?:src\/views\/rule\/RuleDetail\.vue|assets\/RuleDetail-[^/]+\.js)(?:\?.*)?$/, async route => { await download.promise; await route.fallback() })
  try {
    await page.goto(`${origin}/#/rule`)
    const filter = page.getByRole('textbox', { name: '规则编码', exact: true })
    await expect(filter).toBeVisible()
    // 字体替换也会改变输入框基线，两次测量使用同一字体。
    await page.evaluate(() => document.fonts.ready)
    const before = await filter.boundingBox()
    await page.getByRole('button', { name: '详情', exact: true }).first().click()
    const pendingTab = page.locator('.workspace-tab.is-active .workspace-tab__main')
    await expect(pendingTab).toHaveAttribute('aria-busy', 'true')
    await expect(pendingTab).toHaveAttribute('data-path', '/rule/101')
    const spinner = pendingTab.locator('.tianshu-spinner')
    await expect(spinner).toBeVisible()
    await expect(page.locator('.workspace-tabs .tianshu-loading')).toHaveCount(0)
    await expect(spinner).toHaveCSS('background-image', 'none')
    await expect(spinner).toHaveCSS('animation-name', 'button-spin', { pseudo: 'before' })
    await expect(spinner).toHaveCSS('animation-name', 'none', { pseudo: 'after' })
    const tabColor = await pendingTab.evaluate(el => getComputedStyle(el).color)
    await expect(spinner).toHaveCSS('border-top-color', tabColor, { pseudo: 'before' })
    await expect(spinner).toHaveCSS('background-color', tabColor, { pseudo: 'after' })
    await expect(page.getByTestId('route-loading-status')).toHaveCount(0)
    await expect(filter).toBeVisible()
    expect((await filter.boundingBox()).y).toBe(before.y)
    await expect(page.getByTestId('route-page-skeleton')).toHaveCount(0)
    await page.screenshot({ path: testInfo.outputPath('detail-tab-loading.png') })
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await expect(spinner).toHaveCSS('animation-name', 'none', { pseudo: 'before' })
    download.resolve()
    await expect(page).toHaveURL(/#\/rule\/101$/)
    await expect(pendingTab).toHaveAttribute('aria-busy', 'false')
    await expect(page.locator('.workspace-tabs .tianshu-spinner')).toHaveCount(0)
    await expect(page.getByTestId('rule-detail-content')).toBeVisible()
    await page.goBack()
    await expect(page).toHaveURL(/#\/rule$/)
    harness.assertClean()
  } finally { download.resolve() }
})

test('未保存配置仍需确认，缓存页返回保留筛选输入', async ({ page }) => {
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic, apiData: createDetailApiData(), includePopups: true })
  await page.goto(`${origin}/#/database/new`)
  const name = page.getByPlaceholder('如 客户核心库', { exact: true })
  await name.fill('尚未保存的配置')
  const opened = page.context().waitForEvent('page')
  await page.locator('[data-menu-path="/project"]').click({ modifiers: ['ControlOrMeta'] })
  const project = await opened
  await expect(project.getByRole('cell', { name: 'e2e_project', exact: true })).toBeVisible()
  await project.close()
  await expect(page.getByRole('dialog', { name: '未保存提醒' })).toHaveCount(0)
  await expect(name).toHaveValue('尚未保存的配置')
  await page.locator('[data-menu-path="/project"]').click()
  await expect(page.getByRole('dialog', { name: '未保存提醒' })).toBeVisible()
  await page.getByRole('button', { name: '继续编辑', exact: true }).click()
  await expect(name).toHaveValue('尚未保存的配置')
  await page.locator('[data-menu-path="/project"]').click()
  await page.getByRole('button', { name: '继续离开', exact: true }).click()
  await page.locator('[data-menu-path="/variable"]').click()
  const code = page.getByPlaceholder('变量编码', { exact: true })
  await code.fill('保留筛选')
  await page.locator('[data-menu-path="/project"]').click()
  await page.locator('.workspace-tab__main[data-path="/variable"]').click()
  await expect(code).toHaveValue('保留筛选')
  assertClean()
})

test('未登录访问工作台时只加载登录页，登录及刷新首帧使用已验证的用户名', async ({ page }, testInfo) => {
  let loggedIn = false
  const verifySession = deferred()
  const account = { username: 'startup-user', permissions: ['project:view'] }
  const apiData = createDocsApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', async () => {
    if (!loggedIn) return null
    await verifySession.promise
    return account
  })
  apiData.set('POST /api/auth/console/login', () => { loggedIn = true; return account })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  const { pageErrors, consoleErrors } = await installDistRoutes(page, { origin, liveStatic, apiData })
  const resources = []
  page.on('request', request => resources.push(new URL(request.url()).pathname))
  await page.addInitScript(() => {
    window.accountLabels = []
    new MutationObserver(() => {
      const label = document.querySelector('.layout-account-name')?.textContent.trim()
      if (label && window.accountLabels.at(-1) !== label) window.accountLabels.push(label)
    }).observe(document, { childList: true, subtree: true, characterData: true })
  })
  await page.goto(origin + '/#/project')
  await page.getByPlaceholder('请输入用户名').fill('startup-user')
  expect(resources.some(path => /menuViews|workspaceUi/.test(path))).toBe(false)
  expect(resources.filter(path => path === '/api/auth/console/config')).toHaveLength(1)
  await page.getByPlaceholder('请输入密码').fill('test-login')
  const backdrop = await page.locator('.login-bg').elementHandle()
  await page.getByRole('button', { name: '登录', exact: true }).click()
  try {
    const transition = page.getByRole('status', { name: '正在进入工作台' })
    const logo = transition.locator('.tianshu-loading')
    await expect(logo).toBeVisible()
    await expect(logo).toHaveCSS('background-image', `url("${origin}/images/hscredit-loading.svg")`)
    await expect(transition).toHaveText('')
    await expect(page.locator('.login-card')).toHaveCount(0)
    expect(await backdrop.evaluate(el => el.isConnected)).toBe(true)
    await expect(page.locator('.login-bg__mesh')).toBeVisible()
    const box = await logo.boundingBox()
    const viewport = page.viewportSize()
    expect(Math.abs(box.x + box.width / 2 - viewport.width / 2)).toBeLessThanOrEqual(1)
    expect(Math.abs(box.y + box.height / 2 - viewport.height / 2)).toBeLessThanOrEqual(1)
    await page.screenshot({ path: testInfo.outputPath('login-loading.png') })
    await expect.poll(() => resources.some(path => path.includes('menuViews'))).toBe(true)
    await expect.poll(() => resources.some(path => path.includes('workspaceUi'))).toBe(true)
    expect(resources.filter(path => path === '/api/rule/project/list')).toHaveLength(0)
    await expect(page.locator('.layout-account-name')).toHaveCount(0)
  } finally { verifySession.resolve() }
  await expect(page.locator('.layout-account-name')).toHaveText('startup-user')
  await expect.poll(() => page.evaluate(() => window.accountLabels)).toEqual(['startup-user'])
  expect(resources.filter(path => path === '/api/auth/console/me')).toHaveLength(2)
  await page.reload()
  await expect(page.locator('.layout-account-name')).toHaveText('startup-user')
  await expect.poll(() => page.evaluate(() => window.accountLabels)).toEqual(['startup-user'])
  expect(resources.filter(path => path === '/api/auth/console/me')).toHaveLength(3)
  expect(pageErrors).toEqual([])
  expect(consoleErrors).toEqual([])
})

test('登录后的工作台脚本下载失败可以重试，重试沿用已建立的会话', async ({ page }) => {
  test.skip(liveStatic, '按生产文件名拦截工作台分块')
  const account = { username: 'retry-user', permissions: ['project:view'] }
  let logins = 0
  const data = createDocsApiData()
  data.set('/api/auth/console/config', { loginEnabled: true })
  data.set('POST /api/auth/console/login', () => { logins++; return account })
  data.set('/api/auth/console/me', () => logins ? account : null)
  data.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  data.set('POST /api/rule/console/activity', null)
  await installDistRoutes(page, { origin, apiData: data })
  const chunk = /\/workspaceUi-[^/]+\.js$/
  await page.route(chunk, route => route.abort('failed'))
  await page.goto(origin + '/#/login?redirect=/project')
  await page.getByPlaceholder('请输入用户名').fill(account.username)
  await page.getByPlaceholder('请输入密码').fill('test-login')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  const retry = page.getByRole('button', { name: '重新加载工作台' })
  await expect(retry).toBeVisible()
  await page.unroute(chunk)
  await retry.click()
  await expect(page.locator('.layout-account-name')).toHaveText(account.username)
  expect(logins).toBe(1)
})

test('手机默认收起侧栏，展开不挤压正文，选择菜单和操作页面后收起', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData: createDetailApiData() })
  await page.goto(`${origin}/#/rule`)
  const toggle = page.locator('.mobile-menu-toggle')
  const sidebar = page.locator('.layout-sidebar')
  await expect(toggle).toHaveAccessibleName('展开侧边栏')
  await expect(sidebar).toBeHidden()
  const workspace = page.locator('.layout-workspace')
  const bounds = await workspace.boundingBox()
  expect(bounds.width).toBe(390)
  await toggle.click()
  await expect(toggle).toHaveAttribute('aria-expanded', 'true')
  expect(await workspace.boundingBox()).toEqual(bounds)
  await sidebar.getByRole('button', { name: '规则管理', exact: true }).click()
  await expect(sidebar).toBeHidden()
  await toggle.click()
  await sidebar.getByRole('button', { name: '项目管理', exact: true }).click()
  await expect(page).toHaveURL(/#\/project$/)
  await expect(sidebar).toBeHidden()
  await toggle.click()
  const account = page.locator('.layout-account-trigger')
  await account.click()
  await expect(sidebar).toBeHidden()
  await expect(page.locator('[data-account-command="theme"]')).toBeVisible()
  await page.keyboard.press('Escape')
  await toggle.focus()
  await toggle.press('Enter')
  await expect(sidebar.locator('.is-active')).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(toggle).toBeFocused()
  await expect(sidebar).toBeHidden()
  await toggle.click()
  await page.reload()
  await expect(toggle).toBeVisible()
  await expect(toggle).toHaveAttribute('aria-expanded', 'false')
  await expect(page.getByRole('cell', { name: 'e2e_project', exact: true })).toBeVisible()
  await expect(sidebar).toBeHidden()
  await page.screenshot({ path: testInfo.outputPath('mobile-menu-collapsed.png') })
  await toggle.click()
  await page.getByRole('button', { name: '新建项目', exact: true }).click()
  await expect(sidebar).toBeHidden()
  await expect(page.getByRole('dialog', { name: '新建项目', exact: true })).toBeVisible()
  await page.keyboard.press('Escape')
  await page.setViewportSize({ width: 1280, height: 800 })
  await expect(sidebar).toHaveCSS('width', '220px')
  await sidebar.getByRole('button', { name: '收起侧边栏' }).click()
  await expect(sidebar).toHaveCSS('width', '64px')
  await page.setViewportSize({ width: 390, height: 844 })
  await toggle.click()
  await expect(sidebar).toHaveCSS('width', '220px')
  await page.screenshot({ path: testInfo.outputPath('mobile-menu-expanded.png') })
  await page.setViewportSize({ width: 1280, height: 800 })
  await expect(sidebar).toHaveCSS('width', '64px')
  harness.assertClean()
})
