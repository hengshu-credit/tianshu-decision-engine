const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
const useAi = 'account:ai-use'
const button = (name) => ({ name, exact: true })
async function chooseSelectOption(page, select, label) {
  const control = select.locator(
    'xpath=ancestor::div[contains(concat(" ", normalize-space(@class), " "), " el-select ")][1]',
  )
  await control.click()
  await page.locator('.el-select-dropdown:visible').getByRole('option', { name: label, exact: true }).click()
  if (await select.getAttribute('aria-expanded') === 'true') await control.click()
}
async function open(page, path, permissions, overrides = {}, options = {}, prepare) {
  const apiData = createDetailApiData()
  apiData.set('/api/rule/definition/101/revisions/41/fields', {
    definitionId: '101',
    revisionId: '41',
    status: 'AVAILABLE',
    source: 'FROZEN_ARTIFACT',
    readOnly: true,
    inputFields: [],
    outputFields: [],
    diagnostics: [],
    localOutputNames: [],
  })
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions })
  apiData.set('/api/auth/console/preferences/theme', { ...DEFAULT_THEME_CONFIG, ...overrides })
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false, ...options })
  apiData.set('POST /api/rule/ai/chat', { answer: '测试回执', finish: 'completed', elapsedMs: 500 })
  // 这些用例面向旧版 /ai/chat 工作流。走用户可见的备用入口，原生 DSH 另有独立联调。
  apiData.set('/api/rule/ai/plugins/native', { url: '' })
  const fallback = page.getByRole('button', button('进入临时旧版')).first()
  await page.addLocatorHandler(fallback, async () => { await fallback.click() })
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/stop/*', (route) => route.fulfill({ json: platformResponse(null) }))
  if (prepare) await prepare()
  await page.goto(origin + '/#' + path)
  return harness
}

test('Python 修复展示代码差异并绑定草稿摘要，文件变更后阻止覆盖', async ({ page }) => {
  const book = require('../../../rule-engine-server/src/main/resources/ai/engine.json')
  const patch = book.tools.find((t) => t.name === 'prepare_python_patch')
  const writes = []
  let sha = 'original'
  const harness = await open(
    page,
    '/ai',
    [useAi, 'model:view', 'model:edit', 'model:python-code', 'account:manage', 'role:manage'],
    {},
    { extensionsEnabled: true },
    async () => {
      const respond = (r, data) => r.fulfill({ json: platformResponse(data) })
      await page.route('**/api/rule/ai/extensions', (r) =>
        respond(r, { entries: [], builtins: book.skills, models: [] }),
      )
      await page.route('**/api/rule/ai/mcp', (r) => {
        const { id, method, params } = r.request().postDataJSON()
        if (!id) return r.fulfill({ status: 202 })
        const result =
          method === 'initialize'
            ? { protocolVersion: '2025-11-25', capabilities: { tools: {} } }
            : method === 'tools/list'
              ? {
                  tools: [
                    {
                      ...patch,
                      annotations: { readOnlyHint: true },
                      _meta: { 'tianshu/mode': 'draft' },
                      inputSchema: { examples: [patch.example] },
                    },
                  ],
                }
              : {
                  structuredContent: {
                    operation: params.name,
                    mode: 'draft',
                    arguments: params.arguments,
                    executed: false,
                  },
                }
        return r.fulfill({ json: { jsonrpc: '2.0', id, result } })
      })
      const model = {
        id: '14',
        projectId: '11',
        modelName: '校验样例',
        modelFormat: 'PYTHON_PACKAGE',
        modelConfig: JSON.stringify({
          fileTreeDigest: 'tree',
          files: [{ path: 'score.py', sha256: 'original' }],
        }),
      }
      await page.route('**/api/rule/model/14', (r) => respond(r, model))
      await page.route('**/api/rule/governance/workspaces/MODEL/14', (r) =>
        respond(r, {
          id: '108',
          resourceId: '14',
          snapshotDigest: 'before',
          draftSnapshotJson: JSON.stringify(model),
          status: 'EDITING',
        }),
      )
      await page.route('**/api/rule/model/draft/14/108/python-file?*', (r) =>
        respond(r, { path: 'score.py', sha256: sha, text: 'def score(x):\n    return x / 0\n' }),
      )
      await page.route('**/api/rule/model/draft/14/108/python-files', (r) => {
        writes.push(r.request().postDataJSON())
        return respond(r, { id: '108', resourceId: '14', status: 'EDITING', snapshotDigest: 'after' })
      })
    },
  )
  // 内置操作由会话提议进入。/mcp 只列个人接入的外部服务。
  await page.route('**/api/rule/ai/chat', route => route.fulfill({
    json: platformResponse({
      answer: '请提供修复参数。\n```tianshu-action\n' + JSON.stringify({ tool: patch.name, arguments: patch.example }) + '\n```',
      skill: 'python-debug', finish: 'completed', elapsedMs: 20,
    }),
  }))
  await page.getByLabel('输入 AI 消息').fill('Python 模型代码修复')
  await page.getByRole('button', button('发送')).click()
  const card = page.locator('.ts-engine-action')
  await expect(card).toContainText('prepare_python_patch')
  await card.getByRole('textbox').fill(
    JSON.stringify({
      modelId: '14',
      draftId: '108',
      path: 'score.py',
      reason: '修复除零并以 4 验证预期 2',
      edits: [{ before: 'x / 0', after: 'x / 2' }],
    }),
  )
  await card.getByText('预览操作').click()
  await expect(card.locator('.ea-review')).toContainText('x / 2')
  expect(writes).toHaveLength(0)
  sha = 'changed'
  await card.getByRole('checkbox').check()
  await card.getByText('保存草稿').click()
  await expect(card.getByRole('alert')).toContainText('重新预览')
  expect(writes).toHaveLength(0)
  await card.getByText('返回修改').click()
  sha = 'original'
  await card.getByText('预览操作').click()
  await card.getByRole('checkbox').check()
  await card.getByText('保存草稿').click()
  await expect(card.locator('.ea-result')).toContainText('EDITING')
  expect(writes).toHaveLength(1)
  expect(writes[0]).toMatchObject({
    expectedSnapshotDigest: 'before',
    expectedFileTreeDigest: 'tree',
    changes: [
      {
        op: 'REPLACE_TEXT',
        path: 'score.py',
        text: 'def score(x):\n    return x / 2\n',
        expectedOldSha256: 'original',
      },
    ],
  })
  harness.assertClean()
})

test('自然语言生成引擎提议，复核前不写入，确认后仅创建一次名单草稿并可起草台账', async ({ page }) => {
  const posted = []
  const draft = { projectId: '11', changes: { listName: '测试灰名单', listCode: 'QA_GREY', listType: 'GREY' } }
  const book = require('../../../rule-engine-server/src/main/resources/ai/engine.json')
  const tools = book.tools.filter((t) => ['prepare_list', 'prepare_ledger'].includes(t.name))
  const harness = await open(
    page,
    '/ai',
    [useAi, 'list:view', 'list:create', 'ledger:edit'],
    {},
    { extensionsEnabled: true },
    async () => {
      await page.route('**/api/rule/ai/extensions', (r) =>
        r.fulfill({ json: platformResponse({ entries: [], builtins: book.skills, models: [] }) }),
      )
      await page.route('**/api/rule/ai/mcp', (r) => {
        const { id, method, params } = r.request().postDataJSON()
        if (!id) return r.fulfill({ status: 202 })
        const result =
          method === 'initialize'
            ? { protocolVersion: '2025-11-25', capabilities: { tools: {} } }
            : method === 'tools/list'
              ? {
                  tools: tools.map((t) => ({
                    name: t.name,
                    description: t.description,
                    annotations: { readOnlyHint: true },
                    _meta: { 'tianshu/mode': t.mode },
                    inputSchema: { examples: [t.example] },
                  })),
                }
              : {
                  structuredContent: {
                    operation: params.name,
                    mode: 'draft',
                    arguments: params.arguments,
                    executed: false,
                  },
                }
        return r.fulfill({ json: { jsonrpc: '2.0', id, result } })
      })
      await page.route('**/api/rule/ai/chat', (r) => {
        expect(r.request().postDataBuffer().toString()).toContain('builtin/lists')
        const answer =
          '请核对名单配置。\n```tianshu-action\n' +
          JSON.stringify({ tool: 'prepare_list', arguments: draft }) +
          '\n```'
        return r.fulfill({
          json: platformResponse({ answer, skill: 'lists', finish: 'completed', elapsedMs: 70 }),
        })
      })
      await page.route('**/api/rule/governance/drafts', (r) => {
        posted.push(r.request().postDataJSON())
        return r.fulfill({ json: platformResponse({ id: '1009', status: 'EDITING', projectId: '11', snapshotDigest: 'draft-1009' }) })
      })
      await page.route('**/api/rule/ai/restore/request/1009', (r) =>
        r.fulfill({ json: platformResponse({ message: '已撤销草稿' }) }),
      )
      await page.route('**/api/rule/ai/history/*/changes', (r) =>
        r.fulfill({ json: platformResponse(null) }),
      )
    },
  )
  await page.getByLabel('输入 AI 消息').fill('帮我在项目11创建测试灰名单 QA_GREY')
  await page.getByRole('button', button('发送')).click()
  const card = page.locator('.ts-engine-action').first()
  await expect(card).toContainText('配置名单库草稿')
  expect(posted).toHaveLength(0)
  await card.getByText('预览操作').click()
  await expect(card.locator('.ea-review')).toContainText('QA_GREY')
  const submit = card.getByRole('button', button('保存草稿'))
  await expect(submit).toBeDisabled()
  expect(posted).toHaveLength(0)
  await card.getByRole('checkbox').check()
  await submit.click()
  await expect(card.locator('.ea-result')).toContainText('EDITING')
  await expect(submit).toHaveCount(0)
  expect(posted).toHaveLength(1)
  expect(posted[0]).toMatchObject({ resourceType: 'LIST_LIBRARY', action: 'CREATE' })
  expect(JSON.parse(posted[0].snapshotJson)).toMatchObject({ ...draft.changes, projectId: '11' })
  await expect(card.locator('.ea-changes')).toContainText('本轮修改的引擎内容')
  await card.getByRole('button', { name: '整体复原' }).click()
  await expect(card.locator('.ea-changes')).toContainText('已复原')
  await card.getByText('据此起草台账').click()
  await expect(page.locator('.ts-engine-action').last().locator('textarea')).toHaveValue(/1009/)
  expect(posted).toHaveLength(1)
  harness.assertClean()
})

