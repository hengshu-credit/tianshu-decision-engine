const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { DEFAULT_THEME_CONFIG } = require('../../src/theme/themeConfig.js')

const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
const button = (root, name) => root.getByRole('button', { name, exact: true })
const chooseFileSource = async (page, name) => {
  await button(page, '上传文件').click()
  await page.getByRole('menuitem', { name, exact: true }).click()
}
const file = (name) => ({ name, size: 28, directory: false })
const folder = { name: '子目录', directory: true }

async function open(page, { builtin = false, external = false, projectOnly = false } = {}) {
  const permissions = ['account:ai-use']
  if (builtin) permissions.push('builtin-sftp:download', 'builtin-sftp:upload')
  if (external) permissions.push('sftp:view', 'sftp:download')
  const user = { userId: 7, username: 'reader', permissionVersion: 1, permissions }
  if (projectOnly) Object.assign(user, {
    defaultPermissions: ['account:ai-use'], projectIds: [12], projectAccessMode: 'SELECTED',
    projectPermissionOverrides: { 12: { 'builtin-sftp:download': 'ALLOW' } },
  })
  const listing = (entries, prefix = '') => ({ prefix, entries, writable: true, deletable: true })
  let payload
  const apiData = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', user],
    ['/api/auth/console/preferences/theme', DEFAULT_THEME_CONFIG],
    ['POST /api/rule/console/activity', true],
    ['/api/rule/ai/options', { models: ['fixture'], tools: [], sftpRead: builtin, sftpExternalRead: external }],
    ['POST /api/rule/ai/plugins/native/stop', true],
    ['/api/rule/ai/office/sessions', []],
    ['/api/rule/project/options', { records: [{ id: '12', projectCode: 'P12', projectName: '核对项目' }], total: 1 }],
    ['/api/rule/sftp/list', { records: [{ id: '42', scope: 'GLOBAL', datasourceName: '存档库' }], total: 1 }],
    ['/api/rule/sftp/files/ENGINE/list', ({ url }) => {
      if (url.searchParams.get('projectId') === '12') return listing([file('项目.txt')], 'u7/')
      const path = url.searchParams.get('path') || ''
      if (path === 'ai') return listing([folder])
      return listing(path ? [file('附件.csv'), file('程序.exe')] : [folder])
    }],
    ['/api/rule/sftp/files/42/list', listing([file('记录.md'), file('材料.docx')])],
    ['POST /api/rule/ai/chat', ({ request }) => {
      payload = JSON.parse(request.postData().match(/name="payload"\r\n\r\n([^\r]+)/)[1])
      return { answer: '已收到附件', finish: 'completed', elapsedMs: 10 }
    }],
  ])
  const harness = await installDistRoutes(page, { origin, liveStatic: Boolean(process.env.E2E_DEV_BASE_URL), apiData })
  await page.route(origin + '/api/rule/ai/plugins/native', route => route.fulfill({
    json: { code: 0, success: true, message: 'SUCCESS', data: { url: '' } },
  }))
  await page.goto(origin + '/#/ai')
  await page.getByRole('button', { name: '进入临时旧版' }).click()
  return { harness, payload: () => payload, picker: page.locator('.ts-sftp-picker') }
}

