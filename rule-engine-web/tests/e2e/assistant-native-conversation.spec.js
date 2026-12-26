const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { wordFile, slidesFile } = require('./support/officePreviewFixtures.cjs')
const { checkNativeDropdown } = require('./support/dropdownTheme.cjs')

// Chromium 会限制模拟站点访问本机服务，联调时用 E2E_DEV_BASE_URL 指向本机 Vite dev 或 preview。
const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const native = process.env.E2E_DSH_TEST_URL
test.use({ locale: 'zh-CN', viewport: { width: 1440, height: 960 } })
const button = (view, name) => view.getByRole('button', { name, exact: true })
const editor = view => view.locator('[contenteditable=true]').first()
const frameOf = page => page.frameLocator('iframe[title="DeepSeek Harness Web"]:visible').first()
const textFile = (name, text) => ({ name, mimeType: 'text/plain', buffer: Buffer.from(text) })

// 独立 DSH 测试进程使用本地模型应答和测试 SFTP，避免发送测试内容给真实模型。
test.beforeEach(async ({ page }) => {
  test.skip(!native, '设置 E2E_DSH_TEST_URL，使用隔离的 DSH 测试进程')
  const url = new URL(native)
  if (!['localhost', '127.0.0.1'].includes(url.hostname)) throw Error('仅允许本机测试实例')
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 8, username: 'testuser', permissionVersion: 2,
    permissions: ['account:ai-use', 'rule:view', 'rule:create', 'project:view'] })
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/auth/console/preferences/theme', null)
  apiData.set('PUT /api/auth/console/preferences/theme', ({ request }) => request.postDataJSON())
  await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.route(origin + '/api/rule/ai/plugins/native', request => request.fulfill({ json: platformResponse({ url: native }) }))
  await page.goto(origin + '/#/ai')
  const frame = frameOf(page)
  await expect(editor(frame)).toBeVisible({ timeout: 20000 })
  // 全新 profile 和未绑定账号的浏览器会依次显示预览说明和登录引导。
  await page.addLocatorHandler(frame.getByRole('heading', { name: '预览版说明' }), () => button(frame, '继续').click())
  await page.addLocatorHandler(frame.getByRole('heading', { name: '开始使用' }), () => button(frame, '关闭').last().click())
  await frame.getByText('新会话', { exact: true }).first().click()
  await expect(editor(frame)).toBeEditable()
})

async function switchTheme(page, label, accent) {
  await button(page, 'testuser的账户菜单').click()
  await page.getByRole('menuitem', { name: '主题设置' }).click()
  const drawer = page.getByRole('dialog', { name: '主题设置' })
  await button(drawer, label).click()
  if (accent) await drawer.locator(`[data-accent="${accent}"]`).click()
  await button(drawer, '保存设置').click()
  await expect(drawer).toBeHidden()
}

test('模型重试策略的展开选项跟随天枢主题，保留键盘选择和取消', async ({ page }) => {
  const f = frameOf(page)
  for (const [scheme, accent] of [['白天模式', 'PEACH_PINK_GRADIENT'], ['夜间模式', 'THEME_BLUE']]) {
    await switchTheme(page, scheme, accent)
    await button(f, '账号菜单').click()
    await f.getByRole('menuitem').filter({ hasText: '设置' }).click()
    const dialog = f.getByRole('dialog', { name: '设置' })
    await expect(dialog).toHaveCSS('resize', 'both')
    const start = await dialog.boundingBox()
    const x = start.x + start.width - 9
    const y = start.y + start.height - 9
    await page.mouse.move(x, y)
    await page.mouse.down()
    await page.mouse.move(x + 90, y - 60, { steps: 6 })
    await page.mouse.up()
    const resized = await dialog.boundingBox()
    expect(resized.width).toBeGreaterThan(start.width)
    expect(resized.height).toBeLessThan(start.height)
    await button(dialog, '模型').click()
    await button(dialog, '添加模型提供商').click()
    expect(await dialog.boundingBox()).toEqual(resized)
    // 内置提供商初次配置时也有高级设置，限定到刚打开的第三方表单。
    const provider = dialog.getByRole('tabpanel', { name: '第三方模型提供商' })
    await button(provider, '高级设置').click()
    const retry = provider.getByRole('combobox', { name: '重试策略' })
    await checkNativeDropdown(page, retry)
    await expect(retry).toHaveValue('')
    await retry.click()
    await page.keyboard.press('End')
    await page.keyboard.press('Enter')
    await expect(retry).toHaveValue('always')
    await button(provider, '取消').click()
    await expect(provider).toBeHidden()
    await button(dialog, '关闭').click()
  }
})