test('个人扩展通过配置进入模型菜单、技能库和本机 MCP 调用，密钥不落浏览器缓存', async ({ page }) => {
  const entries = [],
    calls = []
  const secret = 'synthetic-test-only'
  const harness = await open(page, '/ai', [useAi], {}, { extensionsEnabled: true }, async () => {
    await page.route('**/api/rule/ai/extensions**', async (route) => {
      const request = route.request()
      if (request.url().endsWith('/models')) {
        expect(request.headers()['x-ai-provider-key']).toBe(secret)
        return route.fulfill({ json: platformResponse(['team/model-a', 'team/model-b']) })
      }
      if (request.method() === 'POST') {
        const row = request.postDataJSON()
        expect(request.postData()).not.toContain(secret)
        const id = 'entry' + entries.length
        entries.push({ ...row, id })
        return route.fulfill({ json: platformResponse(id) })
      }
      return route.fulfill({
        json: platformResponse({
          entries,
          builtins: [{ id: 'boundary', name: '边界测试', description: '边界校验' }],
          models: entries
            .filter((e) => e.kind === 'provider')
            .map((e) => ({
              id: 'personal:' + e.id + ':1',
              name: e.models[0],
              provider: e.name,
              efforts: e.efforts,
            })),
        }),
      })
    })
    const rpc = async (route) => {
      const headers = {
        'access-control-allow-origin': '*',
        'access-control-allow-headers': '*',
        'access-control-allow-methods': 'POST, OPTIONS',
      }
      if (route.request().method() === 'OPTIONS') return route.fulfill({ status: 204, headers })
      const { id, method, params } = route.request().postDataJSON()
      if (!id) return route.fulfill({ status: 202, headers })
      const result = {
        initialize: { protocolVersion: '2025-11-25', capabilities: { tools: {} } },
        'tools/list': {
          tools: [
            { name: 'status', description: '检查状态', annotations: { readOnlyHint: true } },
            { name: 'remove', annotations: { destructiveHint: true } },
          ],
        },
        'tools/call': { structuredContent: { count: 17 } },
      }[method]
      if (method === 'tools/call') calls.push(params)
      return route.fulfill({ headers, json: { jsonrpc: '2.0', id, result } })
    }
    await page.route('**/api/rule/ai/mcp', rpc)
    await page.route('http://127.0.0.1:18880/mcp', rpc)
  })
  const modal = page.locator('dialog.ts-ai-options')
  const click = (name) => modal.getByRole('button', button(name)).click()
  await page.getByRole('button', button('助手设置')).click()
  await click('对话模型')
  await click('添加连接')
  await modal.getByPlaceholder('填写可识别的名称').fill('我的供应商')
  await modal.getByPlaceholder('https://example.com/v1').fill('https://example.com/v1')
  await modal.locator('input[type=password]').fill(secret)
  await click('获取模型')
  await modal.getByLabel('team/model-b').check()
  await click('保存连接')
  await expect(modal.locator('.ext-card').filter({ hasText: '我的供应商' })).toContainText('team/model-b')
  await chooseSelectOption(page, modal.getByRole('combobox', { name: '默认模型' }), 'team/model-b')
  await click('Skills')
  await expect(modal.getByRole('switch', { name: '边界测试' })).toBeChecked()
  await click('安装技能')
  await modal.getByRole('button', button('查看并安装')).first().click()
  await click('确认安装')
  await expect(modal.locator('.ext-card').filter({ hasText: 'billing-audit' })).toBeVisible()
  await click('MCP')
  await expect(modal.getByRole('switch', { name: '天枢 MCP' })).toBeChecked()
  const incoming = page.waitForEvent('download')
  await click('下载本机桥接包')
  const zip = await incoming
  expect(zip.suggestedFilename()).toBe('tianshu-local-mcp.zip')
  const { unzipSync, strFromU8 } = require('fflate')
  const contents = unzipSync(await require('node:fs/promises').readFile(await zip.path()))
  expect(strFromU8(contents['README.md'])).toContain(origin)
  expect(strFromU8(contents['local-mcp.mjs'])).toContain('StdioClientTransport')
  expect(JSON.parse(strFromU8(contents['package.json'])).dependencies['@modelcontextprotocol/sdk']).toBeTruthy()
  await click('添加 MCP')
  await modal.getByPlaceholder('填写可识别的名称').fill('我的本机')
  await modal.locator('input[type=url]').fill('http://127.0.0.1:18880/mcp')
  await click('发现工具')
  await expect(modal.getByLabel('status')).toBeChecked()
  await expect(modal.getByText('remove')).toHaveCount(0)
  await click('保存连接')
  await expect(modal.locator('.ext-card').filter({ hasText: '我的本机' })).toBeVisible()
  await click('保存设置')
  await expect(page.getByRole('button', button('选择模型'))).toContainText('team/model-b')
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('生成边界用例')
  await expect(page.locator('.tags')).toContainText('自动匹配 · 边界测试')
  await input.fill('查询数量')
  await input.fill('/mcp')
  await input.press('Enter')
  const mcpDialog = page.getByRole('dialog', { name: 'MCP服务' })
  await expect(mcpDialog).toBeVisible()
  await mcpDialog.getByRole('button', button('status')).click()
  await input.fill('查询数量')
  expect(calls).toHaveLength(0)
  const outgoing = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  const body = (await outgoing).postDataBuffer().toString()
  expect(body).toContain('"count":17')
  expect(body).not.toContain(secret)
  expect(calls).toEqual([{ name: 'status', arguments: {} }])
  expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(secret)
  await expect(page.locator('.answer')).toContainText('测试回执')
  harness.assertClean()
})

test('添加连接可搜索勾选和手动补录模型，默认设置与工作台按强度展示档位', async ({ page }) => {
  const catalog = [
    'team/GPT-4o-Mini',
    'gpt-4o-audio',
    'gpt-4o',
    ...Array.from({ length: 92 }, (_, i) => 'model-' + i),
  ]
  const entries = []
  const harness = await open(
    page,
    '/ai',
    [useAi],
    { colorScheme: 'DARK' },
    { extensionsEnabled: true },
    async () => {
      await page.route('**/api/rule/ai/mcp', (route) => {
        const { id } = route.request().postDataJSON()
        return route.fulfill({
          json: { jsonrpc: '2.0', id, result: { protocolVersion: '2025-11-25', tools: [] } },
        })
      })
      await page.route('**/api/rule/ai/extensions**', (route) => {
        const request = route.request()
        if (request.url().endsWith('/models')) return route.fulfill({ json: platformResponse(catalog) })
        if (request.method() === 'POST') {
          entries.push({ ...request.postDataJSON(), id: 'provider' })
          return route.fulfill({ json: platformResponse('provider') })
        }
        const models = entries.flatMap((row) =>
          row.models.map((name) => ({
            id: 'personal:provider:' + name,
            name,
            provider: row.name,
            efforts: row.efforts,
            defaultEffort: 'low',
          })),
        )
        return route.fulfill({ json: platformResponse({ entries, models, builtins: [] }) })
      })
    },
  )
  const modal = page.getByRole('dialog', button('助手配置'))
  const click = (name) => modal.getByRole('button', button(name)).click()
  await page.getByRole('button', button('助手设置')).click()
  await click('对话模型')
  await click('添加连接')
  await chooseSelectOption(page, modal.getByRole('combobox', { name: '供应商模板' }), 'OpenAI')
  await click('获取模型')
  const query = modal.getByLabel('模型 ID', { exact: true })
  const choices = modal.locator('.ext-choices').getByRole('checkbox')
  await expect(choices).toHaveCount(95)
  await query.click()
  const suggestions = modal.getByRole('option').filter({ visible: true })
  await expect(suggestions).toHaveCount(95)
  await query.fill('MINI gpt')
  await expect(suggestions).toHaveCount(1)
  await expect(choices).toHaveCount(1)
  await expect(suggestions).toHaveText(['team/GPT-4o-Mini'])
  await suggestions.click()
  await expect(query).toHaveValue('')
  await expect(modal.getByLabel('team/GPT-4o-Mini')).toBeChecked()
  await query.fill('gpt4o')
  await expect(suggestions).toHaveCount(3)
  await query.press('ArrowDown')
  await query.press('Enter')
  await expect(modal.getByLabel('gpt-4o-audio')).toBeChecked()
  await query.click()
  await expect(suggestions).toHaveCount(95)
  await query.fill('Custom/V3-XL')
  await expect(suggestions).toHaveCount(0)
  await query.press('Enter')
  await expect(modal.getByLabel('Custom/V3-XL')).toBeChecked()
  await query.fill('Custom/V3-XL')
  await click('添加模型')
  await expect(choices).toHaveCount(96)
  await query.fill('audio')
  await expect(suggestions).toHaveText(['gpt-4o-audio'])
  await query.press('Escape')
  await expect(query).toHaveValue('audio')
  await query.press('Escape')
  await expect(query).toHaveValue('')
  await click('获取模型')
  await expect(modal.getByLabel('Custom/V3-XL')).toBeChecked()
  const levels = ['极高', '中', '高', '低', '关闭']
  for (const level of levels) await modal.getByRole('checkbox', button(level)).check()
  await query.fill('model-9')
  await query.press('Escape')
  await expect(modal).toBeVisible()
  await expect(suggestions).toHaveCount(0)
  await expect(choices).toHaveCount(3)
  await modal.getByRole('checkbox', button('model-90')).check()
  await click('保存连接')
  await chooseSelectOption(page, modal.getByRole('combobox', { name: '默认模型' }), 'team/GPT-4o-Mini')
  expect(entries[0].models).toEqual(['team/GPT-4o-Mini', 'gpt-4o-audio', 'Custom/V3-XL', 'model-90'])
  const ordered = ['关闭', '低', '中', '高', '极高']
  await modal
    .getByRole('combobox', { name: '默认思考强度' })
    .locator('xpath=ancestor::div[contains(concat(" ", normalize-space(@class), " "), " el-select ")][1]')
    .click()
  await expect(page.locator('.el-select-dropdown:visible').getByRole('option')).toHaveText(ordered)
  await page.keyboard.press('Escape')
  await click('保存设置')
  await page.getByRole('button', button('思考强度')).click()
  const menu = page.getByRole('listbox', button('可用思考强度'))
  await expect(menu.getByRole('option')).toHaveText(ordered)
  await expect(menu.getByRole('option', { selected: true })).toHaveText('低')
  harness.assertClean()
})

