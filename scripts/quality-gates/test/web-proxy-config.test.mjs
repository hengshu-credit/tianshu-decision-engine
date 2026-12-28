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
  assert.ok(callback.startsWith('(?<dsh_port>[1-9][0-9][0-9][0-9][0-9]?)/oauth/callback$'))
  assert.match(callback, /access_log off;/)
  assert.match(callback, /proxy_set_header Host \$http_host;/)
  assert.match(callback, /proxy_pass http:\/\/\$dsh_target\/oauth\/callback\$is_args\$args;/)
})

test('Harness 回调、普通资源和 WebSocket 先通过 AI 的同一会话上游确认进程端口', () => {
  const nginx = readFileSync(new URL('../../../docker/nginx/default.conf', import.meta.url), 'utf8')
  const route = nginx.match(/location = \/api\/rule\/ai\/plugins\/native\/route \{([^}]+)\}/)?.[1] ?? ''
  assert.match(route, /internal;/)
  assert.match(route, /proxy_pass_request_body off;/)
  assert.match(route, /proxy_set_header X-Tianshu-Dsh-Port \$dsh_port;/)
  assert.match(route, /proxy_pass http:\/\/tianshu_ai;/)
  assert.match(nginx, /upstream tianshu_ai \{[^}]+hash "\$cookie_SESSION:\$cookie_JSESSIONID";/)
  assert.match(nginx, /location \/api\/rule\/ai\/ \{[^}]+proxy_pass http:\/\/tianshu_ai;/)
  assert.ok(nginx.includes('map "$dsh_instance:$dsh_owned_port" $dsh_target'))
  assert.ok(nginx.includes('~^([0-9.]+):8080:([1-9][0-9][0-9][0-9][0-9]?)$ $1:$2;'))
  assert.ok(nginx.includes('rewrite ^/dsh-native/[1-9][0-9][0-9][0-9][0-9]?/(.*)$ /$1 break;'))
  const routes = nginx.split('location ~ ^/dsh-native/').slice(1)
  assert.equal(routes.length, 2)
  for (const location of routes) {
    const block = location.split('\n    }')[0]
    assert.match(block, /auth_request \/api\/rule\/ai\/plugins\/native\/route;/)
    assert.match(block, /auth_request_set \$dsh_instance \$upstream_addr;/)
    assert.match(block, /auth_request_set \$dsh_owned_port \$upstream_http_x_tianshu_dsh_port;/)
    assert.match(block, /proxy_pass http:\/\/\$dsh_target[;/]/)
    assert.match(block, /proxy_next_upstream off;/)
  }
  assert.doesNotMatch(nginx, /proxy_pass http:\/\/server:\$dsh_port/)
  assert.match(routes[1], /proxy_set_header Upgrade \$http_upgrade;/)
})

test('同源和内网 AI 请求均可等待冷启动全程，网关不重放重启', () => {
  const nginx = readFileSync(new URL('../../../docker/nginx/default.conf', import.meta.url), 'utf8')
  const locations = nginx.split('location /api/rule/ai/ {').slice(1)
  assert.equal(locations.length, 2)
  for (const location of locations) {
    const block = location.split('}')[0]
    assert.match(block, /proxy_pass http:\/\/tianshu_ai;/)
    assert.match(block, /proxy_read_timeout 1800s;/)
    assert.match(block, /proxy_send_timeout 1800s;/)
    assert.match(block, /proxy_next_upstream off;/)
  }
})