test('DSH 保留原生插件入口，账号菜单跳过反馈，输入区和文件及终端页签跟随明暗主题', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 960 })
  const f = frameOf(page)
  const reference = button(f, '引用页面')
  const icon = reference.locator('svg')
  await expect(icon).toBeVisible()
  const bounds = await icon.evaluate(svg => {
    const box = svg.getBBox()
    return [box.width / svg.viewBox.baseVal.width, box.height / svg.viewBox.baseVal.height]
  })
  expect(bounds[0]).toBeGreaterThanOrEqual(0.6)
  expect(bounds[1]).toBeGreaterThanOrEqual(0.75)
  await reference.click()
  const picker = f.getByRole('dialog', { name: '引用页面' })
  await expect(button(picker, '规则管理')).toBeVisible()
  await button(picker, '关闭').first().click()
  await expect(button(f, '插件市场')).toHaveCount(0)
  await button(f, '账号菜单').click()
  const items = f.getByRole('menuitem')
  await expect(items).toHaveCount(3)
  await expect(items.first()).toContainText('设置')
  await expect(items.nth(1)).toHaveText('重启')
  await expect(items.nth(1)).not.toHaveAttribute('aria-keyshortcuts')
  await expect(items.last()).toHaveText(/^(登录|退出登录)$/)
  await items.first().press('ArrowDown')
  await expect(items.nth(1)).toBeFocused()
  await items.nth(1).press('ArrowDown')
  await expect(items.last()).toBeFocused()
  await page.keyboard.press('Escape')

  const card = f.locator('[data-composer-card]').first()
  const light = await card.evaluate(el => getComputedStyle(el).backgroundColor)
  await switchTheme(page, '夜间模式')
  const [surface, active] = await page.evaluate(() => {
    const probe = document.createElement('span')
    document.body.append(probe)
    const colors = ['--tianshu-bg-surface', '--tianshu-bg-active'].map(key => {
      probe.style.backgroundColor = 'var(' + key + ')'
      return getComputedStyle(probe).backgroundColor
    })
    probe.remove()
    return colors
  })
  expect(surface).not.toBe(light)
  await expect(card).toHaveCSS('background-color', surface)
  await expect(f.locator('[data-slot="sidebar"] > div:has([data-sidebar-toggle])')).toHaveCSS('background-color', surface)
  await button(f, '打开右侧边栏').click()
  await f.getByText('工作区文件', { exact: true }).click()
  const selected = f.locator('[data-dockkit-tab][aria-selected=true]')
  await expect(selected).toContainText('文件')
  await expect(selected).toHaveCSS('background-color', active)
  await button(f, '新标签页').click()
  await f.getByRole('button', { name: /新建终端/ }).click()
  await expect(f.locator('[data-sidebar-terminal]')).toBeVisible()
  await expect(selected).toContainText(/bash|pwsh|powershell|cmd\.exe|终端/i)
  await expect(selected).toHaveCSS('background-color', active)
  const terminal = f.locator('.xterm:visible')
  await terminal.locator('textarea.xterm-helper-textarea').focus()
  await page.keyboard.type('pwd')
  await page.keyboard.press('Enter')
  // 不能只检查页签，服务未注册时仍然会显示一个终端页签。
  await expect(terminal.locator('.xterm-rows')).toContainText(/\/ai\s*\$\s*pwd\s*\/ai\s*\/ai\s*\$/)
  await button(f, '收起右侧边栏').click()
  await expect(button(f, '打开右侧边栏')).toBeVisible()
  await switchTheme(page, '白天模式')
  await expect(card).toHaveCSS('background-color', light)
})