test('助手罗盘跟随主题预览、导航位置和系统减少动态效果设置', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'no-preference' })
  const harness = await open(page, '/rule', [useAi, 'rule:view'])
  const launch = page.getByRole('button', button('AI 助手'))
  const logo = launch.locator('.tianshu-ai-logo')
  const palette = (icon) =>
    icon.locator('.orbit stop').evaluateAll((nodes) => nodes.map((node) => getComputedStyle(node).stopColor))
  const animations = (icon) => icon.evaluate((node) => node.getAnimations({ subtree: true }).length)
  await expect(page.locator('.sidebar-menu [data-menu-path="/ai"] .tianshu-ai-logo')).toBeVisible()
  await expect(logo).toBeVisible()
  await expect.poll(() => animations(logo)).toBeGreaterThan(0)
  const original = await palette(logo)
  expect(new Set(original).size).toBe(3)
  await launch.click()
  const header = page.locator('.ts-chat-head:visible .tianshu-ai-logo')
  await expect(header).toBeVisible()
  expect(await palette(header)).toEqual(original)
  await page.getByRole('button', button('在工作台打开')).click()
  await expect(page.locator('.ts-ai-chat.is-full .tianshu-ai-logo')).toBeVisible()
  await page.getByRole('button', button('reader的账户菜单')).click()
  await page.getByRole('menuitem', button('主题设置')).click()
  const drawer = page.getByRole('dialog', button('主题设置'))
  await drawer.getByRole('button', button('主题蓝')).click()
  await expect.poll(() => palette(logo)).not.toEqual(original)
  const blue = await palette(logo)
  expect(new Set(blue).size).toBe(3)
  await drawer.getByRole('button', button('夜间模式')).click()
  await expect.poll(() => palette(logo)).not.toEqual(blue)
  await drawer.getByRole('button', button('顶部菜单')).click()
  await expect(page.locator('.top-navigation__menu [data-menu-path="/ai"] .tianshu-ai-logo')).toBeVisible()
  expect(await palette(header)).toEqual(await palette(logo))
  await drawer.getByRole('button', button('取消')).click()
  await expect.poll(() => palette(logo)).toEqual(original)
  await page.emulateMedia({ reducedMotion: 'reduce' })
  for (const icon of [logo, header]) {
    await expect.poll(() => animations(icon)).toBe(0)
    await expect(icon).toBeVisible()
    expect(await palette(icon)).toEqual(original)
  }
  await page.emulateMedia({ reducedMotion: 'no-preference' })
  await expect.poll(() => animations(header)).toBeGreaterThan(0)
  harness.assertClean()
})

test('工作台首屏和新会话展示清单，筛选只填写草稿，发送后仍可重开', async ({ page }) => {
  await page.setViewportSize({ width: 1710, height: 1072 })
  const harness = await open(page, '/ai', [useAi, 'rule:view', 'billing:view'])
  const items = page.locator('[data-scenario]')
  const input = page.getByLabel('输入 AI 消息')
  await expect(items).toHaveCount(64)
  await expect(page.locator('[data-group]')).toHaveCount(16)
  await expect(items.last()).toBeInViewport({ ratio: 1 })
  await page.getByRole('button', { name: /运行与成本/ }).click()
  await expect(items).toHaveCount(12)
  const search = page.getByRole('searchbox', { name: '搜索场景' })
  await search.fill('账单 多收')
  await expect(items).toHaveCount(1)
  await items.click()
  await expect(input).toHaveValue(/多收了 18 笔/)
  await expect(input).toBeFocused()
  expect(harness.requests.filter((r) => r.url.includes('/ai/chat'))).toHaveLength(0)
  await page.getByRole('button', button('发送')).click()
  await expect(page.locator('.answer')).toHaveText('测试回执')
  const replyLogo = page.locator('.ts-answer-title .tianshu-ai-logo')
  await expect(replyLogo).toBeVisible()
  expect(await replyLogo.evaluate((node) => node.getAnimations({ subtree: true }).length)).toBe(0)
  await page.getByRole('button', button('场景清单')).click()
  await chooseSelectOption(page, page.getByRole('combobox', { name: '场景优先级' }), 'P2')
  await expect(items).toHaveCount(3)
  await page.getByRole('button', button('新建会话')).click()
  await expect(items).toHaveCount(64)
  await expect(input).toHaveValue('')
  await expect(page.locator('.answer')).toHaveCount(0)
  harness.assertClean()
})

test('已提交问题可编辑重发，编辑状态仍可添加本地附件', async ({ page }) => {
  const harness = await open(page, '/ai', [useAi])
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('原始问题')
  await page.getByRole('button', button('发送')).click()
  await expect(page.locator('.user-msg').first()).toContainText('原始问题')

  await page.getByRole('button', { name: '编辑问题 原始问题' }).click()
  await expect(page.locator('.ts-inline-editor')).toBeVisible()
  const editInput = page.getByLabel('编辑 AI 消息')
  await expect(editInput).toHaveValue('原始问题')
  await editInput.fill('修改后的问题')
  await page.getByLabel('选择编辑附件').setInputFiles({
    name: '编辑附件.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('edit attachment'),
  })
  await expect(page.locator('.ts-inline-files')).toContainText('编辑附件.txt')

  const submitted = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  const body = (await submitted).postDataBuffer().toString()
  expect(body).toContain('修改后的问题')
  expect(body).toContain('编辑附件.txt')
  await expect(page.locator('.ts-user-turn')).toHaveCount(1)
  await expect(page.locator('.ts-version-switch')).toContainText('2 / 2')
  await page.getByRole('button', { name: '上一版本，第 1 个版本' }).click()
  await expect(page.locator('.user-msg')).toContainText('原始问题')
  await expect(page.locator('.ts-version-switch')).toContainText('1 / 2')
  await page.getByRole('button', { name: '下一版本，第 2 个版本' }).click()
  await expect(page.locator('.user-msg')).toContainText('修改后的问题')
  await expect(page.locator('.ts-inline-editor')).toHaveCount(0)
  harness.assertClean()
})

test('工作台发起跨页点选，取消及重复点选不改变草稿，只发送已确认引用', async ({ page }) => {
  const harness = await open(page, '/ai', [useAi, 'rule:view'])
  const pick = page.getByRole('button', button('点选元素'))
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('解释选中的内容')
  await pick.click()
  const dialog = page.getByRole('dialog', { name: '选择天枢页面' })
  await expect(dialog).toBeVisible()
  await expect(dialog.getByRole('button', button('账单管理'))).toHaveCount(0)
  await dialog.getByRole('button', button('规则管理')).click()
  const field = page.getByPlaceholder('规则编码', { exact: true }).first()
  const chip = page.locator('.ts-selected')
  const active = page.locator('html.ts-choosing')
  await expect(active).toHaveCount(1)
  await field.hover()
  await expect(page.locator('.ts-pick-tip')).toHaveText('字段 · 规则编码')
  await expect(page.locator('.ts-pick-box')).toBeVisible()
  await field.click()
  await expect(chip).toHaveText('字段 · 规则编码')
  await expect(input).toHaveValue('解释选中的内容')
  await pick.click()
  await expect(active).toHaveCount(1)
  await field.click()
  await expect(chip).toHaveCount(1)
  await pick.click()
  await expect(active).toHaveCount(1)
  await page.keyboard.press('Escape')
  await expect(active).toHaveCount(0)
  await expect(chip).toHaveCount(1)
  await pick.click()
  await expect(active).toHaveCount(1)
  await page.locator('.layout-main a[data-action="detail"]').first().click()
  await expect(chip).toHaveCount(2)
  await expect(page).toHaveURL(origin + '/#/ai')
  expect(harness.requests.some((r) => r.url.endsWith('/definition/101'))).toBe(false)
  await page.getByRole('button', button('移除引用 字段 · 规则编码')).click()
  const submitted = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  const body = (await submitted).postDataBuffer().toString('utf8')
  expect(body).toContain('操作 · 详情')
  expect(body).not.toContain('字段 · 规则编码')
  await expect(chip).toHaveCount(0)
  await expect(page.locator('.user-msg')).toContainText('操作 · 详情')
  harness.assertClean()
})

