const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
const useAi = 'account:ai-use'

test('右侧工作区查看会话文件并切换项目内容和变更对比', async ({ page }) => {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false })
  apiData.set('POST /api/rule/ai/chat', {
    answer: '已生成文件\n```file:结果.md\n# 变更结果\n```',
    finish: 'completed',
    elapsedMs: 10,
    deliveries: [{ kind: 'GENERATED', name: '结果.md', status: 'READ_ONLY', size: 8 }],
  })
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.goto(origin + '/#/ai')
  await page.getByLabel('输入 AI 消息').fill('生成一份结果文件')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  await expect(page.locator('.answer')).toContainText('已生成文件')

  await page.getByRole('button', { name: '右侧工作区' }).click()
  const sidebar = page.locator('.ts-ai-right-sidebar')
  await expect(sidebar).toBeVisible()
  await expect(sidebar.getByRole('tab', { name: '会话文件' })).toHaveAttribute('aria-selected', 'true')
  await expect(sidebar).toContainText('结果.md')
  await sidebar.getByRole('button', { name: '引用' }).click()
  await expect(page.locator('.ts-compose-file-tag')).toContainText('结果.md')

  await sidebar.getByRole('tab', { name: '项目内容' }).click()
  await expect(sidebar).toContainText('当前账户没有项目文件读取权限')
  await sidebar.getByRole('tab', { name: '变更对比' }).click()
  await expect(sidebar).toContainText('执行需要确认的引擎变更后')
  harness.assertClean()
})