test('SFTP 引用可跨目录与数据源选择，禁止修改，发送只提交相对路径', async ({ page }) => {
  const { picker, harness, payload } = await open(page, { builtin: true, external: true })
  await chooseFileSource(page, 'SFTP 文件')
  await button(picker, '子目录').click()
  await expect(button(picker, '程序.exe')).toBeDisabled()
  await expect(picker.getByText('只读')).toBeVisible()
  await expect(picker.locator('input[type=file], .el-dropdown')).toHaveCount(0)
  await expect(picker.getByText('新建目录')).toHaveCount(0)
  await button(picker, '附件.csv').click()
  await button(picker, '存档库').click()
  await button(picker, '记录.md').click()
  await page.setViewportSize({ width: 390, height: 795 })
  await expect(picker.getByLabel('已选文件')).toContainText('个人目录 /ai/子目录/附件.csv')
  await expect(picker.getByLabel('已选文件')).toContainText('数据源 #42 /记录.md')
  await expect(picker.getByLabel('已选文件')).toBeInViewport({ ratio: 1 })
  await expect(button(picker, '引用所选文件（2）')).toBeInViewport({ ratio: 1 })
  await expect.poll(() => picker.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  await button(picker, '引用所选文件（2）').click()
  expect(payload()).toBeUndefined()
  await page.getByLabel('输入 AI 消息').fill('对比')
  await button(page, '发送').click()
  await expect(page.locator('.answer')).toContainText('已收到附件')
  expect(payload().sftp).toEqual([
    { source: 'ENGINE', projectId: null, path: 'ai/子目录/附件.csv' },
    { source: '42', projectId: null, path: '记录.md' },
  ])
  await expect(page.locator('.user-msg')).toContainText('子目录/附件.csv')
  await expect(button(page, '存入个人 SFTP /ai')).toHaveCount(0)
  harness.assertClean()
})

test('仅项目授权时，/sftp 直接选择项目且不携带上传者前缀', async ({ page }) => {
  const { picker, harness, payload } = await open(page, { builtin: true, projectOnly: true })
  await expect(button(page, '上传文件')).toBeVisible()
  await page.getByLabel('输入 AI 消息').fill('/sftp')
  await button(page, '发送').click()
  await expect(button(picker, '我的文件')).toHaveCount(0)
  await button(picker, '核对项目').click()
  await button(picker, '项目.txt').click()
  await button(picker, '引用所选文件（1）').click()
  await page.getByLabel('输入 AI 消息').fill('汇总')
  await button(page, '发送').click()
  await expect(page.locator('.answer')).toBeVisible()
  expect(payload().sftp).toEqual([{ source: 'ENGINE', projectId: '12', path: '项目.txt' }])
  expect(harness.requests.filter((r) => r.url.includes('files/ENGINE')).every((r) => r.url.includes('projectId=12'))).toBe(true)
  harness.assertClean()
})

test('仅外部可读时 Office 能选文档，取消不影响草稿', async ({ page }) => {
  const { picker, harness } = await open(page, { external: true })
  await page.getByLabel('输入 AI 消息').fill('保留问题')
  await chooseFileSource(page, 'Office / PDF')
  await button(page, '从 SFTP 打开').click()
  await expect(button(picker, '我的文件')).toHaveCount(0)
  await button(picker, '存档库').click()
  await expect(button(picker, '记录.md')).toBeDisabled()
  await expect(button(picker, '材料.docx')).toBeEnabled()
  await button(picker, '取消').click()
  await expect(picker).toHaveCount(0)
  await expect(page.getByLabel('输入 AI 消息')).toHaveValue('保留问题')
  harness.assertClean()
})

test('无 SFTP 权限时隐藏对话和 Office 选择入口', async ({ page }) => {
  const { harness } = await open(page)
  await chooseFileSource(page, 'Office / PDF')
  await expect(button(page, '打开本地文件')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(button(page, '打开本地文件')).toHaveCount(0)
  await button(page, '上传文件').click()
  await expect(page.getByRole('menuitem', { name: 'SFTP 文件', exact: true })).toHaveCount(0)
  await expect(button(page, '从 SFTP 打开')).toHaveCount(0)
  harness.assertClean()
})

test('AI 项目内容默认进入个人 ai 目录，并可在其中新建项目文件夹', async ({ page }) => {
  const { harness } = await open(page, { builtin: true })
  let change
  await page.route('**/api/rule/sftp/files/ENGINE/mkdir*', async route => {
    change = new URL(route.request().url())
    await route.fulfill({ json: { code: 0, data: null } })
  })
  await button(page, '右侧工作区').click()
  const sidebar = page.getByRole('complementary', { name: 'AI 工作区侧栏' })
  await sidebar.getByRole('tab', { name: '项目内容' }).click()
  await expect(sidebar.getByRole('button', { name: '新建项目', exact: true })).toBeVisible()
  await sidebar.getByRole('button', { name: '新建项目', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建项目', exact: true })
  await dialog.getByRole('textbox').fill('风险核对')
  await dialog.getByRole('button', { name: '确定', exact: true }).click()
  await expect.poll(() => change?.searchParams.get('path')).toBe('ai/风险核对')
  expect(change?.searchParams.get('projectId')).toBe(null)
  harness.assertClean()
})