test('侧栏引用页签后切换工作台不中断，权限与会话保持，换模型后继续同一条历史', async ({ page }) => {
  await page.setViewportSize({ width: 1680, height: 940 })
  const bodies = []
  let finish
  const gate = new Promise((resolve) => { finish = resolve })
  const harness = await open(page, '/rule', [useAi, 'rule:view', 'variable:view'], {}, { models: ['first', 'second'] })
  await page.route('**/api/rule/ai/chat', async (route) => {
    bodies.push(route.request().postDataBuffer().toString())
    await gate
    const result = platformResponse({ answer: '完整回答', finish: 'completed', elapsedMs: 100 })
    return route.fulfill({
      contentType: 'application/x-ndjson',
      body: [JSON.stringify({ delta: '首段', reset: true }), JSON.stringify({ result }), ''].join('\n'),
    })
  })
  const click = (name) => page.getByRole('button', button(name)).click()
  await page.locator('.sidebar-menu [data-menu-path="/variable"]').click()
  await click('AI 助手')
  await click('引用页面')
  const dialog = page.getByRole('dialog', button('引用页面'))
  const tabs = dialog.getByRole('group', button('已打开的页签')).getByRole('button')
  await expect(tabs).toHaveText(['规则管理', '变量管理'])
  expect(new Set(await tabs.evaluateAll((items) => items.map((item) => item.offsetWidth))).size).toBe(1)
  await expect(dialog.getByText('账单管理')).toHaveCount(0)
  await tabs.first().click()
  await expect(page).toHaveURL(/#\/variable/)
  await click('授权模式')
  await page.getByRole('menuitem', { name: /^只读/ }).click()
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('侧栏问题')
  await click('发送')
  await expect.poll(() => bodies.length).toBe(1)
  expect(bodies[0]).toContain('引用页面：规则管理')
  expect(bodies[0]).toContain('read-only')
  await click('在工作台打开')
  await expect(page.locator('.ts-history-row button:first-child')).toHaveText(['侧栏问题'])
  await expect(page.getByRole('button', button('停止'))).toBeVisible()
  await expect(page.locator('.ts-thread-loader')).toBeVisible()
  await expect(page.locator('.ts-ai-chat.is-full .send .el-icon')).toBeVisible()
  await click('返回业务页侧栏')
  await expect(page.locator('.ts-ai-side .send')).toHaveText('停止')
  finish()
  await expect(page.locator('.answer')).toHaveText('完整回答')
  await click('在工作台打开')
  await expect(page.getByRole('button', button('授权模式'))).toHaveText('只读')
  await click('选择模型')
  await page.getByRole('option', button('second')).click()
  await expect(page.locator('.answer')).toHaveText('完整回答')
  await input.fill('接着问')
  await click('发送')
  await expect(page.locator('.answer')).toHaveCount(2)
  await expect(page.locator('.ts-history-row')).toHaveCount(1)
  const ids = bodies.map((body) => body.match(/"conversation":"([^"]+)"/)[1])
  expect(ids[0]).toBe(ids[1])
  expect(bodies[1]).toContain('"model":"second"')
  await input.fill('/permission')
  await input.press('Enter')
  await page.getByRole('menuitem', { name: /^完全访问/ }).click()
  await expect(page.getByRole('button', button('授权模式'))).toHaveText('完全访问')
  await page.locator('.ts-history .ts-start').click()
  await expect(page.getByRole('button', button('授权模式'))).toHaveText('工作区写入')
  harness.assertClean()
})

test('侧栏跟随业务页和点选目标，放大至工作台保留引用，切换业务页清除', async ({ page }) => {
  const harness = await open(page, '/rule', [useAi, 'rule:view', 'variable:view', 'project:view'])
  await page.getByRole('button', button('AI 助手')).click()
  const side = page.locator('.ts-ai-side')
  await expect(side.locator('.ts-suggestions-page')).toHaveText('规则管理')
  await expect(side.locator('.ts-suggestion').first()).toContainText('准入政策')
  await side.getByRole('button', button('换一组')).click()
  await expect(side.locator('.ts-suggestion').first()).not.toContainText('准入政策')
  await side.getByRole('button', button('点选元素')).click()
  await expect(page.locator('.ts-ai-hint')).toBeVisible()
  await page.getByPlaceholder('规则编码', { exact: true }).first().click()
  await expect(side.locator('.ts-suggestion').first()).toContainText('这个字段')
  await side.locator('.ts-suggestion').first().click()
  await side.getByRole('button', button('在工作台打开')).click()
  await expect(page.locator('.ts-ai-chat.is-full .ts-selected')).toHaveCount(1)
  await expect(page.locator('.ts-ai-chat.is-full').getByLabel('输入 AI 消息')).toHaveValue(/这个字段/)
  await page.locator('.sidebar-menu [data-menu-path="/variable"]').click()
  await page.keyboard.press('Control+j')
  await expect(side.locator('.ts-selected')).toHaveCount(0)
  await expect(side.locator('.ts-suggestions-page')).toHaveText('变量管理')
  await expect(side.locator('.ts-suggestion').first()).toContainText('风险等级')
  await side.getByRole('button', button('全部场景')).click()
  await expect(side.locator('[data-scenario]')).toHaveCount(64)
  await side.getByRole('button', button('返回推荐')).click()
  await expect(side.locator('.ts-suggestions-page')).toHaveText('变量管理')
  harness.assertClean()
})

test('夜间模式与手机宽度下，清单、对话框和点选入口均在可视区', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 740 })
  const harness = await open(page, '/ai', [useAi, 'rule:view'], { colorScheme: 'DARK' })
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  await expect(page.getByRole('button', button('AI 助手')).locator('.tianshu-ai-logo')).toBeInViewport({
    ratio: 1,
  })
  await expect(page.locator('[data-scenario]')).toHaveCount(64)
  await expect(page.getByLabel('输入 AI 消息')).toBeInViewport()
  const controls = await page.locator('.ts-editor-actions').evaluate((el) =>
    ['.ts-permission', '.ts-model-trigger', '.ts-effort-trigger', '.send'].map((selector) =>
      el.querySelector(selector).getBoundingClientRect().toJSON(),
    ),
  )
  for (let index = 1; index < controls.length; index++) {
    expect(controls[index].x).toBeGreaterThan(controls[index - 1].right)
    expect(Math.abs(controls[index].y - controls[0].y)).toBeLessThanOrEqual(2)
    expect(controls[index].width).toBeGreaterThan(20)
  }
  expect(controls.at(-1).right).toBeLessThanOrEqual(360)
  await page.getByRole('button', button('点选元素')).click()
  const modal = page.getByRole('dialog', { name: '选择天枢页面' })
  await expect(modal).toBeVisible()
  expect(await modal.evaluate((node) => node.scrollWidth - node.clientWidth)).toBe(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBe(0)
  await modal.getByRole('button', button('规则管理')).click()
  await page.locator('[data-ai-picker-toolbar] button').click()
  await expect(page.locator('.ts-pick-tip')).toHaveCount(0)
  await expect(page.locator('[data-scenario]')).toHaveCount(64)
  harness.assertClean()
})