test('DSH 保留一个插件入口，在已安装和插件市场间切换', async ({ page }) => {
  const f = frameOf(page)
  const sidebar = f.locator('[data-slot="sidebar"]')
  await button(f, '插件').click()
  await expect(button(f, '添加插件')).toBeVisible()
  const market = f.getByRole('tab', { name: '插件市场', exact: true })
  await market.click()
  await expect(market).toHaveAttribute('aria-selected', 'true')
  await expect(f.getByText('发现社区为 DeepSeek Harness 开发的插件', { exact: true })).toBeVisible()
  // 首次下载目录期间插件市场只显示加载提示，完成后才挂载搜索框。
  const panel = f.getByRole('tabpanel', { name: '插件市场' })
  const search = panel.getByPlaceholder(/搜索插件/)
  await expect(search).toBeVisible({ timeout: 20000 })
  async function checkMarketHeader() {
    await expect(panel.getByRole('link', { name: 'dsh-market', exact: true })).toBeVisible()
    await expect(panel.getByText('赞助', { exact: true })).toBeHidden()
    await expect(panel.locator('a[rel~="sponsored"]:visible')).toHaveCount(0)
    await expect(panel.getByText(/申请收录插件/)).toBeHidden()
  }
  await checkMarketHeader()
  await search.fill('dsh')
  await expect(search).toHaveValue('dsh')
  await search.clear()
  await panel.getByRole('button', { name: /^已安装/ }).click()
  await expect(panel.locator('[data-dsh-market-update-checks]')).toBeVisible()
  await checkMarketHeader()
  await button(panel, '发现').click()
  await expect(search).toBeVisible()
  await checkMarketHeader()
  await expect(button(sidebar, '插件市场')).toHaveCount(0)
  await f.getByRole('tab', { name: '已安装', exact: true }).click()
  await expect(button(f, '添加插件')).toBeVisible()
})

test('更换系统 Logo 后，内置 MCP 仍从控制台加载 HSCredit 标志', async ({ page }) => {
  const f = frameOf(page)
  await button(f, '插件').click()
  const connectors = f.getByRole('tab', { name: '连接器', exact: true })
  // 新测试实例默认将连接器列在实验性插件中。
  const extensions = f.locator('[data-plugin-group="extensions"]')
  await expect(extensions).toBeVisible()
  if (!await connectors.isVisible()) {
    const toggle = f.getByRole('switch', { name: /连接器/ })
    if (!await toggle.isVisible()) await button(extensions, '更多').click()
    await expect(toggle).not.toBeChecked()
    await toggle.click()
    await expect(toggle).toBeChecked()
    const back = button(f, '返回插件')
    if (await back.isVisible()) await back.click()
  }
  await connectors.click()
  const icon = f.getByRole('region', { name: '天枢内置连接器' }).locator('.ts-engine-icon')
  const hscredit = new URL('/images/hengshucredit_animated.svg', origin).href
  await expect(icon).toBeVisible()
  await expect(icon).toHaveCSS('background-image', `url("${hscredit}")`)

  const logoUrl = '/tianshu-ai-compass-static.svg'
  await page.route(origin + '/api/auth/console/brand', route => route.fulfill({
    json: platformResponse({ systemName: '自定义引擎', logoUrl }),
  }))
  await expect(page.locator('.layout-sidebar .sidebar-brand__logo')).toHaveAttribute('src', logoUrl, { timeout: 10000 })
  await switchTheme(page, '夜间模式')
  await expect(icon).toHaveCSS('background-image', `url("${hscredit}")`)
  await icon.evaluate(async (_, src) => {
    const image = new Image()
    image.src = src
    await image.decode()
  }, hscredit)
})

test('插件页签双向悬停时只有选中项使用主按钮文字色', async ({ page }) => {
  const f = frameOf(page)
  await button(f, '插件').click()
  const installed = f.getByRole('tab', { name: '已安装', exact: true })
  const market = f.getByRole('tab', { name: '插件市场', exact: true })
  for (const [scheme, accent] of [['白天模式', 'PEACH_PINK_GRADIENT'], ['夜间模式', 'THEME_BLUE']]) {
    await switchTheme(page, scheme, accent)
    const [text, selected] = await page.evaluate(() => {
      const probe = document.createElement('span')
      document.body.append(probe)
      const colors = ['--tianshu-primary-text', '--tianshu-button-primary-text'].map(name => {
        probe.style.color = 'var(' + name + ')'
        return getComputedStyle(probe).color
      })
      probe.remove()
      return colors
    })
    for (const [active, inactive] of [[market, installed], [installed, market]]) {
      await active.click()
      await expect(active).toHaveAttribute('aria-selected', 'true')
      await expect(active).toHaveCSS('color', selected)
      await inactive.hover()
      await expect(inactive).toHaveCSS('color', text)
      await expect(active).toHaveCSS('color', selected)
      expect(await contrast(inactive)).toBeGreaterThanOrEqual(4.5)
    }
  }
})

