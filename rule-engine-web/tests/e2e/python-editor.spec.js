const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')

const button = (scope, name) => scope.getByRole('button', { name, exact: true })
const source = 'from tianshu import model\n\n@model\ndef predict(data):\n    return {"score":len(data)}\n'

async function openFiles(page) {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createDetailApiData()
  const file = { path: 'entry.py', size: source.length, sha256: 'original' }
  const other = { path: 'payload.py', size: 10, sha256: 'other' }
  const model = { ...apiData.get('/api/rule/model/41'), modelFormat: 'PYTHON_PACKAGE',
    modelConfig: { entrypoint: { kind: 'FUNCTION', target: 'entry:predict' }, files: [file, other], fileTreeDigest: 'tree' } }
  const draft = { id: 95, action: 'UPDATE', status: 'EDITING', snapshotDigest: 'revision', draftSnapshotJson: JSON.stringify(model) }
  apiData.set('/api/rule/model/41', model)
  apiData.set('/api/rule/model/41/runtime-status', {})
  apiData.set('/api/rule/governance/workspaces/MODEL/41', draft)
  const saved = []
  apiData.set('/api/rule/model/draft/41/95/python-file', ({ url }) => url.searchParams.get('path') === other.path
    ? { ...other, text: 'value = 1\n' } : { ...file, text: saved.at(-1)?.changes[0].text ?? source })
  apiData.set('POST /api/rule/model/draft/41/95/python-files', ({ request }) => {
    saved.push(request.postDataJSON())
    file.sha256 = 'saved'
    model.modelConfig.fileTreeDigest = 'new-tree'
    return { ...draft, snapshotDigest: 'saved-revision', draftSnapshotJson: JSON.stringify(model) }
  })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData })
  await page.goto(origin + '/index.html#/model/41')
  await page.getByRole('tab', { name: '文件与代码' }).click()
  const files = page.getByRole('region', { name: '模型文件与代码' })
  const editor = files.locator('.file-content .monaco-editor[role="code"]')
  return { files, editor, saved, assertClean }
}