test('没有助手权限时直达和快捷键都不能打开助手', async ({ page }) => {
  const harness = await open(page, '/ai', ['rule:view'])
  await expect(page).toHaveURL(/#\/dashboard/)
  await page.keyboard.press('Control+j')
  await expect(page.locator('.ts-ai-chat,.ts-ai-launch,[data-menu-path="/ai"]')).toHaveCount(0)
  expect(harness.requests.filter((r) => r.url.includes('/rule/ai/'))).toHaveLength(0)
  harness.assertClean()
})

test('模型按供应商分组，切换强度后发送对应 ID 和档位，历史记录不随选择变化', async ({ page }) => {
  const harness = await open(
    page,
    '/ai',
    [useAi],
    {},
    {
      modelOptions: [
        {
          id: 'ds-1',
          provider: 'DeepSeek',
          name: 'deepseek-flash',
          efforts: ['off', 'low', 'high', 'max'],
          defaultEffort: 'low',
        },
        {
          id: 'ds-2',
          provider: 'DeepSeek',
          name: 'deepseek-v4-pro',
          efforts: ['low', 'high'],
          defaultEffort: 'high',
        },
        {
          id: 'corp',
          provider: '内部网关',
          name: 'deepseek-flash',
          efforts: ['low', 'high'],
          defaultEffort: 'high',
        },
        { id: 'plain', provider: '内部网关', name: '基础模型', efforts: [] },
      ],
    },
  )
  const model = page.getByRole('button', button('选择模型'))
  const effort = page.getByRole('button', button('思考强度'))
  const input = page.getByLabel('输入 AI 消息')
  await expect(model).toHaveText('deepseek-flash')
  await expect(effort).toContainText('低')
  await expect(page.locator('.ts-provider')).toHaveCount(0)
  await input.fill('样本检查')
  await model.click()
  await expect(page.getByRole('group', button('DeepSeek')).getByRole('option')).toHaveCount(2)
  const internal = page.getByRole('group', button('内部网关'))
  await internal.getByRole('option', button('deepseek-flash')).click()
  await expect(input).toHaveValue('样本检查')
  await expect(model).toHaveText('deepseek-flash')
  await expect(effort).toContainText('高')
  await effort.click()
  await expect(page.getByRole('option', button('最高'))).toHaveCount(0)
  await page.getByRole('option', button('低')).click()
  const submitted = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  const body = (await submitted).postDataBuffer().toString('utf8')
  expect(body).toContain('"model":"corp"')
  expect(body).toContain('"reasoningEffort":"low"')
  await expect(page.locator('.ts-answer-title')).toContainText('deepseek-flash · 思考强度 低')
  await effort.click()
  await page.getByRole('option', button('高')).click()
  await expect(page.locator('.ts-answer-title')).toContainText('思考强度 低')
  await input.fill('/model')
  await input.press('Enter')
  await internal.getByRole('option', button('基础模型')).click()
  await expect(effort).toBeDisabled()
  harness.assertClean()
})

test('富文本与本地附件渲染，网页脚本隔离且不自动获取外部图片', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const harness = await open(page, '/ai', [useAi])
  const external = []
  await page.route('https://images.example.org/**', (route) => {
    external.push(route.request().url())
    return route.abort()
  })
  const text = [
    '### 样本分析',
    '|项目|值|',
    '|---|---|',
    '|分数|487|',
    '',
    '$$\\frac{12}{100}$$',
    '',
    '```sql',
    'SELECT 1;',
    '```',
    '',
    '![小图](data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/pZsAAAAASUVORK5CYII=)',
    '![外部图](https://images.example.org/img.png)',
    '',
    '```html',
    '<h1>预览标题</h1><script>document.body.textContent="不应执行"</script>',
    '```',
    '',
    '```mermaid',
    'flowchart LR',
    '  A-->B',
    '```',
  ].join('\n')
  await page.route(origin + '/api/rule/ai/chat', (r) =>
    r.fulfill({ json: platformResponse({ answer: text, finish: 'completed', elapsedMs: 10 }) }),
  )
  const file = page.locator('.ts-ai-chat input[type=file]')
  await file.setInputFiles({ name: 'check.md', mimeType: 'text/markdown', buffer: Buffer.from('**输入样本**') })
  await page.getByRole('button', button('预览 check.md')).click()
  await expect(page.locator('.ts-ai-dialog .ts-rich strong')).toHaveText('输入样本')
  await page.locator('.ts-ai-dialog').getByRole('button', button('关闭')).last().click()
  await page.getByLabel('输入 AI 消息').fill('检查样本')
  await page.getByRole('button', button('发送')).click()
  const answer = page.locator('.answer')
  await expect(answer.locator('tbody')).toContainText('487')
  await expect(answer.locator('.katex-display')).toHaveCount(1)
  await expect(answer.locator('.hljs-keyword')).toHaveText('SELECT')
  await expect(answer.locator('img')).toHaveCount(1)
  await expect(answer.getByRole('button', { name: /加载图片/ })).toHaveCount(1)
  const html = answer.locator('iframe[title=网页预览]')
  await expect(html).toHaveAttribute('sandbox', '')
  await expect(html.contentFrame().locator('h1')).toHaveText('预览标题')
  await expect(html.contentFrame().locator('script')).toHaveCount(0)
  await expect(answer.frameLocator('iframe[title="Mermaid 图表"]').locator('svg')).toHaveCount(1)
  await answer.getByRole('button', button('源码')).first().click()
  await expect(answer.locator('.ts-reply-preview pre')).toContainText('<h1>预览标题</h1>')
  await answer.getByRole('button', button('预览')).first().click()
  await answer.getByRole('button', button('放大')).first().click()
  await expect(answer.locator('dialog[open] iframe')).toHaveCount(1)
  await page.keyboard.press('Escape')
  expect(external).toHaveLength(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBe(0)
  harness.assertClean()
})

test('附件打开 PDF 在本地翻页缩放，引用文字只进草稿，可下载原件', async ({ page }) => {
  const sample = await page.context().newPage()
  await sample.setContent('<h1>Page One</h1><h1 style="break-before:page">Page Two 7761</h1>')
  const pdf = await sample.pdf()
  await sample.close()
  const harness = await open(page, '/ai', [useAi])
  const files = page.locator('.ts-ai-chat input[type=file]')
  await files.setInputFiles({ name: 'sample.pdf', mimeType: 'application/pdf', buffer: pdf })
  await page.getByRole('button', button('下一页')).click()
  await page.getByRole('button', button('放大')).click()
  await expect(page.getByLabel('PDF 页码')).toHaveValue('2')
  await expect(page.locator('.ts-pdf-tools')).toContainText('125%')
  const downloading = page.waitForEvent('download')
  await page.getByText('下载 PDF', { exact: true }).click()
  const download = await downloading
  expect(
    require('node:fs')
      .readFileSync(await download.path())
      .equals(pdf),
  ).toBe(true)
  await page.getByRole('button', button('引用本页文字')).click()
  await expect(page.getByLabel('输入 AI 消息')).toHaveValue(/7761/)
  expect(harness.requests.some((r) => r.url.endsWith('/ai/chat'))).toBe(false)
  harness.assertClean()
})

test('文件按回执显示个人 SFTP 路径，普通回答不提供保存入口，另存使用编辑副本', async ({ page }) => {
  const harness = await open(page, '/ai', [useAi, 'builtin-sftp:upload'], {}, { sftpWrite: true })
  const send = async (text) => {
    await page.getByLabel('输入 AI 消息').fill(text)
    await page.getByRole('button', button('发送')).click()
  }
  const thread = page.locator('.thread')
  await send('只需要说明')
  await expect(thread.locator('.answer')).toContainText('测试回执')
  await expect(thread.getByText(/存入个人 SFTP|另存到 SFTP/)).toHaveCount(0)
  const writes = []
  await page.route(origin + '/api/rule/ai/files', (route) => {
    writes.push(route.request().postDataJSON())
    return route.fulfill({ json: platformResponse(null) })
  })
  await page.route(origin + '/api/rule/ai/chat', (route) =>
    route.fulfill({ json: platformResponse({
      answer: '```file:结果.md\n# 原始结果\n```',
      deliveries: [
        { kind: 'UPLOAD', name: '输入.csv', status: 'SAVED', savedName: '输入.csv', size: 3 },
        { kind: 'GENERATED', name: '结果.md', status: 'SAVED', savedName: '结果-a123.md' },
      ],
      elapsedMs: 100,
    }) }),
  )
  await page.getByLabel('选择本地附件').setInputFiles({
    name: '输入.csv', mimeType: 'text/csv', buffer: Buffer.from('a,1'),
  })
  await send('生成结果文件')
  await expect(thread.getByText('已保存到个人 SFTP · /ai/输入.csv')).toBeVisible()
  await expect(thread.getByText('已保存到个人 SFTP · /ai/结果-a123.md')).toBeVisible()
  await expect(thread.getByRole('button', button('另存到 SFTP'))).toHaveCount(0)
  await expect(thread.getByRole('button', button('下载到本地'))).toHaveCount(0)
  const fileCard = thread.locator('.ts-office-file').filter({ hasText: '结果.md' })
  await fileCard.click({ button: 'right' })
  const fileMenu = page.getByRole('menu', { name: '结果.md' })
  await expect(fileMenu.getByRole('menuitem')).toContainText(['打开文件', '下载副本', '另存到 SFTP', '打开文件位置'])
  const download = page.waitForEvent('download')
  await fileMenu.getByRole('menuitem', { name: '下载副本' }).click()
  expect(require('node:fs').readFileSync(await (await download).path(), 'utf8')).toBe('# 原始结果')
  await fileCard.click()
  const folder = page.locator('.ts-file-workspace')
  await folder.getByRole('button', button('编辑')).click()
  await folder.getByLabel('编辑文件内容').fill('# 编辑结果')
  await expect(folder.getByText('修改仅保留在当前页面')).toBeVisible()
  expect(writes).toEqual([])
  await folder.getByRole('button', button('另存到 SFTP')).click()
  const box = page.locator('.el-message-box')
  await box.locator('input').fill('修改后.md')
  await box.getByRole('button', button('保存')).click()
  await expect(folder.getByText('已保存到个人 SFTP · /ai/修改后.md')).toBeVisible()
  expect(writes).toEqual([{ name: '修改后.md', text: '# 编辑结果' }])
  harness.assertClean()
})

test('Office 只打开已有文件，聊天不生成 Office，文本文件可定位、修改和再次引用', async ({ page }) => {
  const harness = await open(page, '/ai', [useAi])
  await page.route(origin + '/api/rule/ai/office/sessions', route => route.fulfill({ json: platformResponse([]) }))
  await page.route(origin + '/api/rule/ai/chat', (route) =>
    route.fulfill({ json: platformResponse({ answer: '```file:汇总.md\n# 最新结果\n```', elapsedMs: 100 }) }),
  )
  await page.getByRole('button', button('上传文件')).click()
  await page.getByRole('menuitem', { name: 'Office / PDF', exact: true }).click()
  const panel = page.locator('.ts-office-window')
  await expect(panel.getByRole('button', button('打开本地文件'))).toBeVisible()
  await expect(panel.locator('.dialog-resize-handle')).toBeVisible()
  await expect(panel.getByText(/新建空白|AI 生成|生成文档|从 SFTP 打开/)).toHaveCount(0)
  await page.keyboard.press('Escape')
  await page.getByLabel('输入 AI 消息').fill('请生成 Excel、Word 和 PPT')
  await page.getByRole('button', button('发送')).click()
  const thread = page.locator('.thread')
  await expect(thread.getByText('生成 Office 文件')).toHaveCount(0)
  await expect(thread.locator('.ts-office-file')).toContainText('汇总.md')
  expect(harness.requests.filter((r) => r.url.endsWith('/ai/office'))).toHaveLength(0)
  const officeFile = thread.locator('.ts-office-file').filter({ hasText: '汇总.md' })
  await officeFile.click({ button: 'right' })
  await page.getByRole('menu', { name: '汇总.md' }).getByRole('menuitem', { name: '打开文件位置' }).click()
  const folder = page.locator('.ts-file-workspace')
  await expect(folder.locator('.is-current')).toContainText('汇总.md')
  await expect(page.locator('.dialog-fade-enter-active')).toHaveCount(0)
  const grip = folder.getByRole('separator', { name: '拖拽调整弹窗大小' })
  const before = await folder.boundingBox()
  await grip.press('ArrowLeft')
  await grip.press('ArrowUp')
  const resized = await folder.boundingBox()
  expect(resized.width).toBeLessThan(before.width)
  expect(resized.height).toBeLessThan(before.height)
  await folder.locator('.is-current').click()
  await expect(folder.locator('h1')).toHaveText('最新结果')
  expect(await folder.boundingBox()).toEqual(resized)
  await folder.getByRole('button', button('编辑')).click()
  await folder.getByLabel('编辑文件内容').fill('# 修改后的结果')
  expect(await folder.boundingBox()).toEqual(resized)
  await folder.getByRole('button', button('预览')).click()
  await expect(folder.locator('h1')).toHaveText('修改后的结果')
  const downloading = page.waitForEvent('download')
  await folder.getByRole('button', button('下载文件')).click()
  const download = await downloading
  expect(download.suggestedFilename()).toBe('汇总.md')
  expect(require('node:fs').readFileSync(await download.path(), 'utf8')).toBe('# 修改后的结果')
  await folder.getByRole('button', button('引用到对话')).click()
  await expect(page.locator('.tags')).toContainText('汇总.md')
  await page.getByLabel('输入 AI 消息').fill('继续校对')
  const outgoing = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  expect((await outgoing).postDataBuffer().toString()).toContain('# 修改后的结果')
  harness.assertClean()
})

test('上传的 Office 文件可打开并引用编辑副本，发送使用副本而非原件', async ({ page }) => {
  const harness = await open(page, '/ai', [useAi])
  await page.route('**/api/rule/ai/office/import', (r) => {
    expect(r.request().postDataBuffer().toString()).toContain('original-file')
    return r.fulfill({ json: platformResponse({ id: 'unit', title: '已上传', format: 'docx', fileKey: 'office-test-key' }) })
  })
  await page.route('**/api/rule/ai/office/unit/viewer**', (r) =>
    r.fulfill({ contentType: 'text/html', body: '<p>文档副本</p>' }),
  )
  await page.route('**/api/rule/ai/office/unit/export', (r) =>
    r.fulfill({ contentType: 'application/octet-stream', body: Buffer.from('modified-file') }),
  )
  await page.getByLabel('选择本地附件').setInputFiles({
    name: '已上传.docx',
    mimeType: 'application/octet-stream',
    buffer: Buffer.from('original-file'),
  })
  await page.getByRole('button', button('预览 已上传.docx')).click()
  await expect(page.frameLocator('iframe[title="Univer Office 编辑器"]').locator('p')).toHaveText('文档副本')
  await page.getByRole('button', button('重命名')).click()
  await page.locator('.el-message-box__input input').fill('修订结果')
  await page.getByRole('button', button('保存名称')).click()
  await page.getByRole('button', button('引用编辑副本')).click()
  await expect(page.locator('.tags')).toContainText('修订结果.docx')
  await page.getByLabel('输入 AI 消息').fill('核对修订版')
  const request = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await page.getByRole('button', button('发送')).click()
  const submitted = (await request).postDataBuffer().toString()
  expect(submitted).toContain('modified-file')
  expect(submitted).not.toContain('original-file')
  harness.assertClean()
})

test('复制链接后跨会话引用须确认，取消不发请求，提交只附来源 ID', async ({ page }) => {
  await page.setViewportSize({ width: 1680, height: 940 })
  const click = (name) => page.getByRole('button', button(name)).click()
  const harness = await open(page, '/ai', [useAi], {}, { historyEnabled: true }, async () => {
    await page.route('**/api/rule/ai/history', (r) => r.fulfill({ json: platformResponse([]) }))
  })
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('来源会话')
  await click('发送')
  await expect(page.locator('.answer')).toHaveText('测试回执')
  await click('搜索历史会话')
  const sourceRow = page.locator('dialog.ts-ai-options[open] .ts-result').filter({ hasText: '来源会话' }).first()
  await sourceRow.click({ button: 'right' })
  await page.getByRole('menu', { name: '来源会话' }).getByRole('menuitem', { name: '复制会话链接' }).click()
  const link = await page.getByLabel('会话链接').inputValue()
  expect(link).toMatch(/#\/ai\?conversation=[a-f0-9]{32}$/)
  await click('关闭窗口')
  await click('新建会话')
  await input.fill('参考 ' + link)
  await expect(page.locator('.tags')).toContainText('来源会话')
  await click('发送')
  await click('取消')
  expect(harness.requests.filter((r) => r.url.endsWith('/ai/chat'))).toHaveLength(1)
  await click('发送')
  const request = page.waitForRequest((r) => r.url().endsWith('/ai/chat'))
  await click('引用并发送')
  const submitted = (await request).postDataBuffer().toString()
  expect(submitted).toContain('name="conversationRef"\r\n\r\n' + link.split('=').at(-1))
  expect(submitted).not.toContain('测试回执')
  harness.assertClean()
})

test('会话可以归档、查找、恢复和导出，删除需要在二次弹窗确认', async ({ page }) => {
  await page.setViewportSize({ width: 1680, height: 940 })
  const harness = await open(page, '/ai', [useAi])
  const input = page.getByLabel('输入 AI 消息')
  const click = (name) => page.getByRole('button', button(name)).click()
  await input.fill('检查供应商')
  await click('发送')
  await expect(page.locator('.answer')).toContainText('测试回执')
  const currentRow = page.locator('.ts-history-row').filter({ hasText: '检查供应商' }).first()
  await currentRow.click({ button: 'right' })
  const downloading = page.waitForEvent('download')
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '导出为 Markdown' }).click()
  const download = await downloading
  expect(download.suggestedFilename()).toBe('检查供应商.md')
  const text = require('node:fs').readFileSync(await download.path(), 'utf8')
  expect(text).toContain('检查供应商')
  expect(text).toContain('测试回执')
  await currentRow.click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '归档会话' }).click()
  const sidebar = page.locator('.ts-history nav')
  await expect(sidebar).not.toContainText('检查供应商')
  await click('归档聊天')
  const popup = page.locator('dialog.ts-ai-options[open]').first()
  await popup.getByRole('searchbox').fill('测试回执')
  await popup.locator('.ts-result strong').click()
  await expect(page.locator('.answer')).toContainText('测试回执')
  await expect(input).toHaveCount(0)
  await click('归档聊天')
  const archivePopup = page.locator('dialog.ts-ai-options[open]').first()
  await archivePopup.locator('.ts-result').filter({ hasText: '检查供应商' }).click({ button: 'right' })
  await page.getByRole('menu', { name: '检查供应商' }).getByRole('menuitem', { name: '恢复会话' }).click()
  await expect(sidebar).toContainText('检查供应商')
  await archivePopup.getByRole('button', { name: '关闭窗口' }).click()
  await page.locator('.ts-history-row').filter({ hasText: '检查供应商' }).first().click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '删除会话' }).click()
  const confirm = page.getByRole('dialog', button('确认删除会话'))
  await expect(confirm).toContainText('删除后无法恢复')
  await confirm.getByText('取消').click()
  await expect(sidebar).toContainText('检查供应商')
  await page.locator('.ts-history-row').filter({ hasText: '检查供应商' }).first().click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '删除会话' }).click()
  await confirm.getByText('确认删除', { exact: true }).click()
  await expect(sidebar).not.toContainText('检查供应商')
  await expect(page.locator('.answer')).toHaveCount(0)
  await expect(input).toBeVisible()
  harness.assertClean()
})

