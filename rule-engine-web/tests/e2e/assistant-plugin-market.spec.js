const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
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
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.route(origin + '/api/rule/ai/plugins/market**', route => route.fulfill({
    json: platformResponse({
      source: 'https://dshmarket.com/index.json',
      updated: '2026-12-20',
      total: 1,
      categories: [{ id: 'ui', label: 'UI 增强' }],
      plugins: [{
        name: 'dsh-sample',
        title: '示例插件',
        description: '用于测试市场目录展示',
        homepage: 'https://example.com/dsh-sample',
        category: 'ui',
        categoryLabel: 'UI 增强',
        version: '1.2.3',
        installSpec: 'dsh-sample',
        dshEngine: '>=0.3.0',
      }],
    }),
  }))
  await page.goto(origin + '/#/ai')
  await page.getByRole('button', { name: '助手设置' }).click()
  const dialog = page.getByRole('dialog', { name: '助手配置' })
  await dialog.getByRole('button', { name: '插件管理' }).click()
  await expect(dialog.getByRole('button', { name: 'dsh-market' })).toBeVisible()
  await dialog.getByRole('button', { name: 'dsh-market' }).click()
  await expect(dialog).toContainText('示例插件')
  await expect(dialog).toContainText('兼容 DSH >=0.3.0')
  await expect(dialog).toContainText('安装')
  harness.assertClean()
})
