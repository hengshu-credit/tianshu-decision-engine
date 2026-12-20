const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const liveStatic = Boolean(process.env.E2E_DEV_BASE_URL)
const useAi = 'account:ai-use'

async function open(page) {
  const apiData = createDetailApiData()
  apiData.set('/api/auth/console/config', { loginEnabled: true })
  apiData.set('/api/auth/console/me', { userId: 7, username: 'reader', permissionVersion: 1, permissions: [useAi] })
  apiData.set('/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG)
  apiData.set('POST /api/rule/console/activity', true)
  apiData.set('/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: false })
  apiData.set('POST /api/rule/ai/chat', { answer: '已读取剪贴板附件', finish: 'completed', elapsedMs: 10 })
  const harness = await installDistRoutes(page, { origin, liveStatic, apiData })
  await page.goto(origin + '/#/ai')
  return harness
}

test('会话输入支持粘贴截图和文档并沿用附件提交链路', async ({ page }) => {
  const harness = await open(page)
  const input = page.getByLabel('输入 AI 消息')
  const prevented = await input.evaluate((element) => {
    const bytes = Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/pZsAAAAASUVORK5CYII='), (char) => char.charCodeAt(0))
    const image = new File([bytes], '', { type: 'image/png' })
    const document = new File(['剪贴板文档'], '剪贴文档.md', { type: 'text/markdown' })
    const transfer = new DataTransfer()
    transfer.items.add(image)
    transfer.items.add(document)
    const event = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: transfer })
    element.dispatchEvent(event)
    return event.defaultPrevented
  })

  expect(prevented).toBe(true)
  await expect(page.locator('.ts-compose-file-tag')).toHaveCount(2)
  await expect(page.locator('.ts-compose-file-tag')).toContainText(['粘贴图片.png', '剪贴文档.md'])
  await expect(page.locator('.ts-compose-file-preview')).toHaveCount(1)
  await expect(page.locator('.ts-compose-file-preview')).toHaveJSProperty('naturalWidth', 1)

  await input.fill('请分析剪贴板内容')
  const request = page.waitForRequest((current) => current.url().endsWith('/api/rule/ai/chat'))
  await page.getByRole('button', { name: '发送', exact: true }).click()
  const body = (await request).postDataBuffer().toString('utf8')
  expect(body).toContain('粘贴图片.png')
  expect(body).toContain('剪贴文档.md')
  await expect(page.locator('.answer')).toContainText('已读取剪贴板附件')
  harness.assertClean()
})

test('同名剪贴板附件可以重复添加并分别提交', async ({ page }) => {
  const harness = await open(page)
  const input = page.getByLabel('输入 AI 消息')
  await input.evaluate((element) => {
    const bytes = Uint8Array.from(atob('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/pZsAAAAASUVORK5CYII='), (char) => char.charCodeAt(0))
    const first = new File([bytes], '截图.png', { type: 'image/png' })
    const second = new File([bytes, Uint8Array.of(1)], '截图.png', { type: 'image/png' })
    const transfer = new DataTransfer()
    transfer.items.add(first)
    transfer.items.add(second)
    element.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: transfer }))
  })

  await expect(page.locator('.ts-compose-file-tag')).toHaveCount(2)
  await expect(page.locator('.ts-compose-file-tag')).toContainText(['截图.png', '截图-2.png'])

  await input.fill('请分别分析两张截图')
  const request = page.waitForRequest((current) => current.url().endsWith('/api/rule/ai/chat'))
  await page.getByRole('button', { name: '发送', exact: true }).click()
  const body = (await request).postDataBuffer().toString('utf8')
  expect(body).toContain('截图.png')
  expect(body).toContain('截图-2.png')
  harness.assertClean()
})
