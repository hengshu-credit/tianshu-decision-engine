const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const ui = createRequire(path.resolve(__dirname, '../../rule-engine-web/package.json'))
const { chromium, expect } = ui('@playwright/test')
const { screenshotRoot, screenshotViewport, captureFileName } = require('./screenshot-files.cjs')
const { recordCapture } = require('./capture-manifest.cjs')

const base = new URL(process.env.DOCS_DEMO_URL)
assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname), 'Use a local demo instance')
const traceId = process.env.DOCS_CREDIT_TRACE
if (!process.argv[2] || ['order', 'calls', 'test'].includes(process.argv[2])) assert.match(traceId || '', /^[A-Za-z0-9-]{20,64}$/)
const dist = path.resolve(__dirname, '../../rule-engine-web/dist')

async function main() {
  const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL })
  const stage = fs.mkdtempSync(path.join(os.tmpdir(), 'tianshu-credit-gallery-'))
  try {
    const page = await browser.newPage({ viewport: screenshotViewport, deviceScaleFactor: 1 })
    // Load this checkout's production assets while preserving the actual API origin and session.
    await page.route(base.origin + '/**', async route => {
      const pathname = new URL(route.request().url()).pathname
      if (pathname.startsWith('/api/')) return route.continue()
      const file = path.resolve(dist, '.' + (pathname === '/' ? '/index.html' : decodeURIComponent(pathname)))
      if (!file.startsWith(dist + path.sep) || !fs.existsSync(file)) return route.abort()
      return route.fulfill({ path: file })
    })
    const failures = []
    page.on('pageerror', error => failures.push(error.message))
    page.setDefaultTimeout(18000)
    let visit = 0
    const open = async route => {
      await page.goto(base.origin + '/?capture=' + (++visit) + '#' + route)
      if (route === '/login') await expect(page.getByPlaceholder('请输入用户名')).toBeVisible()
      else await expect(page.locator('main.layout-main')).toBeVisible()
    }
    let images = []
    const shot = async (name, target = page, options = {}) => {
      const file = captureFileName(name)
      await expect(page.locator('.el-loading-mask:visible, .el-message--error:visible')).toHaveCount(0)
      await page.mouse.move(0, 0)
      await page.evaluate(() => document.fonts.ready)
      await page.waitForTimeout(350)
      assert.deepEqual(failures, [], 'Browser errors must be resolved before capturing')
      await target.screenshot({ path: path.join(stage, file), animations: 'disabled', ...options })
      images.push(file)
      console.log('CAPTURE', file)
    }
    const save = (name, details = {}) => {
      for (const file of images) fs.copyFileSync(path.join(stage, file), path.join(screenshotRoot, file))
      recordCapture(name, '当前生产构建连接隔离演示后端；从控制台登录并读取演示项目与历史业务记录。', images, details)
      images = []
    }
    const row = code => page.getByRole('row').filter({ has: page.getByText(code, { exact: true }) }).first()
    const tab = label => page.getByRole('tab', { name: label, exact: true })
    await open('/login')
    const active = name => !process.argv[2] || process.argv[2] === name
    if (active('catalog')) await shot('login')
    await page.getByPlaceholder('请输入用户名').fill(process.env.E2E_USERNAME)
    await page.getByPlaceholder('请输入密码').fill(process.env.E2E_PASSWORD)
    const loggedIn = page.waitForResponse(response => new URL(response.url()).pathname === '/api/auth/console/login')
    await page.getByRole('button', { name: '登录', exact: true }).click()
    const login = await (await loggedIn).json()
    assert.equal(login.code, '000000', login.message)
    await expect(page.locator('.menu-label').first()).toBeVisible({ timeout: 25000 })
    await open('/project')
    const projectRow = row('HENGSHUCREDIT')
    await expect(projectRow).toBeVisible()
    if (active('catalog')) {
      await shot('project')
      await projectRow.getByRole('button', { name: '鉴权', exact: true }).click()
      const auth = page.getByRole('dialog', { name: '项目调用鉴权' })
      await expect(auth).toBeVisible()
      await shot('02-project-auth')
      await page.keyboard.press('Escape')
    }
    await projectRow.getByRole('button', { name: '进入', exact: true }).click()
    await expect(page).toHaveURL(/#\/project\/\d+/)
    const projectId = page.url().match(/#\/project\/(\d+)/)[1]
    const inProject = route => open(route + (route.includes('?') ? '&' : '?') + 'projectId=' + projectId)
    const openCreditCases = async () => {
      await inProject('/test')
      await tab('测试用例').click()
      const keyword = page.locator('.el-form-item:visible').filter({ hasText: '关键词' }).locator('input').first()
      await keyword.fill('CREDIT_ADMISSION')
      await page.getByRole('button', { name: '查询', exact: true }).first().click()
      await expect(row('衡枢 EARLY · 基础准入短路')).toContainText('CREDIT_ADMISSION')
    }
    if (process.argv[2] === 'offline') {
      await openCreditCases()
      await row('衡枢 PASS · 正常授信与定价').getByRole('button', { name: '载入测试' }).click()
      await expect(page.getByRole('radio', { name: '离线测试' })).toBeChecked()
      const result = page.locator('.test-result-content')
      await page.getByRole('button', { name: '执行测试', exact: true }).click()
      await expect(result.getByTestId('test-validation-result')).toContainText('校验通过', { timeout: 15000 })
      assert.deepEqual(JSON.parse(await result.locator('.result-pre').first().innerText()), {
        result: '0', credit_limit: 20000, credit_period: 12, priced_rate: 16, main_a_score: 594.02, multi_score: 550
      })
      await shot('credit-offline-pass', page.locator('.test-result-card'))
      save('credit-offline', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION',
        source: '控制台从测试用例目录载入 PASS，未修改输入或预期，离线执行后核对六个输出字段。仅截取结果区域。' })
    }
    // 使用随包样例及其固定用例，独立于用于订单历史和分流截图的演示库。
    if (process.argv[2] === 'modules') {
      await open('/dashboard')
      await page.locator('main .el-select:visible').first().click()
      await page.getByRole('option').filter({ hasText: 'HENGSHUCREDIT' }).click()
      await page.getByRole('button', { name: '查询', exact: true }).click()
      await expect(page.getByRole('main')).toContainText('当前数据 · 项目 #' + projectId + ' ·')
      await shot('credit-dashboard')
      await inProject('/sftp')
      await expect(row('HS_PBOC_SFTP')).toContainText('/reports')
      await shot('credit-sftp')
      await openCreditCases()
      await shot('credit-cases')
      await open('/system/settings')
      await tab('对外结果码').click()
      await expect(page.getByText('当前为已生效配置', { exact: true })).toBeVisible()
      await shot('credit-settings')
      await inProject('/ledger?tab=articles')
      await page.getByRole('button', { name: '新建文章', exact: true }).click()
      await page.getByPlaceholder('输入文章标题').fill('衡枢真信 · 授信准入策略 V3 复核记录')
      const editor = page.locator('.ledger-markdown-editor [contenteditable=true]:visible').first()
      await editor.click()
      // 只在编辑器内展示编写过程，不读取已有草稿或向演示库发布文章。
      for (const text of [
        '本次复核采用模拟供应商的合成申请，规则编码 CREDIT_ADMISSION。',
        '通过场景  DEMO-PASS',
        '业务结果为 0，授信额度 20000，期数 12，定价 16。',
        '法院拒绝场景  DEMO-COURT-REJECT',
        '业务结果为 1，额度、期数和定价均为 0。',
        '在执行日志中按根流水查看表达式追踪树及调用与费用，核对法院接口 HS_API_COURT 的命中分支。'
      ]) {
        await page.keyboard.insertText(text)
        await page.keyboard.press('Enter')
      }
      await expect(editor).toContainText('DEMO-COURT-REJECT')
      await shot('credit-ledger')
      save('credit-modules', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION',
        source: '控制台连接隔离样例库，展示合成申请、SFTP、固定用例和系统配置。台账内容在新建页输入，未发布。' })
    }
    if (active('catalog')) {
      await expect(page.getByRole('main')).toContainText('衡枢真信')
      await shot('project-detail')
      for (const [name, route, ready] of [
        ['variable', '/variable', /衡枢真信/], ['models', '/model', /MAIN_A/],
        ['lists', '/list', /衡枢真信/], ['database', '/database', /衡枢真信/],
        ['functions', '/function', /全局/], ['billing', '/billing', /衡枢真信/],
        ['experiment', '/experiment', /CREDIT_LIMIT_30_70/], ['datasource', '/datasource', /衡枢真信/]
      ]) {
        await inProject(route)
        await expect(page.locator('tbody:visible').first()).toContainText(ready)
        await shot(name)
      }
      await tab('API 接口').click()
      await expect(row('HS_API_COURT')).toBeVisible()
      await shot('api-list')
      await row('HS_API_COURT').getByRole('button', { name: '编辑', exact: true }).click()
      await tab('请求字段').click()
      await expect(page.locator('.api-parameter-table:visible tbody tr').first()).toBeVisible()
      await page.locator('.api-execution-editor:visible').scrollIntoViewIfNeeded()
      await shot('10-api-config')
      save('credit-resources', { project: 'HENGSHUCREDIT' })
    }
    if (active('order')) {
      await inProject('/log?traceId=' + encodeURIComponent(traceId))
      const root = row(traceId)
      await expect(root).toContainText(/授信准入策略|CREDIT_ADMISSION/)
      await shot('logs')
      await root.getByRole('button', { name: '详情', exact: true }).click()
      const drawer = page.getByRole('dialog', { name: '日志详情' })
      const card = title => drawer.locator('.uiue-card').filter({ has: page.getByText(title, { exact: true }) })
      const input = card('输入参数').locator('pre')
      const output = card('输出结果').locator('pre')
      await expect(input).toContainText('request_id')
      await expect(output).toContainText('credit_limit')
      const payload = JSON.parse(await input.innerText())
      const result = JSON.parse(await output.innerText())
      assert.ok(payload.request_id && Number.isFinite(result.credit_limit))
      // Preserve field names, layout and the synthetic order ID. Conceal personal sample values.
      await input.evaluate((element, requestId) => {
        const fields = JSON.parse(element.textContent)
        element.textContent = JSON.stringify(Object.fromEntries(Object.keys(fields).map(key =>
          [key, key === 'request_id' ? requestId : '【已隐去】'])), null, 2)
      }, payload.request_id)
      await page.setViewportSize({ width: 1440, height: 850 })
      for (const block of [input, output]) {
        await block.evaluate(el => { el.style.maxHeight = 'none' })
      }
      await input.evaluate(el => el.closest('.uiue-card').scrollIntoView({ block: 'start' }))
      await shot('credit-order-input', card('输入参数'))
      await output.evaluate(el => el.closest('.uiue-card').scrollIntoView({ block: 'start' }))
      await shot('credit-order-output', card('输出结果'))
      await page.setViewportSize(screenshotViewport)
      await drawer.getByRole('tab', { name: /表达式追踪树/ }).click()
      await expect(drawer.getByRole('tab', { name: /表达式追踪树/ })).toHaveAttribute('aria-selected', 'true')
      await expect(drawer.locator('.rule-trace-frame, .fc-steps, .flow-trace-graph, .rule-trace-section-title, .rule-trace-children').first()).toBeVisible()
      await shot('credit-order-trace')
      await drawer.getByRole('tab', { name: '调用与费用' }).click()
      const calls = drawer.getByRole('region', { name: '按执行流水查看调用与费用' })
      await expect(calls.getByRole('row').nth(1)).toBeVisible()
      await shot('credit-order-calls')
      save('credit-order', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION', traceId, orderNo: payload.request_id,
        detailViewport: { width: 1440, height: 850 }, redaction: '输入参数保留字段名与模拟订单号，其余输入值在浏览器绘制截图前遮盖。' })
      console.log('ORDER', payload.request_id, traceId, result.credit_limit, result.credit_period)
    }
    if (active('analysis') || active('lineage')) {
      await inProject('/lineage')
      const nodeType = page.locator('.query-panel .el-form-item').filter({ has: page.getByText('节点类型', { exact: true }) })
      await nodeType.locator('.el-select').click()
      await page.getByRole('option', { name: '规则', exact: true }).click()
      const start = page.locator('.query-panel .el-form-item').filter({ has: page.getByText('起点', { exact: true }) }).locator('.el-select')
      await start.click()
      await start.locator('input').fill('CREDIT_ADMISSION')
      await page.getByRole('option').filter({ hasText: /CREDIT_ADMISSION\)/ }).first().click()
      await page.getByRole('button', { name: '生成血缘图' }).click()
      await expect(page.getByRole('button', { name: '适配血缘图' })).toBeVisible()
      const downstream = page.locator('.graph-canvas .branch-node.is-downstream')
      for (let i = 0; i < 3; i++) await downstream.nth(i).click({ modifiers: ['Shift'] })
      await expect(page.locator('.graph-canvas .lf-node-selected')).toHaveCount(3)
      await page.getByRole('button', { name: '对齐与分布' }).click()
      await expect(page.locator('.el-dropdown-menu:visible').getByRole('menuitem')).toHaveCount(8)
      await expect(page.getByRole('menuitem', { name: '纵向等距' })).toBeEnabled()
      await shot('lineage')
      save('credit-lineage', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION', selectedNodes: 3 })
    }
    if (active('analysis')) {
      await inProject('/experiment')
      await row('CREDIT_LIMIT_30_70').getByRole('button', { name: '详情', exact: true }).click()
      await expect(page.locator('.el-form-item').filter({ has: page.getByText('实验编码', { exact: true }) }).locator('input').first()).toHaveValue('CREDIT_LIMIT_30_70')
      await shot('15-experiment-config')
      await tab('分流日志').click()
      const log = page.getByRole('button', { name: '详情', exact: true }).last()
      await log.click()
      const drawer = page.getByRole('dialog', { name: '分流日志详情' })
      const trace = drawer.locator('.experiment-trace-session')
      await expect(trace.locator('.experiment-routing-tree')).toBeVisible()
      await trace.evaluate(el => el.scrollIntoView({ block: 'start' }))
      await shot('experiment-trace')
      save('credit-analysis', { project: 'HENGSHUCREDIT', experiment: 'CREDIT_LIMIT_30_70' })
    }
    if (active('calls')) {
      await inProject('/datasource')
      await tab('调用日志').click()
      const log = page.getByRole('region', { name: '外数调用日志' })
      await log.getByPlaceholder('模块或规则 trace_id').fill(traceId)
      await log.getByPlaceholder('前缀筛选').fill('HS_API_COURT')
      await log.getByRole('button', { name: '查询', exact: true }).click()
      const call = log.getByRole('row').filter({ hasText: /法院失信与执行信息/ }).first()
      await expect(call).toBeVisible()
      await shot('external-call-trace')
      await call.getByRole('button', { name: '详情' }).click()
      const detail = page.getByRole('dialog', { name: 'API外数调用详情' })
      await expect(detail).toContainText(traceId)
      const chain = detail.getByRole('region', { name: '外数调用链' })
      await expect(chain).toBeVisible()
      await chain.scrollIntoViewIfNeeded()
      await expect(chain.locator('.external-call-trace-step').first()).toBeVisible()
      await detail.locator('pre').evaluateAll(elements => {
        for (const element of elements) element.textContent = '【报文内容已隐去】'
      })
      await shot('10-api-execution-trace')
      save('credit-api', { project: 'HENGSHUCREDIT', api: 'HS_API_COURT', traceId })
    }
    if (active('test')) {
      await inProject('/test')
      const picker = page.locator('.test-left .el-form-item').filter({ has: page.getByText('规则', { exact: true }) }).locator('.el-select')
      await picker.click()
      await picker.locator('input').fill('CREDIT_ADMISSION')
      await page.getByRole('option').filter({ hasText: /\bCREDIT_ADMISSION\b/ }).first().click()
      await expect(page.getByTestId('rule-test-source')).toBeVisible()
      await page.getByTestId('rule-test-source').click()
      await page.getByRole('option', { name: /修订.*已发布/ }).first().click()
      await expect(page.getByRole('button', { name: '载入样例' })).toBeEnabled({ timeout: 15000 })
      await page.locator('.test-left .param-value input:visible').evaluateAll(inputs => {
        for (const input of inputs) {
          if (input.value || input.placeholder) input.value = '【样例值已隐去】'
        }
      })
      await shot('05-rule-test')
      await inProject('/log?traceId=' + encodeURIComponent(traceId))
      await row(traceId).getByRole('button', { name: '详情', exact: true }).click()
      const drawer = page.getByRole('dialog', { name: '日志详情' })
      await expect(drawer.locator('pre').filter({ hasText: 'credit_limit' }).first()).toBeVisible()
      await drawer.getByRole('tab', { name: /表达式追踪树/ }).click()
      await expect(drawer.getByRole('tab', { name: /表达式追踪树/ })).toHaveAttribute('aria-selected', 'true')
      const steps = drawer.locator('.fc-steps:visible').first()
      await expect(steps).toBeVisible()
      await steps.evaluate(el => el.scrollIntoView({ block: 'start' }))
      await shot('05-rule-trace-tree')
      save('credit-test', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION', traceId,
        sourceDetail: '测试页展示规则与输入配置。执行步骤取自同一笔已完成进件。' })
    }
    if (active('runtime')) {
      await inProject('/log')
      await tab('运行状态').click()
      const link = page.getByRole('link', { name: '打开 Kibana Discover' })
      await expect(link).toBeVisible()
      const target = new URL(await link.getAttribute('href'), page.url())
      assert.match(target.pathname + target.hash, /\/app\/discover#\/view\/[a-z0-9_-]+-order-history$/)
      await shot('credit-runtime')
      const popup = page.waitForEvent('popup')
      await link.click()
      const search = await popup
      console.log('DISCOVER', target.origin + target.pathname + target.hash)
      await search.waitForURL(url => url.hash === target.hash || url.pathname.endsWith('/login'))
      assert.ok(search.url().includes('discover') || new URL(search.url()).pathname.endsWith('/login'))
      await search.close()
      save('credit-runtime', { destination: target.pathname + target.hash })
    }
    if (active('strategy') || active('strategy-flow')) {
      await inProject('/rule')
      await page.getByPlaceholder('规则编码', { exact: true }).fill('CREDIT_ADMISSION')
      await page.getByRole('button', { name: '查询', exact: true }).click()
      const credit = row('CREDIT_ADMISSION')
      await expect(credit).toBeVisible()
      if (active('strategy')) await shot('rules')
      await credit.getByRole('button', { name: '详情', exact: true }).click()
      await expect(page.getByRole('heading', { name: '授信准入策略', exact: true })).toBeVisible()
      await expect(page.getByTestId('view-design')).toBeVisible()
      if (active('strategy')) {
        await shot('rule-detail')
        await page.getByText('审计时间线', { exact: true }).scrollIntoViewIfNeeded()
        await shot('08-rule-release-published')
        save('credit-strategy', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION' })
      }
      await page.getByTestId('view-design').click()
      await expect(page).toHaveURL(/designer\/flow/)
      await expect(page.locator('.lf-graph svg').first()).toBeVisible()
      // 手册展示已发布策略；已有本地草稿时也从版本选择器打开生产版。
      const version = page.getByTestId('designer-version-select')
      await expect(version).toContainText(/草稿|生产|已发布/)
      if ((await version.innerText()).includes('草稿')) {
        await version.click()
        await page.getByRole('option', { name: /^生产 · / }).first().click()
        await expect(page).toHaveURL(/sourceType=VERSION/)
        await page.reload()
        await expect(version).toContainText('生产')
        await expect(page.getByTestId('designer-info')).toContainText('已加载，尚未修改')
      }
      const canvas = page.locator('.flow-canvas')
      await expect(page.locator('.zoom-input')).toContainText('100%')
      const nodes = canvas.locator('.lf-node:not(.lf-mini-map .lf-node)')
      await expect(nodes.filter({ hasText: /^开始$/ })).toBeVisible()
      await expect(nodes.filter({ hasText: /^返回$/ })).toBeVisible()
      const graphBounds = () => canvas.locator('.lf-node, .lf-edge').evaluateAll(items => {
        const boxes = items.filter(item => !item.closest('.lf-mini-map')).map(item => item.getBoundingClientRect())
        return {
          left: Math.min(...boxes.map(box => box.left)), top: Math.min(...boxes.map(box => box.top)),
          right: Math.max(...boxes.map(box => box.right)), bottom: Math.max(...boxes.map(box => box.bottom))
        }
      })
      // Capture the diagram at native scale, including the tall rows of admission checks.
      const before = await graphBounds()
      const available = await canvas.boundingBox()
      const margin = 30
      const flowViewport = {
        width: screenshotViewport.width + Math.max(0, Math.ceil(before.right + margin + 2 - available.x - available.width)),
        height: screenshotViewport.height + Math.max(0, Math.ceil(before.bottom + margin + 2 - available.y - available.height)),
      }
      await page.setViewportSize(flowViewport)
      await expect.poll(async () => {
        const box = await canvas.boundingBox()
        return box.x + box.width >= before.right + margin && box.y + box.height >= before.bottom + margin
      }).toBe(true)
      const bounds = await graphBounds()
      const visible = await canvas.boundingBox()
      const clip = { x: Math.floor(bounds.left - margin), y: Math.floor(bounds.top - margin),
        width: Math.ceil(bounds.right - bounds.left + margin * 2), height: Math.ceil(bounds.bottom - bounds.top + margin * 2) }
      assert.ok(clip.x >= visible.x && clip.y >= visible.y &&
        clip.x + clip.width <= visible.x + visible.width && clip.y + clip.height <= visible.y + visible.height,
      `Full flow outside canvas: clip=${JSON.stringify(clip)}, canvas=${JSON.stringify(visible)}`)
      await shot('credit-strategy-flow', page, { clip })
      save('credit-strategy-flow', { project: 'HENGSHUCREDIT', rule: 'CREDIT_ADMISSION', flowViewport,
        flowImage: { width: clip.width, height: clip.height, nodes: await nodes.count(), zoomPercent: 100 } })

    }
  } finally {
    await browser.close()
    fs.rmSync(stage, { recursive: true, force: true })
  }
}
const groups = ['catalog', 'modules', 'offline', 'order', 'strategy', 'strategy-flow', 'analysis', 'lineage', 'calls', 'test', 'runtime']
assert.ok(!process.argv[2] || groups.includes(process.argv[2]), 'Unknown capture group')
main().catch(error => { console.error(error.message); process.exitCode = 1 })