const marketTest = test.extend({ launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] } })
marketTest('插件市场的选中项和横向滚动条跟随天枢纯色、渐变及日夜模式', async ({ page }) => {
  test.setTimeout(60000)
  const f = frameOf(page)
  await button(f, '插件').click()
  const tab = f.getByRole('tab', { name: '插件市场', exact: true })
  await tab.click()
  const market = f.locator('[data-dsh-market-root]')
  const chips = market.locator('button[data-chip]')
  const all = chips.first()
  await expect(all).toBeVisible({ timeout: 25000 })
  const recent = market.locator('[class*="_recentRow"]').first()
  const shots = market.locator('[class*="_cardShots"]').first()
  const fill = control => control.evaluate(el => {
    const css = getComputedStyle(el)
    return [css.backgroundColor, css.backgroundImage, css.color]
  })
  async function checkTheme() {
    const expected = await page.evaluate(() => {
      const probe = document.createElement('span')
      probe.style.cssText = 'background:var(--tianshu-button-primary-bg);color:var(--tianshu-button-primary-text)'
      document.body.append(probe)
      const style = getComputedStyle(probe)
      const selected = [style.backgroundColor, style.backgroundImage, style.color]
      probe.style.color = 'var(--tianshu-primary-text)'
      const accent = style.color
      probe.remove()
      const bar = part => getComputedStyle(document.body, '::-webkit-scrollbar' + part)
      return { selected, accent, height: bar('').height, track: bar('-track').backgroundColor,
        thumb: [bar('-thumb').backgroundColor, bar('-thumb').backgroundImage] }
    })
    await expect.poll(() => fill(all)).toEqual(expected.selected)
    await expect(tab).toHaveCSS('color', expected.selected[2])
    await expect(button(market, '发现')).toHaveCSS('color', expected.accent)
    for (const row of [recent, shots]) {
      await expect(row).toBeVisible()
      await expect(row).toHaveCSS('scrollbar-width', 'auto')
      await expect(row).toHaveCSS('scrollbar-color', 'auto')
      await expect.poll(() => row.evaluate(el => {
        const bar = part => getComputedStyle(el, '::-webkit-scrollbar' + part)
        return [bar('').height, bar('-track').backgroundColor, bar('-thumb').backgroundColor, bar('-thumb').backgroundImage]
      })).toEqual([expected.height, expected.track, ...expected.thumb])
    }
    return expected.selected
  }
  await switchTheme(page, '白天模式', 'THEME_BLUE')
  const solid = await checkTheme()
  expect(solid[1]).toBe('none')
  await chips.nth(1).click()
  await expect.poll(() => fill(chips.nth(1))).toEqual(solid)
  expect(await fill(all)).not.toEqual(solid)
  await all.click()
  await switchTheme(page, '夜间模式', 'PEACH_PINK_GRADIENT')
  const gradient = await checkTheme()
  expect(gradient[1]).toContain('linear-gradient(')
  for (const row of [recent, shots]) {
    await row.hover()
    await page.mouse.wheel(460, 0)
    await expect.poll(() => row.evaluate(el => el.scrollLeft)).toBeGreaterThan(0)
  }
})

async function ask(frame, text, turn) {
  await editor(frame).fill(text)
  // 图片和文件异步上传，等待原生提交按钮就绪再发送。
  await expect(button(frame, '发送消息')).toBeEnabled()
  await button(frame, '发送消息').click()
  await expect(button(frame, '编辑并重发')).toHaveCount(turn)
  await expect(frame.getByText('已完成', { exact: true })).toHaveCount(turn)
}

test('从更多进入创造模式，原生插件预设可创建会话并预填草稿', async ({ page }) => {
  const f = frameOf(page)
  await button(f.locator('[data-slot="sidebar"]'), '更多').click()
  await f.getByText('创建你的插件', { exact: true }).click()
  await expect(f.getByText('创造模式', { exact: true })).toBeVisible()
  await expect(editor(f)).toContainText('创建一个带左侧栏入口的 DSH 插件')
  await expect(f.getByText(/新建会话失败|agent-preset\/invalid/)).toHaveCount(0)
})

async function contrast(element) {
  return element.evaluate(el => {
    // 由浏览器将 color-mix、rgb 等统一转换成 sRGB，再计算文字相对背景的对比度。
    const ctx = document.createElement('canvas').getContext('2d')
    function luminance(color) {
      ctx.fillStyle = color
      ctx.fillRect(0, 0, 1, 1)
      const [r, g, b] = Array.from(ctx.getImageData(0, 0, 1, 1).data, v => {
        const c = v / 255
        return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4
      })
      return r * 0.2126 + g * 0.7152 + b * 0.0722
    }
    const style = getComputedStyle(el)
    // 分段页签本身透明，未选中项的底色来自外层 tablist。
    const bg = luminance(style.backgroundColor === 'rgba(0, 0, 0, 0)' && el.getAttribute('role') === 'tab'
      ? getComputedStyle(el.closest('[role="tablist"]')).backgroundColor : style.backgroundColor)
    const fg = luminance(style.color)
    return (Math.max(bg, fg) + 0.05) / (Math.min(bg, fg) + 0.05)
  })
}

