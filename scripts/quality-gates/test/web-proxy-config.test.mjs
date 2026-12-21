import test from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const topologies = ['docker-compose.server.yml', 'docker-compose.full.yml', 'docker-compose.yml']

test('三个 web 入口都渲染客户端地址配置，并保留 Nginx 运行时变量', () => {
  for (const topology of topologies) {
    for (const proxy of ['', '192.0.2.10']) {
      const header = proxy ? 'X-Forwarded-For' : ''
      const json = execFileSync('docker', ['compose', '--project-name', 'tianshu-web-proxy-config',
        '--env-file', '.env.client.example', '--env-file', '.env.server.example',
        '-f', 'docker/' + topology, 'config', '--format', 'json'], {
        cwd: root, encoding: 'utf8', env: { ...process.env, WEB_TRUSTED_PROXY: proxy, WEB_REAL_IP_HEADER: header },
      })
      const { environment, volumes } = JSON.parse(json).services.web
      assert.equal(environment.WEB_TRUSTED_PROXY, proxy || 'unix:', topology)
      assert.equal(environment.WEB_REAL_IP_HEADER, header || 'X-Real-IP', topology)
      const filter = new RegExp(environment.NGINX_ENVSUBST_FILTER)
      assert.ok(filter.test('WEB_TRUSTED_PROXY') && filter.test('WEB_REAL_IP_HEADER'), topology)
      assert.ok(!filter.test('remote_addr') && !filter.test('scheme'), topology)
      const config = volumes.find(volume => volume.target === '/etc/nginx/templates/default.conf.template')
      assert.match(config?.source ?? '', /[/\\]nginx[/\\]default\.conf$/, topology)
    }
  }
})

test('所有 Nginx server 入口都保留 Office Viewer WebSocket 升级头', () => {
  const nginx = readFileSync(new URL('../../../docker/nginx/default.conf', import.meta.url), 'utf8')
  const proxy = readFileSync(new URL('../../../docker/nginx/proxy.conf', import.meta.url), 'utf8')
  assert.match(nginx, /location \/api\/rule\/ai\/[\s\S]*?proxy_set_header Upgrade \$http_upgrade;/)
  assert.match(nginx, /location \/api\/rule\/ai\/[\s\S]*?proxy_set_header Connection \$ai_connection;/)
  assert.match(proxy, /proxy_set_header Upgrade \$http_upgrade;/)
  assert.match(proxy, /proxy_set_header Connection \$ai_connection;/)
})

test('dsh 原生页面转发保留外部 Host 端口', () => {
  const nginx = readFileSync(new URL('../../../docker/nginx/default.conf', import.meta.url), 'utf8')
  assert.match(nginx, /location ~ \^\/dsh-native\/[^\n]*\?<dsh_path>[^}]*proxy_set_header Host \$http_host;/)
})

test('DSH 登录回调直接返回独立页面，授权码转发保留 Host 和查询串且不记访问日志', () => {
  const nginx = readFileSync(new URL('../../../docker/nginx/default.conf', import.meta.url), 'utf8')
  const page = nginx.match(/location = \/oauth\/callback \{([^}]+)\}/)?.[1] ?? ''
  assert.match(page, /try_files \/oauth\/callback\/index\.html =404;/)
  assert.match(page, /access_log off;/)
  const routes = nginx.split('location ~ ^/dsh-native/')
  // Nginx 按顺序选中第一个匹配的正则 location，通用转发不能抢先匹配授权回调。
  const callback = routes[1]?.split('}')[0] ?? ''
  assert.ok(callback.startsWith('(?<dsh_port>1876[0-9])/oauth/callback$'))
  assert.match(callback, /access_log off;/)
  assert.match(callback, /proxy_set_header Host \$http_host;/)
  assert.match(callback, /proxy_pass http:\/\/server:\$dsh_port\/oauth\/callback\$is_args\$args;/)
})
