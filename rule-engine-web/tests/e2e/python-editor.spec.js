const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDetailApiData } = require('./support/detailFixtures.cjs')

const button = (scope, name) => scope.getByRole('button', { name, exact: true })
const source = 'from tianshu import model\n\n@model\ndef predict(data):\n    return {"score":len(data)}\n'

async function openFiles(page, { readOnly = false, sources = {}, onRead } = {}) {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const apiData = createDetailApiData()
  const texts = { 'entry.py': source, 'payload.py': 'value = 1\n', ...sources }
  const entries = Object.entries(texts).map(([path, text]) => ({
    path, size: text.length, sha256: path === 'entry.py' ? 'original' : 'original-' + path,
  }))
  const model = { ...apiData.get('/api/rule/model/41'), modelFormat: 'PYTHON_PACKAGE',
    modelConfig: { entrypoint: { kind: 'FUNCTION', target: 'entry:predict' }, files: entries, fileTreeDigest: 'tree' } }
  const draft = { id: 95, action: 'UPDATE', status: 'EDITING', snapshotDigest: 'revision', draftSnapshotJson: JSON.stringify(model) }
  apiData.set('/api/rule/model/41', model)
  apiData.set('/api/rule/model/41/runtime-status', {})
  apiData.set('/api/rule/governance/workspaces/MODEL/41', readOnly ? null : draft)
  const saved = []
  const reads = []
  apiData.set(readOnly ? '/api/rule/model/version/41/2/python-file' : '/api/rule/model/draft/41/95/python-file', async ({ url }) => {
    const path = url.searchParams.get('path')
    reads.push(path)
    const result = await onRead?.(path)
    return result ?? { ...entries.find(file => file.path === path), text: texts[path] }
  })
  apiData.set('POST /api/rule/model/draft/41/95/python-files', ({ request }) => {
    saved.push(request.postDataJSON())
    for (const change of saved.at(-1).changes) {
      entries.find(file => file.path === change.path).sha256 = 'saved-' + change.path
      texts[change.path] = change.text
    }
    model.modelConfig.fileTreeDigest = 'new-tree'
    return { ...draft, snapshotDigest: 'saved-revision', draftSnapshotJson: JSON.stringify(model) }
  })
  const { assertClean } = await installDistRoutes(page, { origin, liveStatic: !!process.env.E2E_DEV_BASE_URL, apiData })
  await page.goto(origin + '/index.html#/model/41')
  await page.getByRole('tab', { name: '文件与代码' }).click()
  const files = page.getByRole('region', { name: '模型文件与代码' })
  const editor = files.locator('.file-content .monaco-editor[role="code"]')
  return { files, editor, saved, reads, assertClean }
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
  const string = editor.locator('.view-lines').getByText(/score/).first()
  const color = locator => locator.evaluate(el => getComputedStyle(el).color)
  await expect.poll(async () => await color(string) !== await color(keyword)).toBe(true)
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
  // 短文件的悬浮说明可能覆盖编辑器中心，点击旁边的代码恢复输入焦点。
  await editor.locator('.view-lines').getByText('return', { exact: true }).click()
  await expect(editor.locator('textarea.inputarea')).toBeFocused()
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
  await expect(files.locator('.syntax-issue')).toContainText('第 1 行')
  await files.locator('.syntax-issue').click()
  await expect(files.locator('.cursor-position')).toContainText('第 1 行，第 13 列')
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('def predict(x):return x+1')
  await expect(files.locator('.syntax-issue')).toHaveCount(0)
  await page.keyboard.press('Shift+Alt+f')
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

test('切换文件标签时保留独立光标和撤销记录，关闭标签保留暂存内容', async ({ page }) => {
  const { files, editor, assertClean } = await openFiles(page)
  await button(files, '全屏').click()
  await editor.click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.insertText('# note')
  await page.keyboard.press('Enter')
  await expect(files.locator('.cursor-position')).toContainText('第 2 行，第 1 列')
  const uri = await editor.getAttribute('data-uri')
  await files.locator('.file-tree').getByText('payload.py').click()
  await expect(editor).toContainText('value = 1')
  await editor.click()
  await page.keyboard.press('Control+End')
  await page.keyboard.insertText('second = 2')
  await expect(files.getByText('2 项待保存')).toBeVisible()
  await button(files, '切换到 entry.py').click()
  await expect(editor).toHaveAttribute('data-uri', uri)
  await expect(files.locator('.cursor-position')).toContainText('第 2 行，第 1 列')
  await page.keyboard.press('Control+z')
  await expect(editor).toContainText('# notefrom tianshu')
  await page.keyboard.press('Control+z')
  await expect(editor).toContainText('#from tianshu')
  await page.keyboard.press('Control+z')
  await expect(editor).not.toContainText('# note')
  await expect(files.getByText('1 项待保存')).toBeVisible()
  await button(files, '关闭 payload.py').click()
  await expect(button(files, '切换到 payload.py')).toHaveCount(0)
  await files.locator('.file-tree').getByText('payload.py').click()
  await expect(editor).toContainText('second = 2')
  assertClean()
})

test('全屏大纲定位、查找替换与长行折行均不改写文件', async ({ page }) => {
  const { files, editor, assertClean } = await openFiles(page)
  await button(files, '全屏').click()
  await button(files, '转到 predict').click()
  await expect(files.locator('.cursor-position')).toContainText('第 4 行')
  await button(files, '查找替换').click()
  await expect(editor.locator('.find-widget.visible.replaceToggled')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(button(files, '退出全屏')).toBeVisible()
  await button(files, '隐藏文件目录').click()
  await expect(files.locator('.file-tree')).toBeHidden()
  await expect(button(files, '保存至草稿')).toBeDisabled()
  await button(files, '显示文件目录').click()
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('def score(x):')
  await page.keyboard.press('Enter')
  await expect(files.locator('.cursor-position')).toContainText('第 2 行，第 5 列')
  await page.keyboard.insertText('if not isinstance(x,dict):return 0')
  await page.keyboard.press('Enter')
  await expect(files.locator('.cursor-position')).toContainText('第 3 行，第 5 列')
  await page.keyboard.insertText('return sum([' + '1,'.repeat(70) + '2])')
  await expect(button(files, '转到 score')).toBeVisible()
  const lines = editor.locator('.view-lines .view-line')
  await expect.poll(() => lines.count()).toBeGreaterThan(3)
  await button(files, '自动换行').click()
  await expect(lines).toHaveCount(3)
  await editor.click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.press('Shift+Alt+f')
  await expect(editor).toContainText('if not isinstance(x, dict):')
  await expect.poll(() => lines.count()).toBeGreaterThan(4)
  assertClean()
})

test('按路径快速打开文件，保存后保留有效标签和光标，关闭标签释放模型', async ({ page }) => {
  const { files, editor, saved, assertClean } = await openFiles(page)
  await button(files, '全屏').click()
  await expect(editor).toBeVisible()
  await editor.click()
  await page.keyboard.press('Control+p')
  const search = files.getByRole('textbox', { name: '查找包内文件' })
  await search.fill('payload')
  await search.press('Enter')
  await expect(editor).toContainText('value = 1')
  const old = await editor.getAttribute('data-uri')
  const released = uri => page.evaluate(value => window.monaco.editor.getModels().every(m => m.uri.toString() !== value), uri)
  await button(files, '切换到 entry.py').click()
  await expect(editor).toContainText('def predict')
  await page.keyboard.press('Control+End')
  await page.keyboard.insertText("result={'letter':'A'}")
  await button(files, '格式化').click()
  await expect(editor).toContainText("result = {'letter': 'A'}")
  await editor.click()
  await page.keyboard.press('Control+Home')
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('Control+Shift+s')
  await expect.poll(() => saved.length).toBe(1)
  await expect(button(files, '保存至草稿')).toBeDisabled()
  await expect(editor).toContainText("result = {'letter': 'A'}")
  await expect(files.locator('.cursor-position')).toContainText('第 2 行，第 1 列')
  await expect.poll(() => released(old)).toBe(true)
  await button(files, '切换到 payload.py').click()
  await expect(editor).toContainText('value = 1')
  const current = await editor.getAttribute('data-uri')
  await button(files, '关闭 payload.py').click()
  await expect.poll(() => released(current)).toBe(true)
  await expect(editor).toContainText('def predict')
  assertClean()
})

test('只读版本可浏览大纲、跳转行与切换缩略图，不能格式化或保存', async ({ page }) => {
  const { files, editor, saved, assertClean } = await openFiles(page, { readOnly: true })
  await button(files, '全屏').click()
  await expect(editor).toContainText('def predict')
  await expect(button(files, '格式化')).toHaveCount(0)
  await expect(button(files, '查找替换')).toHaveCount(0)
  await expect(button(files, '保存至草稿')).toHaveCount(0)
  await button(files, '转到符号').click()
  await expect(editor.locator('.quick-input-widget')).toContainText('predict')
  await page.keyboard.press('Escape')
  await expect(button(files, '退出全屏')).toBeVisible()
  await files.locator('.cursor-position').click()
  await page.keyboard.type('5')
  await page.keyboard.press('Enter')
  await expect(files.locator('.cursor-position')).toContainText('第 5 行')
  await page.keyboard.insertText('blocked')
  await expect(editor).not.toContainText('blocked')
  await button(files, '代码缩略图').click()
  await expect(editor.locator('.minimap')).toBeVisible()
  await button(files, '退出全屏').click()
  await expect(editor.locator('.minimap')).toBeHidden()
  expect(saved).toHaveLength(0)
  assertClean()
})

test('Ctrl+S 原样保存全部修改至草稿，格式化快捷键只编辑当前文件', async ({ page }) => {
  const { files, editor, saved, assertClean } = await openFiles(page)
  await files.locator('.file-tree').getByText('entry.py').click()
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('def predict(x):return x+1')
  await page.keyboard.press('Shift+Alt+f')
  await expect(editor).toContainText('return x + 1')
  expect(saved).toHaveLength(0)
  await files.locator('.file-tree').getByText('payload.py').click()
  await editor.click()
  await page.keyboard.press('Control+a')
  await page.keyboard.insertText('score=1+2')
  await page.keyboard.press('Control+s')
  await expect.poll(() => saved.length).toBe(1)
  expect(saved[0].changes).toMatchObject([
    { path: 'entry.py', text: 'def predict(x):\n    return x + 1\n' },
    { path: 'payload.py', text: 'score=1+2' },
  ])
  await expect(button(files, '保存至草稿')).toBeDisabled()
  await expect(editor).toContainText('score=1+2')
  assertClean()
})

const code = {
  'entry.py': 'from executor.score import evaluate as calculate\n\ndef local(data):\n    return data\n\ndef predict(data):\n    return calculate(local(data))\n',
  'executor/score.py': 'from . import helpers as h\n\ndef evaluate(data):\n    return h.normalize(data)\n',
  'executor/helpers.py': '# 嵌套模块\n\ndef normalize(data):\n    return float(data)\n',
}

test('Ctrl 点击按作用域和导入链定位，保留未保存的源文件和目标文件', async ({ page }) => {
  const { files, editor, saved, reads, assertClean } = await openFiles(page, { sources: code })
  await button(files, '全屏').click()
  const cursor = files.locator('.cursor-position')
  const word = name => editor.locator('.view-lines').getByText(name, { exact: true }).last()
  await word('local').click({ modifiers: ['Control'] })
  await expect(cursor).toContainText('第 3 行，第 5 列')
  await page.keyboard.press('Control+End')
  await page.keyboard.insertText('# pending')
  await page.keyboard.down('Control')
  await word('calculate').hover()
  await expect(editor.locator('.python-definition-link')).toHaveText('calculate')
  expect(reads).toEqual(['entry.py'])
  await word('calculate').click()
  await page.keyboard.up('Control')
  await expect(files.locator('.file-path')).toHaveText('executor/score.py')
  await expect(cursor).toContainText('第 3 行，第 5 列')
  await page.keyboard.press('Control+Home')
  await page.keyboard.press('Enter')
  await button(files, '切换到 entry.py').click()
  await expect(editor).toContainText('# pending')
  await word('calculate').click({ modifiers: ['Control'] })
  await expect(cursor).toContainText('第 4 行，第 5 列')
  await editor.locator('.view-lines').getByText(/normalize/).hover()
  await page.keyboard.down('Control')
  await expect(editor.locator('.python-definition-link')).toHaveText('normalize')
  await editor.locator('.python-definition-link').click()
  await page.keyboard.up('Control')
  await expect(files.locator('.file-path')).toHaveText('executor/helpers.py')
  await expect(cursor).toContainText('第 3 行，第 5 列')
  expect(reads).toEqual(['entry.py', 'executor/score.py', 'executor/helpers.py'])
  await expect(files.getByText('2 项待保存')).toBeVisible()
  expect(saved).toHaveLength(0)
  assertClean()
})

test('只读模型从导入语句跳到同版本文件，Ctrl+S 不产生写请求', async ({ page }) => {
  const { files, editor, saved, assertClean } = await openFiles(page, { sources: code, readOnly: true })
  await files.locator('.file-tree').getByText('entry.py').click()
  await editor.locator('.view-lines').getByText('evaluate', { exact: true }).click({ modifiers: ['Control'] })
  await expect(files.locator('.file-path')).toHaveText('executor/score.py')
  await expect(files.locator('.cursor-position')).toContainText('第 3 行，第 5 列')
  await page.keyboard.press('Control+s')
  await expect(button(files, '创建编辑草稿')).toBeVisible()
  expect(saved).toHaveLength(0)
  assertClean()
})

test('跨文件定义读取期间切换标签，迟到的响应不抢回焦点', async ({ page }) => {
  let resume
  const wait = new Promise(resolve => { resume = resolve })
  const { files, editor, reads, assertClean } = await openFiles(page, {
    sources: code, onRead: path => path === 'executor/score.py' ? wait : undefined,
  })
  await button(files, '全屏').click()
  const response = page.waitForResponse(r => new URL(r.url()).searchParams.get('path') === 'executor/score.py')
  await editor.locator('.view-lines').getByText('calculate', { exact: true }).last().click({ modifiers: ['Control'] })
  await expect.poll(() => reads).toContain('executor/score.py')
  await files.locator('.file-tree').getByText('payload.py').click()
  await expect(editor).toContainText('value = 1')
  resume()
  await (await response).finished()
  await page.keyboard.press('Control+Home')
  await page.keyboard.insertText('# stay')
  await expect(files.locator('.file-path')).toHaveText('payload.py')
  await expect(editor).toContainText('# stay')
  await expect(button(files, '切换到 executor/score.py')).toHaveCount(0)
  assertClean()
})

test('F12 遇到目标摘要变化时保留当前修改，重新定位时重新读取文件', async ({ page }) => {
  let mismatch = true
  const { files, editor, reads, assertClean } = await openFiles(page, {
    sources: code,
    onRead(path) {
      if (path === 'executor/score.py' && mismatch) {
        mismatch = false
        return { path, text: code[path], sha256: 'different-revision' }
      }
    },
  })
  await button(files, '全屏').click()
  await editor.click()
  await page.keyboard.press('Control+End')
  await page.keyboard.insertText('# unsaved')
  const call = editor.locator('.view-lines').getByText('calculate', { exact: true }).last()
  await call.click()
  expect(reads).toEqual(['entry.py'])
  await page.keyboard.press('F12')
  await expect(files.getByText('文件内容与所选修订不一致，请刷新')).toBeVisible()
  await expect(editor).toContainText('# unsaved')
  await expect(button(files, '切换到 executor/score.py')).toHaveCount(0)
  await call.click()
  await page.keyboard.press('F12')
  await expect(files.locator('.file-path')).toHaveText('executor/score.py')
  await expect(files.locator('.cursor-position')).toContainText('第 3 行，第 5 列')
  expect(reads).toEqual(['entry.py', 'executor/score.py', 'executor/score.py'])
  await expect(files.getByText('1 项待保存')).toBeVisible()
  assertClean()
})

test('非全屏 JSON 数组编辑区随页面伸缩，格式化保留数字、字段顺序和换行符', async ({ page }) => {
  await page.setViewportSize({ width: 2560, height: 1440 })
  const raw = '[{"Z":900719925474099312345,"a":1.2300e-8},' + Array.from({ length: 48 }, (_, i) => '"Input_' + i + '"').join(',') + ']\r\n'
  const { files, editor, saved, assertClean } = await openFiles(page, { sources: { 'model-input.json': raw } })
  await files.locator('.file-tree').getByText('model-input.json').click()
  await expect(editor).toBeVisible()
  const gap = () => files.evaluate(el => el.closest('.uiue-list-page').getBoundingClientRect().bottom - el.getBoundingClientRect().bottom)
  await expect.poll(gap).toBeLessThan(40)
  await expect.poll(async () => (await editor.boundingBox()).height).toBeGreaterThan(550)
  await button(files, '格式化').click()
  await expect(editor).toContainText('"Z": 900719925474099312345')
  await expect(editor).toContainText('"a": 1.2300e-8')
  await expect(files.getByText('1 项待保存')).toBeVisible()
  await editor.click()
  await page.keyboard.press('Control+z')
  await expect(button(files, '保存至草稿')).toBeDisabled()
  await page.setViewportSize({ width: 1440, height: 960 })
  await expect.poll(async () => (await editor.boundingBox()).height).toBeLessThan(300)
  await button(files, '全屏').click()
  await editor.click()
  await page.keyboard.press('Shift+Alt+f')
  await expect(button(files, '保存至草稿')).toBeEnabled()
  expect(saved).toHaveLength(0)
  await page.keyboard.press('Control+s')
  await expect.poll(() => saved.length).toBe(1)
  expect(saved[0].changes[0].text).toContain('[\r\n  {\r\n    "Z": 900719925474099312345,\r\n    "a": 1.2300e-8\r\n  },\r\n  "Input_0",')
  await expect(editor).toBeVisible()
  await button(files, '退出全屏').click()
  await page.getByRole('tab', { name: /输入字段/ }).click()
  await expect(files).toBeHidden()
  await page.getByRole('tab', { name: '文件与代码' }).click()
  await expect(editor).toBeVisible()
  await expect.poll(gap).toBeLessThan(40)
  assertClean()
})

test('包内其他常用文件共用格式化按钮，错误保留原文，纯文本不显示格式化', async ({ page }) => {
  test.setTimeout(60000)
  const samples = [
    ['fields.jsonc', '{"Data": [1,2], // 原始字段\n"n":9007199254740993,}', '"n": 9007199254740993,'],
    ['config.yml', 'model:\n    features: [a,b]', 'features: [a, b]'],
    ['model.toml', '[project]\nname="model"', 'name = "model"'],
    ['features.sql', 'select id,age from customers where enabled=1', 'enabled = 1'],
    ['data.xml', '<root><id>123</id></root>', '<id>123</id>'],
    ['run.js', 'const total=a+b', 'const total = a + b'],
    ['run.ts', 'let x:number=3', 'let x: number = 3'],
    ['component.tsx', 'const view=(n:number)=><span>{n}</span>', 'n: number'],
    ['demo.css', 'a{color:red}', 'color: red'],
    ['theme.scss', '$accent:red;', '$accent: red'],
    ['theme.less', '@accent:red;', '@accent: red'],
    ['view.html', '<div><p>hello</p></div>', '<p>hello</p>'],
    ['notes.md', '1. one\n1. two\n\n*  item', '- item'],
  ]
  const sources = { 'invalid.json': '{\n  "x": }', 'requirements.txt': 'pandas==2.0', ...Object.fromEntries(samples.map(([path, text]) => [path, text])) }
  const { files, editor, saved, assertClean } = await openFiles(page, { sources })
  await button(files, '全屏').click()
  const tree = files.locator('.file-tree')
  await tree.getByText('invalid.json').click()
  await button(files, '格式化').click()
  await expect(files.locator('.syntax-issue')).toContainText('第 2 行')
  await expect(editor).toContainText('"x": }')
  await expect(button(files, '保存至草稿')).toBeDisabled()
  await tree.getByText('requirements.txt').click()
  await expect(editor).toContainText('pandas==2.0')
  await expect(button(files, '格式化')).toHaveCount(0)
  for (const [path, , formatted] of samples) {
    await tree.getByText(path, { exact: true }).click()
    await expect(files.locator('.file-path')).toHaveText(path)
    await button(files, '格式化').click()
    await expect(button(files, '查看差异')).toBeVisible()
    await expect(editor).toContainText(formatted)
    await expect(button(files, '代码提示')).toHaveCount(0)
  }
  expect(saved).toHaveLength(0)
  assertClean()
})

test('只读 JSON 可查看但不提供改写动作', async ({ page }) => {
  const { files, editor, saved, assertClean } = await openFiles(page, {
    readOnly: true, sources: { 'fields.json': '["A","B"]' },
  })
  await files.locator('.file-tree').getByText('fields.json').click()
  await expect(editor).toContainText('["A","B"]')
  await expect(button(files, '格式化')).toHaveCount(0)
  await editor.click()
  await page.keyboard.press('Shift+Alt+f')
  await page.keyboard.press('Control+s')
  await expect(editor).toContainText('["A","B"]')
  await expect(button(files, '保存至草稿')).toHaveCount(0)
  expect(saved).toHaveLength(0)
  assertClean()
})