test('助手外观切换沿用天枢色板，跟随系统恢复同步，夜间问题气泡清晰可读', async ({ page }) => {
  const f = frameOf(page)
  await ask(f, '夜间问题背景检查', 1)
  const bubble = f.locator('[data-message-bubble]').first()
  const body = f.locator('body')
  const day = await body.evaluate(el => getComputedStyle(el).backgroundColor)
  await switchTheme(page, '夜间模式')
  const night = await page.locator('body').evaluate(el => getComputedStyle(el).backgroundColor)
  expect(night).not.toBe(day)
  await button(f, '账号菜单').click()
  await f.getByRole('menuitem').filter({ hasText: '设置' }).click()
  await f.getByText('通用设置', { exact: true }).first().click()
  for (const [name, color] of [['浅色', day], ['深色', night], ['跟随系统', night]]) {
    const choice = button(f, name)
    await choice.click()
    await expect(choice).toHaveAttribute('aria-pressed', 'true')
    await expect(body).toHaveCSS('background-color', color)
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
    expect(await contrast(choice)).toBeGreaterThanOrEqual(4.5)
    expect(await choice.evaluate(el => getComputedStyle(el, '::after').content)).not.toBe('none')
  }
  await page.keyboard.press('Escape')
  await expect(bubble).toBeVisible()
  await expect(bubble).toHaveCSS('box-shadow', /inset/)
  expect(await contrast(bubble)).toBeGreaterThanOrEqual(4.5)
  await switchTheme(page, '白天模式')
  await expect(body).toHaveCSS('background-color', day)
  await expect(bubble).not.toHaveCSS('box-shadow', /inset/)
})

test('原生会话和设置滚动条随天枢切换纯色、渐变和日夜模式', async ({ page }) => {
  const f = frameOf(page)
  await ask(f, '滚动区域检查\n' + '展示一行内容\n'.repeat(48), 1)
  const scroll = f.locator('[data-conversation-scroll]').first()
  const appearance = target => target.evaluate(el => {
    const style = part => getComputedStyle(el, '::-webkit-scrollbar' + part)
    const thumb = style('-thumb')
    return [thumb.backgroundColor, thumb.backgroundImage, style('-track').backgroundColor, style('').width]
  })
  await switchTheme(page, '白天模式', 'THEME_BLUE')
  const solid = await appearance(page.locator('body'))
  expect(solid[1]).toBe('none')
  await expect.poll(() => appearance(scroll)).toEqual(solid)
  await scroll.hover()
  const start = await scroll.evaluate(el => el.scrollTop)
  await page.mouse.wheel(0, start > 0 ? -300 : 300)
  await expect.poll(() => scroll.evaluate(el => el.scrollTop)).not.toBe(start)
  await switchTheme(page, '夜间模式', 'PEACH_PINK_GRADIENT')
  const gradient = await appearance(page.locator('body'))
  expect(gradient[1]).toContain('linear-gradient(')
  expect(gradient[2]).not.toBe(solid[2])
  await expect.poll(() => appearance(scroll)).toEqual(gradient)
  await button(f, '账号菜单').click()
  await f.getByRole('menuitem').filter({ hasText: '设置' }).click()
  await f.getByText('通用设置', { exact: true }).first().click()
  const options = f.getByText('跟随系统', { exact: true }).locator('xpath=ancestor::*[contains(@class,"_options")][1]')
  expect(await options.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true)
  expect(await appearance(options)).toEqual(gradient)
})

