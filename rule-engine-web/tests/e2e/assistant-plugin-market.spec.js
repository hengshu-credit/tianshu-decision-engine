const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
const useAi = 'account:ai-use'

test('插件管理接入 dsh-market 目录并展示安装卡片', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false })
  apiData.set('GET /api/rule/ai/plugins', { entries: [] })
  await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/plugins/market**', route => route.fulfill({ status: 404, body: '资源不存在' }))
  await page.route('https://dshmarket.com/index.json', route => route.fulfill({
    json: {
      format: 1,
      metadata: { categories: { ui: { title: { zh: 'UI 增强' } } } },
      plugins: [{
        name: 'dsh-sample', title: '示例插件', description: { zh: '用于测试市场目录展示' },
        homepage: 'https://example.com/dsh-sample', metadata: { category: 'ui' },
        versions: [{ version: '1.2.3', source: { type: 'npm' }, engines: { dsh: '>=0.3.0' } }],
      }],
    },
  }))
  await page.goto(origin + '/#/ai')
  await page.getByRole('button', { name: '助手设置' }).click()
  const dialog = page.getByRole('dialog', { name: '助手配置' })
  await dialog.getByRole('button', { name: '插件管理' }).click()
  await expect(dialog).toContainText('dsh-market 插件市场')
  await expect(dialog).toContainText('示例插件')
  await expect(dialog).toContainText('UI 增强')
  await expect(dialog).toContainText('兼容 DSH >=0.3.0')
  await expect(dialog).toContainText('安装')
})
