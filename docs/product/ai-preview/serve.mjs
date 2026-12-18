import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { pathToFileURL } from 'node:url'
import { resolve } from 'node:path'

// 只提供预览和回调两个文件。令牌交换由浏览器直接完成，服务不记录请求地址。
export function previewServer(directory) {
  const pages = new Set(['/index.html', '/oauth-callback.html'])
  const server = createServer(async (req, res) => {
    res.setHeader('Cache-Control', 'no-store')
    res.setHeader('Referrer-Policy', 'no-referrer')
    res.setHeader('X-Content-Type-Options', 'nosniff')
    res.setHeader('X-Frame-Options', 'SAMEORIGIN')
    const path = req.url.split('?')[0]
    const file = path === '/' ? '/index.html' : path
    if (req.headers.host !== '127.0.0.1:' + server.address().port || req.method !== 'GET' || !pages.has(file)) {
      res.writeHead(404)
      res.end()
      return
    }
    try {
      const body = await readFile(new URL(file.slice(1), directory))
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      res.end(body)
    } catch {
      res.writeHead(500)
      res.end('Build the preview first.')
    }
  })
  return server
}
if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const dir = new URL('.', import.meta.url)
  const server = previewServer(dir)
  server.on('error', () => {
    console.error('Cannot start on 127.0.0.1:18761. Check the port.')
    process.exitCode = 1
  })
  server.listen(18761, '127.0.0.1', async () => {
    const url = 'http://127.0.0.1:18761/'
    console.log('Tianshu AI preview: ' + url + '  (Ctrl+C to stop)')
    if (process.argv.includes('--open') && process.platform === 'win32') {
      const { spawn } = await import('node:child_process')
      spawn('explorer.exe', [url], { windowsHide: true, stdio: 'ignore' }).on('error', () =>
        console.log('Open ' + url),
      )
    }
  })
}