test('普通附件从草稿、历史问题和编辑框预览，同名文件各自显示内容', async ({ page }) => {
  const f = frameOf(page)
  const dialog = f.locator('dialog.ts-source-preview')
  const files = f.locator('input[type=file]').first()
  await files.setInputFiles([textFile('样例.txt', '第一份内容'), textFile('样例.txt', '第二份内容')])
  const previews = f.getByRole('button', { name: '预览 样例.txt', exact: true })
  await previews.first().click()
  await expect(dialog.locator('pre')).toHaveText('第一份内容')
  await button(dialog, '关闭预览').click()
  await previews.last().press('Enter')
  await expect(dialog.locator('pre')).toHaveText('第二份内容')
  await page.keyboard.press('Escape')
  await ask(f, '保留同名附件', 1)
  await previews.last().click()
  await expect(dialog.locator('pre')).toHaveText('第二份内容')
  await button(dialog, '在侧栏打开').click()
  await expect(dialog).toHaveCount(0)
  await expect(f.getByText('第二份内容', { exact: true }).first()).toBeVisible()
  await button(f, '收起右侧边栏').click()
  await button(f, '编辑并重发').click()
  const panel = f.getByRole('group', { name: '编辑历史问题' })
  await button(panel, '预览 样例.txt').first().click()
  await expect(dialog.locator('pre')).toHaveText('第一份内容')
  await button(dialog, '关闭预览').click()
  await panel.locator('input[type=file]').setInputFiles(textFile('新附件.json', '{"ok":true}'))
  await button(panel, '预览 新附件.json').press('Enter')
  await expect(dialog.locator('pre')).toHaveText('{"ok":true}')
  await button(dialog, '关闭预览').click()
  await button(panel, '移除附件 新附件.json').click()
  await expect(panel.locator('textarea')).toHaveValue('保留同名附件')
  await button(panel, '取消').click()
})

// 隔离模型按下面两条提示分别调用原生 write 和 present，文件由 Harness 自己写入测试 SFTP。
test('AI 生成的文件可点击回复中的文件名，交付后复用原生卡片', async ({ page }) => {
  const f = frameOf(page)
  const name = '核对结果-' + Date.now() + '.txt'
  await ask(f, `请用 write 生成 /ai/${name}，内容为“订单合计 38”，回复中加粗文件名。`, 1)
  const group = f.getByRole('group', { name: '本轮文件' })
  const inline = f.locator('[data-chat-flow-kind="assistant-step"] strong').filter({ hasText: name })
  const text = f.getByText('订单合计 38', { exact: true }).first()
  await expect(inline).toHaveAttribute('role', 'button')
  await inline.click()
  await expect(text).toBeVisible()
  await button(f, '收起右侧边栏').click()
  await page.reload()
  await button(group, name).press('Enter')
  await expect(text).toBeVisible()
  await button(f, '收起右侧边栏').click()
  await ask(f, `请用 present 交付 /ai/${name}，回复中用行内代码引用文件名。`, 2)
  await expect(f.locator('[data-presented-file]')).toHaveCount(1)
  await expect(group).toHaveCount(1)
  await f.locator('[data-chat-flow-kind="assistant-step"] code button').filter({ hasText: name }).click()
  await expect(text).toBeVisible()
})

test('聊天中的 Word 和 PPT 附件在右侧栏逐页预览正文', async ({ page }) => {
  test.setTimeout(90000)
  const f = frameOf(page)
  await f.locator('input[type=file]').first().setInputFiles([wordFile(), slidesFile()])
  await ask(f, '核对两个文档的结论', 1)
  for (const [name, title] of [['评审报告.docx', 'Report'], ['演示文稿.pptx', 'Presentation']]) {
    await button(f, '预览 ' + name).click()
    const pages = f.locator('[data-pdf-preview]:visible [data-pdf-page]')
    await expect(pages).toHaveCount(2, { timeout: 30000 })
    await expect(pages.first().locator('[data-pdf-text]')).toContainText(title + ' overview')
    await pages.last().scrollIntoViewIfNeeded()
    await expect(pages.last().locator('[data-pdf-text]')).toContainText(title + ' conclusion')
    await button(f, '收起右侧边栏').click()
  }
})

test('聊天中的 PDF 与 Excel 附件在原生侧栏显示文档', async ({ page }) => {
  const f = frameOf(page)
  await f.locator('input[type=file]').first().setInputFiles([
    '../docker/hengshu-supplier/src/main/resources/fixtures/authorization.pdf', 'tests/fixtures/list-corrected.xlsx',
  ])
  await ask(f, '查看附件', 1)
  await button(f, '预览 authorization.pdf').click()
  await expect(f.locator('[data-pdf-page] canvas').first()).toBeVisible({ timeout: 12000 })
  await button(f, '预览 list-corrected.xlsx').click()
  await expect(f.locator('[data-excel-preview]')).toBeVisible({ timeout: 12000 })
})