test('Python 模型先全屏再打开文件，编辑器填满工作区且切换后保留编辑', async ({ page }) => {
  await page.addInitScript(() => localStorage.setItem('tianshu-ui-theme-v1', JSON.stringify({
    schemaVersion: 1, colorScheme: 'DARK', accentPreset: 'MIDNIGHT_PURPLE',
    sidebarTheme: 'DARK', contentWidth: 'FLUID', fixedSidebar: true, colorWeak: false,
  })))
  await page.setViewportSize({ width: 1440, height: 1000 })
  const { files, editor, assertClean } = await openFiles(page)
  await button(files, '全屏').click()
  await expect(page.locator('.model-detail-header')).toBeHidden()
  await expect(page.locator('.layout-sidebar')).toBeVisible()
  await expect.poll(async () => (await files.locator('.file-layout').boundingBox()).height).toBeGreaterThan(700)
  await expect(files.locator('.file-path')).toHaveText('entry.py')
  await expect(editor).toBeVisible()
  await expect.poll(async () => (await editor.boundingBox()).height).toBeGreaterThan(600)
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark')
  const keyword = editor.locator('.view-lines').getByText('return', { exact: true })
  await expect.poll(() => keyword.evaluate(el => {
    const rgb = value => value.match(/\d+/g).slice(0, 3).map(Number)
    const luminance = value => rgb(value).map(n => n / 255).map(n => n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4)
      .reduce((sum, n, i) => sum + n * [0.2126, 0.7152, 0.0722][i], 0)
    return (luminance(getComputedStyle(el).color) + 0.05) / (luminance(getComputedStyle(el.closest('.monaco-editor')).backgroundColor) + 0.05)
  })).toBeGreaterThanOrEqual(4.5)
  const uri = await editor.getAttribute('data-uri')
  await editor.click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.insertText('# local change\n')
  await button(files, '退出全屏').click()
  await expect(editor).toHaveAttribute('data-uri', uri)
  await expect(editor).toContainText('local change')
  await expect.poll(async () => (await editor.boundingBox()).height).toBeLessThan(400)
  await button(files, '全屏').click()
  await page.setViewportSize({ width: 650, height: 900 })
  await expect.poll(async () => (await editor.boundingBox()).height).toBeGreaterThan(300)
  expect(await files.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await editor.click()
  await page.keyboard.press('Escape')
  await expect(button(files, '全屏')).toBeVisible()
  await expect(editor).toHaveAttribute('data-uri', uri)
  assertClean()
})

test('Python 模型提供函数补全、悬浮说明和可撤销的格式化', async ({ page }) => {
  const { files, editor, assertClean } = await openFiles(page)
  await files.getByText('entry.py', { exact: true }).click()
  await expect(editor).toBeVisible()
  await button(files, '格式化').click()
  await expect(editor).toContainText('"score": len(data)')
  await expect(files.getByText('1 项待保存')).toBeVisible()
  await editor.click()
  await page.keyboard.press('Control+z')
  await expect(editor).toContainText('"score":len(data)')
  await editor.locator('.view-lines').getByText('len', { exact: true }).hover()
  await expect(files.locator('.monaco-hover:visible')).toContainText('长度')
  await editor.click()
  await page.keyboard.press('Control+End')
  await page.keyboard.type('roun')
  await expect(files.locator('.suggest-widget.visible')).toContainText('round')
  await page.keyboard.press('Tab')
  await page.keyboard.type('(')
  await expect(files.locator('.parameter-hints-widget.visible')).toContainText('ndigits')
  await expect(files.locator('.parameter-hints-widget.visible')).toContainText('小数位数')
  await page.keyboard.press('Escape')
  await page.keyboard.press('Control+End')
  await button(files, '代码提示').click()
  await expect(files.locator('.suggest-widget.visible')).toBeVisible()
  assertClean()
})

test('全屏内语法错误保留原文，修复后格式化并显式保存草稿', async ({ page }) => {
  const { files, editor, assertClean, saved } = await openFiles(page)
  await button(files, '全屏').click()
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('def predict(:')
  await button(files, '格式化').click()
  await expect(page.locator('.el-message--error')).toContainText('第 1 行')
  await expect(editor).toContainText('def predict(:')
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('def predict(x):return x+1')
  await page.keyboard.press('Control+s')
  await expect(editor).toContainText('return x + 1')
  expect(saved).toHaveLength(0)
  const uri = await editor.getAttribute('data-uri')
  await button(files, '保存至草稿').click()
  await expect(files.getByText('1 项待保存')).toHaveCount(0)
  expect(saved[0]).toMatchObject({ expectedSnapshotDigest: 'revision', expectedFileTreeDigest: 'tree',
    changes: [{ op: 'REPLACE_TEXT', path: 'entry.py', expectedOldSha256: 'original', text: 'def predict(x):\n    return x + 1\n' }] })
  await expect(editor).toContainText('return x + 1')
  await expect(editor).not.toHaveAttribute('data-uri', uri)
  await expect(button(files, '退出全屏')).toBeVisible()
  assertClean()
})

test('首次加载格式化工具时切换文件，不改写另一份代码', async ({ page }) => {
  const { files, editor, assertClean } = await openFiles(page)
  await button(files, '全屏').click()
  let resume
  const wait = new Promise(resolve => { resume = resolve })
  const wasm = /ruff_wasm_bg.*\.wasm/
  await page.route(wasm, async route => { await wait; await route.fallback() })
  const loading = page.waitForRequest(wasm)
  await button(files, '格式化').click()
  await loading
  await files.locator('.file-tree').getByText('payload.py').click()
  await expect(editor).toContainText('value = 1')
  resume()
  await button(files, '格式化').click()
  await expect(page.locator('.el-message--info')).toContainText('已符合格式规范')
  await expect(editor).toContainText('value = 1')
  await files.locator('.file-tree').getByText('entry.py').click()
  await expect(editor).toContainText('"score":len(data)')
  await expect(button(files, '保存至草稿')).toBeDisabled()
  assertClean()
})
