const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { platformResponse } = require('./support/platformResponse.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'

test('输入框的 @ 路径可直接引用个人、项目和外部 SFTP 文件', async ({ page }) => {
  const payloads = []
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', {
      userId: 7,
      username: 'reader',
      permissionVersion: 1,
      permissions: ['account:ai-use', 'builtin-sftp:download', 'sftp:view', 'sftp:download'],
      defaultPermissions: ['account:ai-use', 'builtin-sftp:download', 'sftp:view', 'sftp:download'],
    }],
    ['/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG],
    ['POST /api/rule/console/activity', true],
    ['/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: true, sftpExternalRead: true }],
    ['POST /api/rule/ai/chat', ({ request }) => {
      payloads.push(JSON.parse(request.postData().match(/name="payload"\r\n\r\n([^\r]+)/)[1]))
      return { answer: '已收到路径引用', finish: 'completed', elapsedMs: 10 }
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.goto(origin + '/#/ai')
  const input = page.getByLabel('输入 AI 消息')
  await input.fill('@')
  await expect(page.getByRole('listbox', { name: '文件引用' })).toContainText('个人 SFTP')
  await page.getByRole('option', { name: /@\/ai\// }).click()
  await expect(input).toHaveValue('@/ai/')
  await input.fill('核对 @/ai/personal.tsv @/project/12/project.tsv @/sftp/42/external.tsv')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  await expect(page.locator('.answer')).toContainText('已收到路径引用')
  expect(payloads[0].sftp).toEqual([
    { source: 'ENGINE', projectId: null, path: 'ai/personal.tsv' },
    { source: 'ENGINE', projectId: 12, path: 'project.tsv' },
    { source: '42', projectId: null, path: 'external.tsv' },
  ])
  harness.assertClean()
})