test('HTML 文件预览隔离脚本、导航和外链，文本预览有大小限制', async ({ page }) => {
  const f = frameOf(page)
  const dialog = f.locator('dialog.ts-source-preview')
  const html = '<meta http-equiv="refresh" content="0;url=/escape"><style>h2{color:#1155aa}</style><h2 onclick="alert(1)">结果</h2>' +
    '<script>document.body.remove()</script><img src="/leak"><iframe src="/leak"></iframe><a href="/escape">链接</a>'
  const outgoing = []
  page.on('request', request => { if (/\/(leak|escape)$/.test(request.url())) outgoing.push(request.url()) })
  await f.locator('input[type=file]').first().setInputFiles([textFile('结果.html', html), textFile('长文.txt', 'A'.repeat(140000))])
  await button(f, '预览 结果.html').click()
  const frame = dialog.locator('iframe')
  await expect(frame).toHaveAttribute('sandbox', '')
  await expect(frame.contentFrame().locator('h2')).toHaveText('结果')
  await expect(frame.contentFrame().locator('h2')).toHaveCSS('color', 'rgb(17, 85, 170)')
  await expect(frame.contentFrame().locator('script, iframe, [onclick], [src], [href], meta[http-equiv="refresh"]')).toHaveCount(0)
  await button(dialog, 'HTML').click()
  await expect(dialog.locator('pre')).toHaveText(html)
  expect(outgoing).toEqual([])
  await button(dialog, '关闭预览').click()
  await button(f, '预览 长文.txt').click()
  await expect(dialog.locator('footer')).toContainText('部分内容已截断')
  expect((await dialog.locator('pre').textContent()).length).toBe(128 * 1024)
  await button(dialog, '关闭预览').click()
  await button(f, '移除文件 长文.txt').click()
  await expect(button(f, '预览 长文.txt')).toHaveCount(0)
  await expect(dialog).toHaveCount(0)
})

test('从中间问题分支，保留原附件、后续记录及底部草稿，刷新后仍可切换', async ({ page }) => {
  test.setTimeout(90000)
  const f = frameOf(page)
  await ask(f, '分支前的问题', 1)
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
  await f.locator('input[type=file]').first().setInputFiles([textFile('原附件.txt', 'old'), { name: '图.png', mimeType: 'image/png', buffer: png }])
  await expect(button(f, '移除文件 原附件.txt')).toBeVisible()
  await ask(f, '待修改的问题', 2)
  await ask(f, '旧分支后续记录', 3)
  await editor(f).fill('底部草稿')
  const action = button(f, '编辑并重发').nth(1)
  await action.click()
  const panel = f.getByRole('group', { name: '编辑历史问题' })
  await expect(panel.locator('textarea')).toHaveValue('待修改的问题')
  await expect(panel.locator('img')).toBeVisible()
  await expect(panel).toContainText('原附件.txt')
  await expect(panel).not.toContainText(/点选元素|引用页面|仅可查看|工作区内修改|选择模型/)
  await panel.locator('textarea').fill('这次取消')
  await button(panel, '取消').click()
  await expect(editor(f)).toHaveText('底部草稿')
  await action.click()
  await panel.locator('textarea').fill('改写的问题')
  await panel.locator('input[type=file]').setInputFiles(textFile('新附件.txt', 'new'))
  await expect(panel.locator('.ts-edit-file')).toHaveCount(3)
  await button(panel, '发送').click()
  await expect(f.locator('.ts-history-versions')).toContainText('2 / 2', { timeout: 15000 })
  await expect(f.locator('[data-message-attachments]').last().locator('img')).toBeVisible()
  await expect(f.getByText('原附件.txt', { exact: true })).toBeVisible()
  await expect(f.getByText('新附件.txt', { exact: true })).toBeVisible()
  await expect(f.getByText('旧分支后续记录', { exact: true })).toHaveCount(0)
  await expect(f.getByText('分支前的问题', { exact: true })).toBeVisible()
  await expect(f.getByText('改写的问题', { exact: true })).toBeVisible()
  await expect(f.getByText('已完成', { exact: true })).toHaveCount(2)
  await page.reload()
  await button(f, '上一版问题').click()
  await expect(f.getByText('待修改的问题', { exact: true })).toBeVisible()
  await expect(f.getByText('旧分支后续记录', { exact: true })).toBeVisible()
  await expect(editor(f)).toHaveText('底部草稿')
  await button(f, '下一版问题').click()
  await expect(f.getByText('改写的问题', { exact: true })).toBeVisible()
})

