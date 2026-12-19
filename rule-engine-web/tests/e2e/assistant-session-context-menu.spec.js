const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

test('工作台会话右键打开操作菜单并归档', async ({ page }) => {
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: ['account:ai-use'] }],
    ['/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG],
    ['POST /api/rule/console/activity', true],
    ['/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false, sftpExternalRead: false }],
    ['POST /api/rule/ai/chat', { answer: '已收到右键菜单测试', finish: 'completed', elapsedMs: 10 }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.route(origin + '/api/rule/ai/stop/*', (route) => route.fulfill({ json: platformResponse(null) }))
  await page.goto(origin + '/#/ai')
  await page.getByLabel('输入 AI 消息').fill('右键菜单测试')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  await expect(page.locator('.answer')).toContainText('已收到右键菜单测试')
  const row = page.locator('.ts-history-row').filter({ hasText: '右键菜单测试' }).first()
  await row.locator('button').first().click({ button: 'right' })
  const menu = page.getByRole('menu', { name: '会话操作' })
  await expect(menu).toBeVisible()
  await expect(menu.getByRole('menuitem')).toContainText(['打开会话', '置顶会话', '重命名会话', '分叉会话', '导出为 Markdown', '归档会话', '删除会话'])
  await menu.getByRole('menuitem', { name: '置顶会话' }).click()
  await expect(row.locator('.ts-pinned-icon')).toHaveCount(1)
  await row.locator('button').first().click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '重命名会话' }).click()
  const rename = page.getByRole('dialog', { name: '重命名会话' })
  await rename.locator('input').fill('右键菜单重命名')
  await rename.getByRole('button', { name: '保存' }).click()
  await expect(page.locator('.ts-history-row')).toContainText('右键菜单重命名')
  await page.locator('.ts-history-row').filter({ hasText: '右键菜单重命名' }).locator('button').first().click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '分叉会话' }).click()
  await expect(page.locator('.ts-history-row').filter({ hasText: '右键菜单重命名（分叉）' })).toHaveCount(1)
  const forked = page.locator('.ts-history-row').filter({ hasText: '右键菜单重命名（分叉）' }).first()
  await forked.locator('button').first().click({ button: 'right' })
  await page.getByRole('menu', { name: '会话操作' }).getByRole('menuitem', { name: '归档会话' }).click()
  await expect(forked).toHaveCount(0)
  harness.assertClean()
})