test('侧栏和搜索打开旧会话只切换选中项，发起追问时才置顶', async ({ page }) => {
  await page.setViewportSize({ width: 1680, height: 940 })
  const harness = await open(page, '/ai', [useAi])
  const input = page.getByLabel('输入 AI 消息')
  const history = page.getByRole('navigation', button('最近的会话'))
  const titles = history.locator('button span')
  const send = page.getByRole('button', button('发送'))
  const order = ['分析名单', '分析模型', '分析规则']
  for (const [index, title] of order.toReversed().entries()) {
    if (index) await page.getByRole('button', button('新建会话')).click()
    await input.fill(title)
    await send.click()
    await expect(page.locator('.answer')).toHaveText('测试回执')
  }
  await expect(titles).toHaveText(order)
  await history.getByText('分析规则').click()
  await expect(history.locator('[aria-current]')).toHaveText('分析规则')
  await expect(titles).toHaveText(order)
  await input.fill('继续核对')
  await page.getByRole('button', button('搜索历史会话')).click()
  const popup = page.locator('dialog.ts-ai-options')
  await popup.getByRole('searchbox').fill('分析')
  await expect(popup.locator('.ts-result strong')).toHaveText(order)
  await popup.getByText('分析模型', { exact: true }).click()
  await expect(history.locator('[aria-current]')).toHaveText('分析模型')
  await expect(titles).toHaveText(order)
  await history.getByText('分析规则').click()
  await expect(input).toHaveValue('继续核对')
  await expect(titles).toHaveText(order)
  expect(harness.requests.filter((r) => r.url.endsWith('/ai/chat'))).toHaveLength(3)
  await send.click()
  await expect(page.locator('.answer')).toHaveCount(2)
  await expect(titles).toHaveText(['分析规则', '分析名单', '分析模型'])
  await history.getByText('分析模型').click()
  await expect(titles).toHaveText(['分析规则', '分析名单', '分析模型'])
  harness.assertClean()
})

