const { test, expect } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')

const files = page => page.getByRole('region', { name: '模型文件与代码' })
const editor = page => files(page).locator('.file-content .monaco-editor[role="code"]')
const button = (page, name) => files(page).getByRole('button', { name, exact: true })
const select = (page, file) => files(page).locator('.file-tree').getByText(file, { exact: true }).click()
async function edit(page, text) {
  await editor(page).click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.insertText(text + '\n')
  await expect(editor(page)).toContainText(text)
}
async function openPage(page) {
  const opened = page.context().waitForEvent('page')
  await button(page, '在新页面打开').click()
  const next = await opened
  await expect(files(next)).toBeVisible()
  expect(await next.evaluate(() => window.opener === null)).toBe(true)
  return next
}

async function modelPage(page) {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createDetailApiData()
  const code = { 'entry.py': 'score = 1\n', 'utils.py': 'amount = 2\n', 'README': 'Threshold = 100\n' }
  const entries = Object.keys(code).map(path => ({ path, sha256: 'base-' + path, size: code[path].length }))
  const model = { ...apiData.get('/api/rule/model/41'), modelFormat: 'PYTHON_PACKAGE',
    modelConfig: { files: entries, fileTreeDigest: 'tree-0', entrypoint: { target: 'entry:predict' } } }
  const saved = []
  apiData.set('/api/rule/model/41', model)
  apiData.set('/api/rule/model/41/runtime-status', {})
  const draft = () => ({ id: '95', action: 'UPDATE', status: 'EDITING', snapshotDigest: 'revision-' + saved.length,
    draftSnapshotJson: JSON.stringify(model) })
  apiData.set('/api/rule/governance/workspaces/MODEL/41', draft)
  apiData.set('/api/rule/model/draft/41/95/python-file', ({ url }) => {
    const path = url.searchParams.get('path')
    return { ...entries.find(file => file.path === path), text: code[path] }
  })
  apiData.set('POST /api/rule/model/draft/41/95/python-files', ({ request }) => {
    const body = request.postDataJSON()
    expect(body.expectedSnapshotDigest).toBe(draft().snapshotDigest)
    expect(body.expectedFileTreeDigest).toBe(model.modelConfig.fileTreeDigest)
    saved.push(body)
    for (const change of body.changes) {
      const entry = entries.find(file => file.path === change.path)
      expect(change.expectedOldSha256).toBe(entry.sha256)
      entry.sha256 = 'edited-' + saved.length
      code[entry.path] = change.text
    }
    model.modelConfig.fileTreeDigest = 'tree-' + saved.length
    return draft()
  })
  const history = { ...model, currentVersion: 7, modelConfig: {
    fileTreeDigest: 'past', files: [{ path: 'entry.py', size: 20, sha256: 'past' }],
  } }
  apiData.set('/api/rule/resource-versions/MODEL/41', {
    history: [{ id: '990', versionNo: 1, revisionNo: 5, snapshotJson: JSON.stringify(history) }],
  })
  apiData.set('/api/rule/model/version/41/7/python-file', { path: 'entry.py', sha256: 'past', text: 'old_score = 135\n' })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, includePopups: true, apiData })
  await page.goto(origin + '/index.html#/model/41')
  await page.getByRole('tab', { name: '文件与代码' }).click()
  await select(page, 'entry.py')
  await expect(editor(page)).toContainText('score = 1')
  return { saved, code, assertClean }
}

test('两个浏览器页面独立编辑不同文件，明确确认后保留两个页面的修改', async ({ page }) => {
  const { saved, code, assertClean } = await modelPage(page)
  await edit(page, '# local_a')
  const second = await openPage(page)
  await expect(editor(second)).toContainText('score = 1')
  await expect(editor(second)).not.toContainText('local_a')
  await select(second, 'utils.py')
  await edit(second, '# local_b')
  for (const target of [page, second]) {
    const persisted = await target.evaluate(() => JSON.stringify([location.href, localStorage, sessionStorage]))
    expect(persisted).not.toMatch(/local_[ab]/)
  }
  await button(page, '保存至草稿').click()
  await expect(files(second)).toContainText('其他页面已保存此草稿')
  await expect(editor(second)).toContainText('local_b')
  await button(second, '保存至草稿').click()
  await second.getByRole('button', { name: '合并并保存' }).click()
  await expect(button(second, '保存至草稿')).toBeDisabled()
  await button(page, '读取最新草稿').click()
  await select(page, 'utils.py')
  await expect(editor(page)).toContainText('local_b')
  expect(saved).toHaveLength(2)
  expect(code).toEqual({ 'entry.py': '# local_a\nscore = 1\n', 'utils.py': '# local_b\namount = 2\n', 'README': 'Threshold = 100\n' })
  assertClean()
})

test('无扩展名文件显式选择文本预览后，可在另一个页面继续浏览同一文件', async ({ page }) => {
  const { saved, assertClean } = await modelPage(page)
  await select(page, 'README')
  await expect(editor(page)).toHaveCount(0)
  await button(page, '按文本预览').click()
  await expect(editor(page)).toContainText('Threshold = 100')
  const second = await openPage(page)
  await expect(editor(second)).toContainText('Threshold = 100')
  expect(saved).toHaveLength(0)
  assertClean()
})

test('同一文件的并发保存拦截覆盖，取消页面关闭后保留本地代码', async ({ page }) => {
  const { saved, assertClean } = await modelPage(page)
  const second = await openPage(page)
  await edit(second, '# keep_me')
  await edit(page, '# server')
  await button(page, '保存至草稿').click()
  await expect(files(second)).toContainText('其他页面已保存此草稿')
  await button(second, '保存至草稿').click()
  await expect(files(second)).toContainText('entry.py 与最新草稿冲突')
  const blocked = second.waitForEvent('dialog')
  await second.close({ runBeforeUnload: true })
  const dialog = await blocked
  expect(dialog.type()).toBe('beforeunload')
  await dialog.dismiss()
  await expect(editor(second)).toContainText('keep_me')
  expect(saved).toHaveLength(1)
  assertClean()
})

test('从历史版本打开新页面仍定位原修订，浏览不创建或修改任何草稿', async ({ page }) => {
  const { saved, assertClean } = await modelPage(page)
  await page.getByTestId('detail-version-select').click()
  await page.getByRole('option', { name: /版本 · 1 · 修订 5/ }).click()
  await select(page, 'entry.py')
  await expect(editor(page)).toContainText('old_score = 135')
  const second = await openPage(page)
  await expect(editor(second)).toContainText('old_score = 135')
  await expect(files(second)).toContainText('版本 7 · 只读')
  await expect(button(second, '保存至草稿')).toHaveCount(0)
  await expect(button(second, '格式化')).toHaveCount(0)
  expect(saved).toHaveLength(0)
  assertClean()
})
