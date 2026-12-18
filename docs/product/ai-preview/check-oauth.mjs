import { createRequire } from 'node:module'
import { createServer } from 'node:http'
import { createHash } from 'node:crypto'
import assert from 'node:assert/strict'
import { previewServer } from './serve.mjs'
import { verifyCallback, callbackURL } from './oauth.mjs'

const require = createRequire(new URL('../../../rule-engine-web/package.json', import.meta.url))
const { chromium } = require('playwright')
const root = new URL('../../../output/ai-preview/', import.meta.url)
const start = (server) =>
  new Promise((resolve, reject) =>
    server
      .once('error', reject)
      .listen(0, '127.0.0.1', () => resolve('http://127.0.0.1:' + server.address().port)),
  )
const preview = previewServer(root)
const app = await start(preview)
const callback = callbackURL(app + '/')
let challenge,
  tokenCalls = 0,
  tools = 0
const issues = []
const service = createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', app)
  res.setHeader('Access-Control-Allow-Headers', 'content-type,authorization,mcp-protocol-version')
  res.setHeader('Cache-Control', 'no-store')
  if (req.method === 'OPTIONS') {
    res.writeHead(204)
    res.end()
    return
  }
  const url = new URL(req.url, issuer)
  const respond = (value) => {
    res.setHeader('Content-Type', 'application/json')
    res.end(JSON.stringify(value))
  }
  try {
    if (url.pathname === '/.well-known/oauth-protected-resource/mcp')
      return respond({
        resource: issuer + '/mcp',
        authorization_servers: [issuer],
        scopes_supported: ['tools:read'],
      })
    if (url.pathname === '/.well-known/oauth-authorization-server')
      return respond({
        issuer,
        authorization_endpoint: issuer + '/authorize',
        token_endpoint: issuer + '/token',
        code_challenge_methods_supported: ['S256'],
        authorization_response_iss_parameter_supported: true,
        response_types_supported: ['code'],
      })
    if (url.pathname === '/authorize') {
      const p = url.searchParams
      assert.equal(p.get('client_id'), 'demo-client')
      assert.equal(p.get('resource'), issuer + '/mcp')
      assert.equal(p.get('response_type'), 'code')
      assert.equal(p.get('scope'), 'tools:read')
      assert.equal(p.get('code_challenge_method'), 'S256')
      assert.equal(p.get('redirect_uri'), callback)
      challenge = p.get('code_challenge')
      assert.match(challenge, /^[a-zA-Z0-9_-]{43}$/)
      const redirect = new URL(callback)
      redirect.search = new URLSearchParams({ state: p.get('state'), iss: issuer })
      const success = new URL(redirect),
        refuse = new URL(redirect),
        mismatch = new URL(redirect)
      success.searchParams.set('code', 'demo-authorized')
      refuse.searchParams.set('error', 'access_denied')
      mismatch.searchParams.set('code', 'demo-invalid')
      mismatch.searchParams.set('iss', issuer + '/wrong')
      res.setHeader('content-type', 'text/html; charset=UTF-8')
      res.end(
        '<a href="' +
          success.href +
          '">允许访问</a> <a href="' +
          refuse.href +
          '">拒绝访问</a> <a href="' +
          mismatch.href +
          '">签发方不匹配</a>',
      )
      return
    }
    let text = ''
    for await (const chunk of req) text += chunk
    if (url.pathname === '/token') {
      tokenCalls++
      const p = new URLSearchParams(text)
      assert.equal(p.get('code'), 'demo-authorized')
      assert.equal(p.get('client_id'), 'demo-client')
      assert.equal(p.get('resource'), issuer + '/mcp')
      assert.equal(p.get('grant_type'), 'authorization_code')
      assert.equal(p.get('redirect_uri'), callback)
      assert.equal(createHash('sha256').update(p.get('code_verifier')).digest('base64url'), challenge)
      return respond({ token_type: 'Bearer', access_token: 'test-only-token', expires_in: 120 })
    }
    if (url.pathname === '/mcp') {
      assert.equal(req.headers.authorization, 'Bearer test-only-token')
      const { id, method } = JSON.parse(text)
      if (method === 'initialize')
        return respond({
          jsonrpc: '2.0',
          id,
          result: { protocolVersion: '2025-11-25', capabilities: { tools: {} } },
        })
      if (method === 'notifications/initialized') {
        res.writeHead(202)
        res.end()
        return
      }
      assert.equal(method, 'tools/list')
      tools++
      return respond({ jsonrpc: '2.0', id, result: { tools: [{ name: 'lookup.review' }] } })
    }
    res.writeHead(404)
    res.end()
  } catch (e) {
    issues.push(e.message)
    res.writeHead(400)
    res.end()
  }
})
const issuer = await start(service)
let browser
try {
  const transaction = { state: 'abc', issuer, requireIssuer: true }
  assert.throws(() => verifyCallback({ state: 'wrong', iss: issuer, code: 'any' }, transaction), /校验失败/)
  assert.throws(() => verifyCallback({ state: 'abc', code: 'any' }, transaction), /签发方/)
  assert.throws(() => verifyCallback({ state: 'abc', iss: issuer, invalid: true }, transaction), /校验失败/)
  browser = await chromium.launch({ headless: true })
  const page = await browser.newPage()
  page.setDefaultTimeout(7000)
  page.on('pageerror', (e) => issues.push(e.message))
  async function editor() {
    const press = async (name) => page.getByRole('button', { name, exact: true }).click()
    await press('配置助手')
    await press('MCP')
    await press('添加 MCP')
    await page.getByLabel('连接名称').fill('单点授权服务')
    await page.getByLabel('MCP 服务地址').fill(issuer + '/mcp')
    await page.getByLabel('认证方式').selectOption('oauth')
    await page.getByLabel('Client ID').fill('demo-client')
    await page.getByLabel('权限范围（Scope）').fill('tools:read')
  }
  await page.goto(new URL('index.html', root).href)
  await editor()
  assert.ok(await page.getByText('授权并发现工具', { exact: true }).isDisabled())
  await page.getByText('保存服务', { exact: true }).click()
  await page.getByText('单点授权服务 已保存').waitFor()
  await page.goto(app)
  await editor()
  assert.equal(await page.locator('.oauth-uri').innerText(), callback)
  await page.getByRole('button', { name: '发现授权服务' }).click()
  await page.getByText('请核对授权服务').waitFor()
  for (const [button, result] of [
    ['拒绝访问', '授权被拒绝'],
    ['签发方不匹配', '回调签发方不匹配'],
    ['允许访问', 'lookup.review'],
  ]) {
    const popupEvent = page.context().waitForEvent('page', { timeout: 7500 })
    await page.getByText('授权并发现工具', { exact: true }).click()
    const popup = await popupEvent
    await popup.getByText(button, { exact: true }).click({ timeout: 6500 })
    await page.getByText(result, { exact: false }).first().waitFor()
  }
  await page.getByText('保存服务', { exact: true }).click()
  await page.getByText('单点授权服务 已保存').waitFor()
  assert.equal(tokenCalls, 1)
  assert.equal(tools, 1)
  const artifacts = await page.evaluate(() =>
    JSON.stringify([sessionStorage, localStorage, document.body.innerHTML, location.href]),
  )
  assert.ok(!artifacts.includes('test-only-token') && !artifacts.includes('demo-authorized'))
  assert.deepEqual(issues, [])
  console.log(
    'PASS: file configuration, authorization server discovery, PKCE verifier, state, issuer, denial, access token and MCP tools/list',
  )
} finally {
  await browser?.close()
  for (const server of [preview, service]) {
    server.closeAllConnections()
    await new Promise((resolve) => server.close(resolve))
  }
}