test('工作台会话历史支持搜索回答、切换草稿、恢复历史，设置页切换尺寸稳定，命令弹出在编辑框上方', async ({
  page,
}) => {
  if (liveStatic) await page.context().grantPermissions(['clipboard-write'], { origin })
  await page.setViewportSize({ width: 1800, height: 1060 })
  await page.route('**/api/rule/ai/history', (r) => r.fulfill({ json: platformResponse([]) }))
  const harness = await open(page, '/ai', [useAi, 'rule:view'])
  const box = page.locator('.ts-composer-box')
  const scenes = page.locator('.ts-scenes-grid')
  await expect(scenes).toBeVisible()
  const header = page.locator('.ts-workbench .ts-chat-head')
  const sidebar = page.locator('.ts-history')
  const top = await header.boundingBox()
  const left = await sidebar.boundingBox()
  const workbench = await page.locator('.ts-workbench').boundingBox()
  expect(top.x).toBe(left.x)
  expect(left.y).toBe(top.y + top.height)
  expect(Math.abs(workbench.width - top.width)).toBeLessThanOrEqual(2)
  await expect(sidebar.getByRole('button', button('新建会话'))).toBeVisible()
  await expect(sidebar.getByRole('button', { name: /助手配置|助手设置/ })).toHaveCount(0)
  await expect(header.getByRole('button', button('助手设置'))).toBeVisible()
  await expect(header.getByRole('button', button('搜索历史会话'))).toBeVisible()
  const a = await scenes.boundingBox(),
    b = await box.boundingBox()
  expect(Math.abs(a.x - b.x)).toBeLessThan(1)
  expect(Math.abs(a.width - b.width)).toBeLessThan(1)
  expect(a.width).toBeGreaterThan(1200)
  expect(await scenes.evaluate((element) => getComputedStyle(element).gridTemplateColumns.split(' ').length)).toBe(4)
  const priority = page.locator('.ts-scene-priority')
  await expect(priority).toContainText('全部优先级')
  await expect(priority).not.toContainText('请选择')
  await priority.click()
  const priorityPopper = priority.locator('.el-popper')
  await expect(priorityPopper).toBeVisible()
  const priorityBox = await priority.boundingBox()
  const priorityPopperBox = await priorityPopper.boundingBox()
  expect(priorityPopperBox.y).toBeGreaterThanOrEqual(priorityBox.y + priorityBox.height)
  expect(Math.abs(priorityPopperBox.x + priorityPopperBox.width - (priorityBox.x + priorityBox.width))).toBeLessThanOrEqual(1)
  await page.keyboard.press('Escape')
  await expect(page.locator('.ts-tip')).toHaveCount(0)
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('规则检查示例')
  await page.getByRole('button', button('发送')).click()
  await expect(page.locator('.answer')).toContainText('测试回执')
  const outline = page.locator('.ts-conversation-outline')
  await expect(outline).toBeVisible()
  expect(await outline.evaluate((element) => getComputedStyle(element).position)).toBe('absolute')
  await expect(outline.locator('.ts-conversation-anchor')).toHaveCount(1)
  const anchor = outline.locator('.ts-conversation-anchor').first()
  await expect(anchor).not.toHaveAttribute('title')
  await anchor.hover()
  const anchorTooltip = page.locator('.ts-outline-tooltip')
  await expect(anchorTooltip).toContainText('规则检查示例')
  await anchorTooltip.getByRole('button', { name: '复制问题' }).click()
  await expect(page.locator('.el-message')).toContainText('问题已复制')
  const resizeHandle = page.getByRole('separator', { name: '调整输入框高度' })
  const editBefore = await input.boundingBox()
  const handleBefore = await resizeHandle.boundingBox()
  await page.mouse.move(handleBefore.x + handleBefore.width / 2, handleBefore.y + 5)
  await page.mouse.down()
  await page.mouse.move(handleBefore.x + handleBefore.width / 2, handleBefore.y - 72)
  await page.mouse.up()
  const editAfter = await input.boundingBox()
  expect(editAfter.height).toBeGreaterThan(editBefore.height + 32)
  const expandedHandle = await resizeHandle.boundingBox()
  await page.mouse.move(expandedHandle.x + expandedHandle.width / 2, expandedHandle.y + expandedHandle.height / 2)
  await page.mouse.down()
  await page.mouse.move(expandedHandle.x + expandedHandle.width / 2, expandedHandle.y + expandedHandle.height / 2 + 72)
  await page.mouse.up()
  const editShrunk = await input.boundingBox()
  expect(editShrunk.height).toBeLessThan(editAfter.height - 32)
  await resizeHandle.dblclick()
  await page.getByRole('button', button('新建会话')).click()
  await expect(page.locator('.ts-history')).toContainText('规则检查示例')
  await input.fill('第二个会话草稿')
  const popup = page.locator('dialog.ts-ai-options')
  await page.getByRole('button', button('助手设置')).click()
  await expect(popup).toBeVisible()
  const before = await popup.boundingBox()
  for (const label of ['对话模型', 'Skills', 'MCP', '展示偏好']) {
    await popup.getByRole('button', button(label)).click()
    expect(await popup.boundingBox()).toEqual(before)
  }
  await popup.getByRole('switch', { name: '显示分析依据' }).uncheck()
  await popup.getByRole('button', button('保存设置')).click()
  await page.getByRole('button', button('搜索历史会话')).click()
  await popup.getByRole('searchbox').fill('测试回执')
  await expect(popup.locator('.ts-result')).toHaveCount(1)
  await popup.locator('.ts-result button').first().click()
  await expect(page.locator('.answer')).toContainText('测试回执')
  await expect(page.getByText('分析依据', { exact: true })).toHaveCount(0)
  await page.locator('.ts-history nav').getByText('第二个会话草稿').click()
  await expect(input).toHaveValue('第二个会话草稿')
  const checkCommandPosition = async () => {
    const list = page.getByRole('listbox', { name: '快捷命令' })
    await expect(list).toBeVisible()
    const panel = await list.boundingBox(),
      editor = await box.boundingBox()
    expect(panel.y + panel.height).toBeLessThanOrEqual(editor.y)
  }
  // 快捷命令通过输入斜杠打开。在空白会话验证取消，再切回已有草稿检查内容。
  await page.getByRole('button', button('新建会话')).click()
  await expect(input).toHaveValue('')
  await input.press('/')
  await checkCommandPosition()
  const commands = page.getByRole('listbox', { name: '快捷命令' })
  await input.press('ArrowDown')
  await expect(commands.getByRole('option').nth(1)).toHaveAttribute('aria-selected', 'true')
  await input.press('Escape')
  await expect(commands).toBeHidden()
  await expect(input).toHaveValue('')
  await page.locator('.ts-history nav').getByText('第二个会话草稿').click()
  await expect(input).toHaveValue('第二个会话草稿')
  await input.fill('/pl')
  await checkCommandPosition()
  await input.press('Tab')
  await expect(input).toHaveValue('/plan')
  harness.assertClean()
})

for (const navigationLayout of ['LEFT', 'TOP']) {
  test(`助手标题栏与主栏等高，调窄及出现会话操作后仍保持一行 · ${navigationLayout}`, async ({ page }) => {
    await page.setViewportSize({ width: 1680, height: 940 })
    const harness = await open(page, '/rule', [useAi, 'rule:view'], { navigationLayout })
    await page.getByRole('button', button('AI 助手')).click()
    const main = page.locator(navigationLayout === 'TOP' ? '.layout-primary-topbar' : '.layout-topbar')
    const header = page.locator('.ts-ai-side .ts-chat-head')
    const splitter = page.getByRole('separator', { name: '调整助手宽度' })
    const checkHeight = async () => {
      const left = await main.boundingBox()
      const right = await header.boundingBox()
      expect(right.y).toBe(left.y)
      expect(right.height).toBe(left.height)
      const items = await header
        .locator('.title, button')
        .evaluateAll((nodes) => nodes.map((node) => node.getBoundingClientRect().toJSON()))
      for (const item of items) {
        expect(item.x).toBeGreaterThanOrEqual(right.x)
        expect(item.right).toBeLessThanOrEqual(right.x + right.width)
        expect(Math.abs(item.y + item.height / 2 - left.y - left.height / 2)).toBeLessThan(1)
      }
    }
    await expect(header).toBeVisible()
    await checkHeight()
    await page.getByLabel('输入 AI 消息').fill('解释当前页面')
    await page.getByRole('button', button('发送')).click()
    await expect(page.locator('.answer')).toContainText('测试回执')
    await checkHeight()
    for (let i = 0; i < 6; i++) await splitter.press('ArrowRight')
    await expect(splitter).toHaveAttribute('aria-valuenow', '320')
    await checkHeight()
    await header.getByRole('button', button('推荐问题')).click()
    await expect(header.getByRole('button', button('返回对话'))).toBeVisible()
    await header.getByRole('button', button('新建会话')).click()
    await checkHeight()
    harness.assertClean()
  })
}