test('夜间点选下拉框，网页预览保留控件文字、尺寸和配色', async ({ page }) => {
  const f = frameOf(page)
  await switchTheme(page, '夜间模式')
  await button(f, '点选元素页面列表').click()
  await button(f.getByRole('dialog'), '规则管理').first().click()
  await expect(page.locator('[data-ai-picker-toolbar]')).toBeVisible()
  const select = '.uiue-filter-toolbar .el-select'
  const source = page.locator(select).first()
  const appearance = el => {
    const rect = el.getBoundingClientRect()
    const style = getComputedStyle(el.querySelector('.el-select__wrapper'))
    return [Math.round(rect.width), Math.round(rect.height), style.backgroundColor, style.color]
  }
  const original = await source.evaluate(appearance)
  await source.click()
  await f.locator('[data-ts-quote] [data-quote-preview-text]').click()
  const dialog = f.locator('dialog.ts-source-preview')
  const preview = dialog.frameLocator('iframe').locator('.el-select')
  await expect(preview).toContainText('全部')
  expect(await preview.evaluate(appearance)).toEqual(original)
  await page.setViewportSize({ width: 460, height: 760 })
  await expect(dialog).toBeVisible()
  expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await expect(preview).toBeVisible()
  await button(dialog, '关闭预览').click()
})

test('页面代码与独立元素标签可预览、框删、单删，发送时只保留剩余项目', async ({ page }) => {
  test.setTimeout(90000)
  const f = frameOf(page)
  const tags = f.locator('[data-ts-quote]')
  await editor(f).fill('保留这些文字')
  await button(f, '引用页面').click()
  await button(f.getByRole('dialog'), '规则管理').click()
  await expect(tags).toHaveCount(1, { timeout: 12000 })
  await tags.locator('[data-quote-preview-text]').click()
  const dialog = f.locator('dialog.ts-source-preview')
  await expect(button(dialog, '网页预览')).toHaveAttribute('aria-pressed', 'true')
  const preview = dialog.frameLocator('iframe[title="网页预览"]')
  await expect(preview.locator('main')).toContainText('重置')
  await button(dialog, '原始大小').click()
  await expect(preview.locator('main')).toBeVisible()
  await button(dialog, '适应宽度').click()
  await expect(preview.locator('main')).toBeVisible()
  await expect.poll(() => preview.locator('html').evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await button(dialog, 'HTML').click()
  await expect(dialog.locator('pre')).toContainText('<main')
  await button(dialog, 'CSS').click()
  await expect(dialog.locator('pre')).toContainText('font-family')
  await button(dialog, 'JavaScript').click()
  await expect(dialog.locator('pre')).toContainText('resetQuery')
  await button(dialog, '关闭预览').click()
  await button(f, '点选元素页面列表').click()
  await button(f.getByRole('dialog'), '规则管理').first().click()
  await expect(page.locator('[data-ai-picker-toolbar]')).toBeVisible()
  async function enclose(first, last, startPad, endPad) {
    const a = await first.boundingBox()
    const b = await last.boundingBox()
    await page.mouse.move(a.x + startPad, a.y + startPad)
    await page.mouse.down()
    await page.mouse.move(b.x + b.width + endPad, b.y + b.height + endPad, { steps: 8 })
    await page.mouse.up()
  }
  await enclose(button(page, '查询').first(), button(page, '重置').first(), -3, 3)
  await expect(tags).toHaveCount(3, { timeout: 15000 })
  await enclose(tags.first(), tags.nth(1), 4, -3)
  await button(f, '删除选中 (2)').click()
  await expect(tags).toHaveCount(1)
  await expect(tags).toContainText('重置')
  await expect(editor(f)).toContainText('保留这些文字')
  await tags.locator('button').click()
  await expect(tags).toHaveCount(0)
  await button(f, '点选元素页面列表').click()
  await button(f.getByRole('dialog'), '规则管理').first().click()
  await expect(page.locator('[data-ai-picker-toolbar]')).toBeVisible()
  await button(page, '重置').first().click()
  await expect(tags).toHaveCount(1, { timeout: 15000 })
  await button(f, '发送消息').click()
  await expect(f.locator('[data-message-bubble] .ts-context-tag')).toHaveCount(1)
  await f.locator('[data-message-bubble] .ts-context-tag button').click()
  await expect(preview.locator('button')).toBeVisible()
  await expect(preview.locator('button')).toContainText('重置')
  await button(dialog, '完整上下文').click()
  const value = JSON.parse(await dialog.locator('pre').textContent())
  const [item] = value.selection
  expect(item.html).toContain('<button')
  expect(item.css).toContain('font-family')
  expect(item.javascript).toContain('resetQuery')
  expect(item.label).toContain('重置')
  expect(value.page.actualData).toBeUndefined()
})
