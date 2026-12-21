import { describe, expect, it } from 'vitest'
import createViteConfig from '../../vite.config.mjs'

it('DSH 根地址仅在浏览器顶层导航时进入天枢独立窗口，原生请求保持原样', () => {
  const config = createViteConfig({ mode: 'development', command: 'serve' })
  const prefix = Object.keys(config.server.proxy).find(key => key.startsWith('/dsh-native/'))
  const entry = config.plugins.find(plugin => plugin.name === 'dsh-entry')
  const use = vi.fn()
  entry.configureServer({ middlewares: { use } })
  const handle = use.mock.calls[0][0]
  const url = prefix + '/?token=fixture'
  const response = { writeHead: vi.fn(), end: vi.fn() }
  const next = vi.fn()
  handle({ method: 'GET', url, headers: { 'sec-fetch-dest': 'document' } }, response, next)
  expect(response.writeHead).toHaveBeenCalledWith(302, {
    Location: '/#/ai?standalone=1', 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer',
  })
  expect(response.end).toHaveBeenCalledOnce()
  expect(next).not.toHaveBeenCalled()
  for (const [path, dest] of [[url, 'iframe'], [prefix + '/', 'empty'], [prefix + '/oauth/callback?code=x', 'document'],
    [prefix + '/assets/a.js', 'script'], ['/dsh-native/invalid/', 'document']]) {
    const req = { method: 'GET', url: path, headers: { 'sec-fetch-dest': dest } }
    next.mockClear()
    handle(req, response, next)
    expect(next).toHaveBeenCalledOnce()
    expect(req.url).toBe(path)
  }
  expect(response.writeHead).toHaveBeenCalledOnce()
  expect(config.server.proxy[prefix].rewrite(url)).toBe('/?token=fixture')
})

describe('Vite AMD 兼容配置', () => {
  it('生产构建和开发依赖预构建都禁用 UMD 的 AMD 分支', () => {
    const viteConfig = createViteConfig({ mode: 'production', command: 'build' })
    const { 'import.meta.env.TIANSHU_MAP_ASSETS': assets, ...defines } = viteConfig.define
    expect(defines).toEqual({ 'define.amd': 'false' })
    const urls = JSON.parse(assets)
    expect(urls['/maps/dashboard-world.geojson']).toMatch(/^\/assets\/dashboard-world-[a-f0-9]{16}\.json$/)
    expect(urls['/maps/dashboard-china-ADM1.geojson']).toMatch(/^\/assets\/dashboard-china-ADM1-[a-f0-9]{16}\.json$/)
    expect(
      viteConfig.optimizeDeps?.rolldownOptions?.transform?.define
    ).toEqual({ 'define.amd': 'false' })
  })

  it('开发模式会一起预构建 LogicFlow 依赖并刷新过期缓存', () => {
    const viteConfig = createViteConfig({ mode: 'development', command: 'serve' })

    expect(viteConfig.optimizeDeps?.force).toBe(true)
    expect(viteConfig.optimizeDeps?.include).toEqual([
      '@logicflow/core',
      '@logicflow/extension',
      '@logicflow/layout/es/dagre/index.js',
    ])
  })
})
