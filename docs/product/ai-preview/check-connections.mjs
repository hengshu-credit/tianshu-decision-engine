import { createRequire } from 'node:module'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'

const require = createRequire(new URL('../../../rule-engine-web/package.json', import.meta.url))
const { chromium } = require('playwright')
const { zipSync, strToU8 } = require('fflate')
const skillText =
  '---\nname: trace-review\ndescription: 核对执行记录和来源\nmetadata:\n  version: "2.0"\n---\n读取授权范围内的执行记录。'
const zip = zipSync({
  'trace-review/SKILL.md': strToU8(skillText),
  'trace-review/scripts/unused.txt': strToU8('unused'),
})
const calls = [],
  errors = []
const server = createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', 'null')
  res.setHeader(
    'Access-Control-Allow-Headers',
    'content-type, authorization, mcp-protocol-version, mcp-session-id',
  )
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS, DELETE')
  res.setHeader('Access-Control-Expose-Headers', 'Mcp-Session-Id')
  if (req.method === 'OPTIONS') {
    res.writeHead(204)
    res.end()
    return
  }
  res.setHeader('Content-Type', 'application/json')
  if (req.url === '/skill.zip') {
    calls.push('skill')
    res.end(zip)
    return
  }
  if (req.url === '/v1/models') {
    calls.push('models')
    if (req.headers.authorization !== 'Bearer temporary-test') errors.push('模型认证不匹配')
    res.end(JSON.stringify({ data: [{ id: 'risk-chat' }, { id: 'risk-reasoner' }] }))
    return
  }
  if (req.url === '/api/tags') {
    calls.push('tags')
    res.end(JSON.stringify({ models: [{ name: 'local:8b' }] }))
    return
  }
  if (!['/mcp', '/mcp-2'].includes(req.url)) {
    errors.push('非预期请求')
    res.writeHead(404)
    res.end()
    return
  }
  if (req.method === 'DELETE') {
    calls.push('close')
    res.writeHead(204)
    res.end()
    return
  }
  let raw = ''
  for await (const chunk of req) raw += chunk
  const { id, method, params } = JSON.parse(raw)
  calls.push(method)
  if (req.url === '/mcp-2' && req.headers.authorization !== 'Bearer demo-token') errors.push('MCP 认证失败')
  if (req.url === '/mcp' && req.headers.authorization) errors.push('跨服务凭据混用')
  const reply = (result) => JSON.stringify({ jsonrpc: '2.0', id, result })
  if (method === 'initialize') {
    res.setHeader('Mcp-Session-Id', 'isolated-session')
    res.end(
      reply({
        protocolVersion: '2025-06-18',
        capabilities: { tools: {} },
        serverInfo: { name: 'preview', version: '1.0' },
      }),
    )
    return
  }
  if (req.headers['mcp-session-id'] !== 'isolated-session' || req.headers['mcp-protocol-version'] !== '2025-06-18')
    errors.push('会话或协议版本丢失')
  if (method === 'notifications/initialized') {
    res.writeHead(202)
    res.end()
    return
  }
  if (method !== 'tools/list') {
    errors.push('非预期调用')
    res.writeHead(400)
    res.end()
    return
  }
  const tool = (name) => ({ name, inputSchema: { type: 'object' } })
  if (!params.cursor) {
    res.end(reply({ tools: [tool('rule.lookup')], nextCursor: 'more' }))
    return
  }
  res.setHeader('Content-Type', 'text/event-stream')
  res.end('event: message\r\ndata: ' + reply({ tools: [tool('trace.inspect')] }) + '\r\n\r\n')
})
await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve))
const base = 'http://127.0.0.1:' + server.address().port
let browser
try {
  browser = await chromium.launch({ headless: true })
  const page = await browser.newPage({ viewport: { width: 1366, height: 900 } })
  page.setDefaultTimeout(6500)
  page.on('pageerror', (e) => errors.push(e.message))
  page.on('console', (e) => {
    if (['error', 'warning'].includes(e.type())) errors.push(e.text().slice(0, 180))
  })
  page.on('request', (r) => {
    if (/^https?:/.test(r.url()) && new URL(r.url()).origin !== base) errors.push('第三方请求')
  })
  await page.goto(new URL('../../../output/ai-preview/index.html', import.meta.url).href)
  const d = page.locator('dialog.config-dialog')
  const click = async (name) => page.getByRole('button', { name, exact: true }).first().click()
  const within = async (name) => d.getByRole('button', { name, exact: true }).first().click()
  const field = (label) => d.getByLabel(label, { exact: true })
  const visible = async (text) => d.getByText(text, { exact: false }).first().waitFor()
  const name = field('连接名称')
  const url = d.locator('input[type=url]')
  const pw = d.locator('input[type=password]')
  const pick = page.getByRole('button', { name: '选择模型', exact: true })
  const effort = page.getByRole('button', { name: '思考强度', exact: true })
  await click('AI 工作台')
  assert.equal(await pick.innerText(), 'deepseek-flash')
  assert.match(await effort.innerText(), /低/)
  assert.equal(await page.locator('.ts-provider').count(), 0)
  await pick.click()
  const ds = page.getByRole('group', { name: 'DeepSeek', exact: true })
  assert.deepEqual(await ds.getByRole('option').allTextContents(), ['deepseek-flash', 'deepseek-v4-pro'])
  await ds.getByRole('option', { name: 'deepseek-v4-pro' }).click()
  assert.equal(await pick.innerText(), 'deepseek-v4-pro')
  await effort.click()
  await page.getByRole('option', { name: '最高', exact: true }).click()
  assert.match(await effort.innerText(), /最高/)
  await click('配置助手')
  await within('对话模型')
  await within('添加连接')
  await name.fill('研发模型')
  await url.fill(base + '/v1/')
  await pw.fill('temporary-test')
  await within('获取模型列表')
  await visible('已获取 2 个模型')
  assert.equal(await pw.inputValue(), '')
  await field('risk-chat').check()
  await field('risk-reasoner').check()
  await d.getByText('高级参数', { exact: true }).click()
  await field('温度（temperature）').fill('0.2')
  await field('最大输出 Token').fill('4096')
  await within('保存连接')
  await visible('研发模型 已保存')
  await d.locator('article').filter({ hasText: '研发模型' }).getByText('编辑', { exact: true }).click()
  assert.equal(await pw.inputValue(), '')
  await d.getByText('高级参数', { exact: true }).click()
  assert.equal(await field('最大输出 Token').inputValue(), '4096')
  await within('返回列表')
  await field('当前对话模型').selectOption({ label: 'risk-reasoner' })
  await within('完成')
  assert.equal(await pick.innerText(), 'risk-reasoner')
  await pick.click()
  assert.equal(await page.getByRole('group', { name: '研发模型' }).getByRole('option', { selected: true }).innerText(), 'risk-reasoner')
  await page.keyboard.press('Escape')
  await click('配置助手')
  await within('添加连接')
  await field('供应商 / 接口类型').selectOption('ollama')
  await url.fill(base)
  await within('获取模型列表')
  await field('local:8b').check()
  await field('手动输入模型 ID').fill('Private-Model:16B')
  await within('添加模型')
  await within('保存连接')
  await visible('Ollama 已保存')
  await d.getByRole('switch', { name: '启用 研发模型' }).click()
  assert.equal(await pick.innerText(), 'deepseek-flash')
  await d.getByRole('switch', { name: '启用 研发模型' }).click()
  assert.equal(await field('当前对话模型').locator('option').count(), 9)
  console.log('PASS: model discovery, selection, manual model, switching and fallback')
  await within('MCP')
  for (const [i, address] of ['/mcp', '/mcp-2'].entries()) {
    await within('添加 MCP')
    await name.fill('本地服务' + i)
    await url.fill(base + address)
    if (i) {
      await field('认证方式').selectOption('bearer')
      await pw.fill('demo-token')
    }
    await within('测试连接并发现工具')
    await visible('连接成功')
    await visible('trace.inspect')
    await within('保存服务')
    await visible('本地服务' + i + ' 已保存')
  }
  await field('启用 本地服务0').uncheck()
  assert.ok(await field('启用 本地服务1').isChecked())
  await d.locator('article').filter({ hasText: '本地服务1' }).getByText('编辑', { exact: true }).click()
  assert.equal(await pw.inputValue(), '')
  await name.fill('检索服务')
  await within('保存服务')
  await visible('检索服务 已保存')
  await d.locator('article').filter({ hasText: '检索服务' }).getByText('移除', { exact: true }).click()
  await within('确认移除')
  assert.equal(await field('启用 检索服务').count(), 0)
  await within('添加 MCP')
  await name.fill('本机进程')
  await field('传输方式').selectOption('stdio')
  await field('启动程序').fill('node')
  await d.locator('textarea').fill('example.mjs\n--demo')
  await within('保存启动配置')
  await visible('待运行时接入')
  assert.equal(calls.filter((m) => m === 'tools/list').length, 4)
  assert.equal(calls.filter((m) => m === 'close').length, 2)
  assert(!calls.includes('tools/call'))
  console.log('PASS: two loopback MCP endpoints, protocol negotiation, paging, JSON + SSE, stdio config only')
  await within('Skills')
  await within('安装外部 Skill')
  await field('技能文件').setInputFiles({
    name: 'SKILL.md',
    mimeType: 'text/markdown',
    buffer: Buffer.from('invalid'),
  })
  await visible('SKILL.md 需要 YAML')
  await field('技能文件').setInputFiles({
    name: 'SKILL.md',
    mimeType: 'text/markdown',
    buffer: Buffer.from(skillText),
  })
  await visible('核对执行记录和来源')
  await field('技能文件').setInputFiles({
    name: 'trace.zip',
    mimeType: 'application/zip',
    buffer: Buffer.from(zip),
  })
  await visible('核对执行记录和来源')
  assert.ok(await d.getByRole('button', { name: '确认安装' }).isDisabled())
  await d.getByRole('checkbox').check()
  await within('确认安装')
  await visible('已安装 trace-review')
  await within('安装外部 Skill')
  await within('链接安装')
  await field('技能来源地址').fill(base + '/skill.zip')
  await within('读取技能')
  await visible('已安装同名技能')
  await within('粘贴内容')
  await within('填入示例')
  await within('解析内容')
  await d.getByRole('checkbox').check()
  await within('确认安装')
  await visible('已安装 release-review')
  await d.locator('article').filter({ hasText: 'trace-review' }).getByText('用于对话').click()
  assert.equal(await page.getByLabel('外部技能').inputValue(), 'trace-review')
  await page.locator('.inputBox textarea').fill('解释当前节点')
  await click('发送')
  await page.locator('.skill-ref').filter({ hasText: '引用 /trace-review' }).first().waitFor()
  await click('配置助手')
  await field('启用 trace-review').uncheck()
  assert.equal(await page.locator('.skill-picker').inputValue(), '')
  await d.locator('article').filter({ hasText: 'trace-review' }).getByText('卸载', { exact: true }).click()
  await within('确认卸载')
  await visible('trace-review 已移除')
  assert.equal(await d.locator('article').filter({ hasText: 'trace-review' }).count(), 0)
  console.log('PASS: local ZIP, remote ZIP, duplicate rejection, paste, use, disable, uninstall')
  for (const width of [1440, 780, 390, 360]) {
    await page.setViewportSize({ width, height: 760 })
    for (const tab of ['Skills', 'MCP', '对话模型']) {
      await within(tab)
      const check = async () =>
        assert.equal(await d.locator(':scope > section').evaluate((n) => n.scrollWidth - n.clientWidth), 0)
      await check()
      await within(tab === 'Skills' ? '安装外部 Skill' : tab === 'MCP' ? '添加 MCP' : '添加连接')
      await check()
      await within('取消')
    }
  }
  const state = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage, document.body.innerHTML]))
  assert(!state.includes('temporary-test') && !state.includes('demo-token'))
  assert.deepEqual(errors, [])
  console.log('PASS: desktop and mobile, no secret retention in DOM or browser storage')
} finally {
  await browser?.close()
  server.closeAllConnections()
  await new Promise((resolve) => server.close(resolve))
}
