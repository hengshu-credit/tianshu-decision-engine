import { chromium } from 'playwright-core'
import { pathToFileURL } from 'node:url'

// 浏览器没有直连通道。仅转发当前任务指定来源的公开 GET，不转发浏览器 Cookie、认证头或表单。
export async function browse({ url, steps = [] }, origins) {
  const target = new URL(url)
  const allowed = (value) => {
    const u = new URL(value)
    return !u.username && !u.password && /^https?:$/.test(u.protocol) && u.origin === target.origin &&
      origins.some((origin) => new URL(origin).origin === u.origin)
  }
  if (!allowed(url) || !Array.isArray(steps) || steps.length > 12) throw Error('来源或步骤未获授权')
  const browser = await chromium.launch({
    chromiumSandbox: true,
    proxy: { server: 'http://127.0.0.1:1', bypass: '<-loopback>' },
    args: ['--force-webrtc-ip-handling-policy=disable_non_proxied_udp', '--disable-background-networking'],
  })
  const stop = new AbortController()
  try {
    const context = await browser.newContext({
      acceptDownloads: false, serviceWorkers: 'block', viewport: { width: 1280, height: 800 },
    })
    const page = await context.newPage()
    context.on('page', (popup) => { if (popup !== page) void popup.close().catch(() => {}) })
    await context.routeWebSocket(/.*/, (socket) => socket.close())
    let requests = 0, blocked = 0, remaining = 12 << 20
    await context.route('**/*', async (route) => {
      const request = route.request()
      try {
        const method = request.method()
        if (++requests > 120 || !allowed(request.url()) ||
            !['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'].includes(method) ||
            request.frame() !== page.mainFrame() || remaining <= 0) throw Error('禁止访问')
        const requestHeaders = Object.fromEntries(
          Object.entries(request.headers()).filter(([name]) =>
            !['cookie', 'authorization', 'proxy-authorization', 'host', 'content-length'].includes(name)),
        )
        const contentType = requestHeaders['content-type']?.toLowerCase() || ''
        if (contentType.includes('multipart/form-data') || contentType.includes('application/octet-stream'))
          throw Error('禁止文件传输')
        const body = request.postDataBuffer()
        if (body && body.length > 1 << 20) throw Error('请求内容过大')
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
        for (const name of ['content-type', 'content-security-policy', 'x-content-type-options']) {
          if (response.headers.has(name)) headers[name] = response.headers.get(name)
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
    for (const { action, selector, value } of steps) {
      if (!allowed(page.url()) || !selector || selector.length > 512) throw Error('目标无效')
      const element = page.locator('css=' + selector)
      if (action === 'click') await element.click()
      else if (action === 'wait') await element.waitFor({ state: 'visible' })
      else if (action === 'scroll') await element.scrollIntoViewIfNeeded()
      else if (action === 'fill' || action === 'enter') {
        if (!await element.evaluate((el) =>
          el instanceof HTMLTextAreaElement || (el instanceof HTMLInputElement && ['search', 'text'].includes(el.type))))
          throw Error('只允许普通文本框')
        if (action === 'enter') await element.press('Enter')
        else await element.fill(value)
      } else throw Error('未知操作')
    }
    await page.waitForLoadState('domcontentloaded')
    if (!allowed(page.url())) throw Error('页面来源已变化')
    const screenshot = await page.screenshot({
      type: 'jpeg', quality: 75, mask: [page.locator('input[type=password],input[autocomplete=one-time-code]')],
    })
    return {
      title: (await page.title()).slice(0, 256),
      url: page.url().split(/[?#]/, 1)[0].slice(0, 2048),
      text: (await page.locator('body').innerText()).slice(0, 16000),
      requests, blocked, screenshot: screenshot.toString('base64'),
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
