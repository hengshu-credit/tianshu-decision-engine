import createViteConfig from '../../../vite.config.mjs'

describe('离线 API 文档的本地联调', () => {
  const { server } = createViteConfig({ command: 'serve', mode: 'development' })
  const originPolicy = (url, origin) => {
    const done = vi.fn()
    server.cors({ url, method: 'OPTIONS', headers: { origin } }, done)
    return done.mock.calls[0][1].origin
  }

  test('仅让本地文档的项目接口预检透传到后端，其他路径保持 Vite 默认策略', () => {
    for (const path of ['auth/token', 'sync/execute/R', 'openapi/R?key=a', 'runtime/experiment/execute/E',
      'runtime/executions/root/result', 'runtime/executions/root/resume', 'runtime/external-calls/id']) {
      expect(originPolicy('/api/rule/' + path, 'null')).toBe(false)
    }
    for (const path of ['/api/auth/console/me', '/api/rule/project/list', '/api/rule/sync/all', '/src/main.js']) {
      expect(originPolicy(path, 'null').test('null')).toBe(false)
    }
    const origin = originPolicy('/api/rule/auth/token', 'https://other.example')
    expect(origin.test('https://other.example')).toBe(false)
    expect(origin.test('http://localhost:9090')).toBe(true)
  })

  test('只代理就绪探针，读取无需 cookie，其他来源没有额外跨域授权', () => {
    const key = Object.keys(server.proxy).find(key => key.includes('actuator'))
    expect(new RegExp(key).test('/actuator/health/readiness')).toBe(true)
    expect(new RegExp(key).test('/actuator/env')).toBe(false)
    const proxy = { on: vi.fn() }
    server.proxy[key].configure(proxy)
    const handle = proxy.on.mock.calls[0][1]
    for (const origin of ['null', 'https://other.example']) {
      const response = { headers: {} }
      handle(response, { method: 'GET', headers: { origin } })
      expect(response.headers['access-control-allow-origin']).toBe(origin === 'null' ? 'null' : undefined)
      expect(response.headers['access-control-allow-credentials']).toBeUndefined()
    }
  })
})
