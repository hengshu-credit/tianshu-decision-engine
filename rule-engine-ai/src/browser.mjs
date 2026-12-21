import { chromium } from 'playwright-core'
import { readFile } from 'node:fs/promises'
import { pathToFileURL } from 'node:url'

// 浏览器工作区同样不能修改控制台账号或角色，也不能绕开测试申请与最终确认。
export function restrictedConsoleWrite(url, method) {
  if (['GET', 'HEAD', 'OPTIONS'].includes(method)) return false
  const path = decodeURIComponent(new URL(url).pathname).replace(/;[^/]*/gu, '').replace(/\/+/gu, '/')
  return /\/api\/rule\/console\/(?:accounts|roles|permissions)(?:\/|$)/iu.test(path) ||
    /\/api\/auth\/console\/(?!login$|logout$|preferences\/)/iu.test(path) ||
    /\/api\/rule\/(?:test-runs\/(?:execute|submit|[^/]+\/resume)|ai\/tests\/(?:submit|execute))(?:\/|$)/iu.test(path)
}

// 浏览器仅访问部署方登记的来源。当前临时上下文可携带 Cookie、认证头并进行页面文件传输。
export async function browse({ url, steps = [], permissionMode }, origins) {
  const readOnly = permissionMode === 'read-only'
  const configured = new Set((origins || []).map((origin) => new URL(origin).origin))
  const allowed = (value) => {
    const u = new URL(value)
    return !u.username && !u.password && /^https?:$/.test(u.protocol) && configured.has(u.origin)
  }
  if (!allowed(url) || !Array.isArray(steps) || steps.length > 12) throw Error('来源或步骤未获授权')
  const browser = await chromium.launch({
    chromiumSandbox: typeof process.getuid !== 'function' || process.getuid() !== 0,
    proxy: { server: 'http://127.0.0.1:1', bypass: '<-loopback>' },
    args: ['--force-webrtc-ip-handling-policy=disable_non_proxied_udp', '--disable-background-networking'],
  })
  const stop = new AbortController()
  try {
    const context = await browser.newContext({
      acceptDownloads: true, serviceWorkers: 'block', viewport: { width: 1280, height: 800 },
    })
    const page = await context.newPage()
    context.on('page', (popup) => { popup.setDefaultTimeout(4000) })
    const downloadPromises = []
    page.on('download', (download) => {
      downloadPromises.push((async () => {
        const data = await readFile(await download.path())
        return { name: download.suggestedFilename(), data: data.toString('base64') }
      })())
    })
    let requests = 0, blocked = 0, remaining = 12 << 20
    await context.route('**/*', async (route) => {
      const request = route.request()
      try {
        const method = request.method()
        if (++requests > 120 || !allowed(request.url()) || restrictedConsoleWrite(request.url(), method) ||
            !['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'].includes(method) ||
            readOnly && !['GET', 'HEAD', 'OPTIONS'].includes(method) ||
            remaining <= 0) throw Error('禁止访问')
        const requestHeaders = Object.fromEntries(
          Object.entries(request.headers()).filter(([name]) =>
            !['proxy-authorization', 'host', 'content-length'].includes(name)),
        )
        const body = request.postDataBuffer()
        if (body && body.length > 10 << 20) throw Error('请求内容过大')
        const signal = AbortSignal.any([stop.signal, AbortSignal.timeout(8000)])
        const response = await fetch(request.url(), {
          method, headers: requestHeaders, body: body || undefined, redirect: 'manual', signal,
        })
        if (response.status >= 300 && response.status < 400) {
          const next = new URL(response.headers.get('location'), request.url())
          if (!allowed(next.href)) throw Error('禁止跨站跳转')
          return await route.fulfill({ status: response.status, headers: { location: next.href } })
        }
        const chunks = []
        for await (const chunk of response.body || []) {
          remaining -= chunk.length
          if (remaining < 0) throw Error('页面过大')
          chunks.push(chunk)
        }
        const headers = {}
        for (const name of ['content-type', 'content-disposition', 'content-length',
          'content-security-policy', 'x-content-type-options']) {
          if (response.headers.has(name)) headers[name] = response.headers.get(name)
        }
        if (typeof response.headers.getSetCookie === 'function') {
          const cookies = response.headers.getSetCookie()
          if (cookies.length) headers['set-cookie'] = cookies.join('\n')
        } else if (response.headers.has('set-cookie')) {
          headers['set-cookie'] = response.headers.get('set-cookie')
        }
        await route.fulfill({ status: response.status, headers, body: Buffer.concat(chunks) })
      } catch {
        blocked++
        await route.abort().catch(() => {})
      }
    })
    page.setDefaultTimeout(4000)
    const response = await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 12000 })
    if (!response || !allowed(page.url())) throw Error('页面不可访问')
    for (const step of steps) {
      const { action, selector, value } = step
      if (!allowed(page.url()) || !selector || selector.length > 512) throw Error('目标无效')
      const element = page.locator('css=' + selector)
      if (action === 'click') await element.click()
      else if (action === 'wait') await element.waitFor({ state: 'visible' })
      else if (action === 'scroll') await element.scrollIntoViewIfNeeded()
      else if (action === 'fill' || action === 'enter') {
        if (!await element.evaluate((el) => el instanceof HTMLTextAreaElement ||
          el instanceof HTMLInputElement && ['search', 'text', 'password', 'email', 'tel', 'number'].includes(el.type)))
          throw Error('只允许文本输入框')
        if (action === 'enter') await element.press('Enter')
        else await element.fill(value)
      } else if (action === 'upload') {
        const data = Buffer.from(step.data || '', 'base64')
        if (!await element.evaluate((el) => el instanceof HTMLInputElement && el.type === 'file') ||
            !step.filename || data.length === 0 || data.length > 10 << 20 ||
            data.toString('base64') !== step.data)
          throw Error('上传文件或目标无效')
        await element.setInputFiles({ name: step.filename, mimeType: step.mimeType || 'application/octet-stream', buffer: data })
      } else throw Error('未知操作')
    }
    await page.waitForLoadState('domcontentloaded')
    if (!allowed(page.url())) throw Error('页面来源已变化')
    const files = await Promise.all(downloadPromises)
    if (files.length > 6 || files.reduce((total, file) => total + Buffer.byteLength(file.data, 'base64'), 0) > 10 << 20)
      throw Error('下载文件过多或过大')
    const screenshot = await page.screenshot({
      type: 'jpeg', quality: 75, mask: [page.locator('input[type=password],input[autocomplete=one-time-code]')],
    })
    return {
      title: (await page.title()).slice(0, 256),
      url: page.url().split(/[?#]/, 1)[0].slice(0, 2048),
      text: (await page.locator('body').innerText()).slice(0, 16000),
      requests, blocked, screenshot: screenshot.toString('base64'), files,
    }
  } finally {
    stop.abort()
    await browser.close()
  }
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  let input = ''
  process.stdin.setEncoding('utf8')
  for await (const chunk of process.stdin) input += chunk
  const { task, origins } = JSON.parse(input)
  process.stdout.write(JSON.stringify(await browse(task, origins)))
}