test('业务页与助手并排并可调整宽度，子页及激活页签跟随当前规则', async ({ page }) => {
  await page.setViewportSize({ width: 1680, height: 980 })
  const harness = await open(page, '/rule', [useAi, 'rule:view', 'project:view'])
  const main = page.locator('.layout-main'),
    side = page.locator('.ts-ai-side')
  const bounds = await main.boundingBox()
  await page.getByRole('button', button('AI 助手')).click()
  const handle = await page.locator('.ts-splitter').boundingBox()
  await page.mouse.move(handle.x + 4, handle.y + 80)
  await page.mouse.down()
  await page.mouse.move(handle.x - 96, handle.y + 80, { steps: 7 })
  await page.mouse.up()
  const content = await main.boundingBox(),
    drawer = await side.boundingBox()
  expect(drawer.width).toBeGreaterThan(540)
  expect(content.x + content.width).toBeLessThanOrEqual(drawer.x + 1)
  expect(content.width + drawer.width).toBeCloseTo(bounds.width, 0)
  await page.locator('.layout-main a[data-action="detail"]').first().click()
  await expect(side.locator('.ts-suggestion-detail')).toContainText('年龄判断规则')
  await expect(side.locator('.ts-suggestion-detail')).toContainText('生命周期')
  const next = page.locator('.layout-main [role=tab]').nth(1)
  const name = (await next.innerText()).trim()
  await next.click()
  await expect(side.locator('.ts-suggestion-detail')).toContainText(name)
  await side.getByRole('button', button('关闭助手')).click()
  await expect(main).toHaveCSS('width', bounds.width + 'px')
  harness.assertClean()
})

test('框选只引用完整覆盖的可见 DOM 元素，反向拖动、敏感项、取消以及点击拦截', async ({ page }) => {
  const harness = await open(page, '/rule', [useAi, 'rule:view', 'project:view'])
  await page.getByRole('button', button('AI 助手')).click()
  await page.locator('.layout-main').evaluate((root) => {
    const fixture = document.createElement('section')
    fixture.style.cssText = 'position:fixed;top:350px;left:250px;width:480px;height:155px;z-index:50'
    fixture.innerHTML =
      '<div style="position:absolute;top:20px;left:20px;width:68px;height:40px">自定义甲</div>' +
      '<span style="position:absolute;top:20px;left:110px;width:80px;height:40px">自定义乙</span>' +
      '<button style="position:absolute;top:20px;left:200px;width:72px;height:40px">提交订单</button>' +
      '<div style="position:absolute;top:20px;left:280px;width:100px;height:40px">部分覆盖</div>' +
      '<span data-sensitive style="position:absolute;top:70px;left:25px">不应采集</span>'
    fixture.addEventListener('click', () => {
      fixture.dataset.triggered = 'yes'
    })
    fixture.id = 'ai-area-check'
    root.append(fixture)
  })
  const pick = page.getByRole('button', button('点选元素'))
  const chips = page.locator('.ts-selected')
  await pick.click()
  await page.locator('.ts-ai-hint').waitFor()
  await page.mouse.move(560, 460)
  await page.mouse.down()
  // 开启点选后原按钮可能延迟失焦，不能中断已经开始的拖动。
  await pick.dispatchEvent('blur', { bubbles: false })
  await page.mouse.move(255, 355, { steps: 8 })
  await expect(page.locator('.ts-pick-marks i')).toHaveCount(3)
  await page.mouse.up()
  await expect(chips).toHaveCount(3)
  await expect(chips.nth(0)).toContainText('自定义甲')
  await expect(chips.nth(1)).toContainText('自定义乙')
  await expect(chips.nth(2)).toContainText('提交订单')
  await expect(page.locator('#ai-area-check')).not.toHaveAttribute('data-triggered', 'yes')
  await pick.click()
  await page.locator('.ts-ai-hint').waitFor()
  await page.mouse.move(255, 355)
  await page.mouse.down()
  await page.mouse.move(660, 470, { steps: 8 })
  await page.keyboard.press('Escape')
  await page.mouse.up()
  await expect(chips).toHaveCount(3)
  await expect(page.locator('.ts-pick-marks')).toHaveCount(0)
  await expect(page.locator('#ai-area-check')).not.toHaveAttribute('data-triggered', 'yes')
  await pick.click()
  await page.locator('.ts-ai-hint').waitFor()
  await page.mouse.move(455, 380)
  await page.mouse.down()
  await page.mouse.move(485, 395, { steps: 4 })
  await page.keyboard.press('Escape')
  await page.mouse.up()
  await expect(page.locator('#ai-area-check')).not.toHaveAttribute('data-triggered', 'yes')
  await expect(chips).toHaveCount(3)
  await page.locator('.ts-ref-count').click()
  await expect(chips).toHaveCount(0)
  await pick.click()
  await page.getByText('自定义甲', { exact: true }).click()
  await expect(chips).toHaveCount(1)
  await expect(chips).toContainText('自定义甲')
  harness.assertClean()
})

test('审批入口只保留会话授权，完全访问自动查询并复核一次，只读和历史不会执行变更', async ({ page }) => {
  const book = require('../../../rule-engine-server/src/main/resources/ai/engine.json')
  const tools = book.tools.filter((t) => ['approval_diff', 'prepare_review'].includes(t.name))
  const calls = [], decisions = [], prompts = [], policies = []
  let reads = 0
  const answer = (tool, args) =>
    '核对第 23 号审批单。\n```tianshu-action\n' + JSON.stringify({ tool, arguments: args }) + '\n```'
  const args = { id: '23', decision: 'APPROVE', comment: '已核对依赖和字段' }
  const harness = await open(page, '/ai', [useAi, 'approval:view', 'approval:approve'], {},
    { extensionsEnabled: true }, async () => {
      const respond = (r, data) => r.fulfill({ json: platformResponse(data) })
      await page.route('**/api/rule/ai/extensions', (r) =>
        respond(r, { entries: [], builtins: book.skills, models: [] }))
      await page.route('**/api/rule/ai/mcp', (r) => {
        const { id, method, params } = r.request().postDataJSON()
        if (!id) return r.fulfill({ status: 202 })
        let result
        if (method === 'initialize') result = { protocolVersion: '2025-11-25', capabilities: { tools: {} } }
        else if (method === 'tools/list') result = {
          tools: tools.map((t) => ({
            name: t.name, description: t.description, annotations: { readOnlyHint: true },
            _meta: { 'tianshu/mode': t.mode }, inputSchema: { examples: [t.example] },
          })),
        }
        else {
          calls.push(params.name)
          result = { structuredContent: params.name === 'approval_diff'
            ? { id: '23', status: 'PENDING', summary: '变更说明' }
            : { operation: params.name, mode: 'review', arguments: params.arguments, executed: false } }
        }
        return r.fulfill({ json: { jsonrpc: '2.0', id, result } })
      })
      await page.route('**/api/rule/ai/chat', (r) => {
        prompts.push(r.request().postDataBuffer().toString())
        const reply = [
          answer('prepare_review', args), answer('approval_diff', { id: '23' }),
          answer('prepare_review', args), '已取得审批通过回执。',
        ][prompts.length - 1]
        return respond(r, { answer: reply, skill: 'review', finish: 'completed', elapsedMs: 10 })
      })
      await page.route('**/api/rule/ai/review/**', (r) => {
        const path = new URL(r.request().url()).pathname
        if (path.endsWith('/23')) {
          reads++
          return respond(r, { id: '23', stamp: 'bound', applicant: 'other', type: 'VARIABLE' })
        }
        if (path.endsWith('/decide')) {
          decisions.push(r.request().postDataJSON())
          return respond(r, { id: '23', state: 'APPROVED' })
        }
        policies.push(path)
        return respond(r, null)
      })
    })
  const click = (name) => page.getByRole('button', button(name)).click()
  await click('助手设置')
  const tabs = page.getByRole('navigation', button('助手设置分类')).getByRole('button')
  await expect(tabs).toHaveText(['展示偏好', '对话模型', 'Skills', 'MCP', '插件管理'])
  await page.getByRole('dialog', button('助手配置')).getByText('取消', { exact: true }).click()
  await click('授权模式')
  await page.getByRole('menuitem', { name: /^只读/ }).click()
  await page.getByLabel('输入 AI 消息').fill('查询审批单 23')
  await click('发送')
  await expect(page.locator('.thread')).toContainText('核对第 23 号审批单')
  await expect(page.locator('.ts-engine-action')).toHaveCount(0)
  expect(calls).toEqual([])
  await click('授权模式')
  await page.getByRole('menuitem', { name: /^完全访问/ }).click()
  await page.getByLabel('输入 AI 消息').fill('核对审批单 23 并批准')
  await click('发送')
  await expect(page.locator('.thread')).toContainText('已取得审批通过回执。')
  await expect(page.locator('.ea-result').last()).toContainText('APPROVED')
  expect(prompts[0]).toContain('read-only')
  expect(prompts.slice(1).every((body) => body.includes('danger-full-access'))).toBe(true)
  expect(prompts[2]).toContain('变更说明')
  expect(prompts[3]).toContain('APPROVED')
  expect(calls).toEqual(['approval_diff', 'prepare_review'])
  expect(reads).toBe(2)
  await click('新建会话')
  await page.locator('.ts-history nav').getByText('查询审批单 23', { exact: true }).click()
  await expect(page.locator('.ea-result').last()).toContainText('APPROVED')
  expect(decisions).toEqual([{ ...args, stamp: 'bound' }])
  expect(policies).toEqual([])
  harness.assertClean()
})
