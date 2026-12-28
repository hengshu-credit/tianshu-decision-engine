import path from 'node:path'
import { Agent as HttpAgent } from 'node:http'
import { Agent as HttpsAgent } from 'node:https'
import { readFileSync, readdirSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { defaultAllowedOrigins, defineConfig, normalizePath } from 'vite'
import { loadSourceEnvironment } from '../scripts/lib/source-environment.mjs'
import { chinaChildAssets } from './scripts/dashboard-china-child-assets.mjs'
import vue from '@vitejs/plugin-vue'
import { viteStaticCopy } from 'vite-plugin-static-copy'

const projectRoot = path.dirname(fileURLToPath(import.meta.url))
const variablesFile = normalizePath(path.resolve(projectRoot, 'src/styles/variables.scss'))
const elementOverrideFile = normalizePath(path.resolve(projectRoot, 'src/styles/element-override.scss'))

// 在代理和 SPA 回退之前区分独立窗口、原生 iframe 和固定登录回调。
function serveDshEntry(server, prefixes) {
  server.middlewares.use((req, res, next) => {
    const pathname = req.url.split('?')[0]
    if (req.method === 'GET' && req.headers['sec-fetch-dest'] === 'document' &&
        prefixes.some(prefix => pathname === prefix + '/')) {
      res.writeHead(302, {
        Location: '/#/ai?standalone=1',
        'Cache-Control': 'no-store',
        'Referrer-Policy': 'no-referrer',
      })
      return res.end()
    }
    if (pathname === '/oauth/callback') {
      req.url = '/oauth/callback/index.html'
      res.setHeader('Cache-Control', 'no-store')
    }
    next()
  })
}

// 本机代理仅支持配置范围内的端口。HTTP 和 WebSocket 均先通过同一登录会话
// 确认当前进程的端口归属；失败时 Vite 的 bypass=false 直接结束请求，不访问本机端口。
function nativePortGuard(apiTarget, prefix, port) {
  const verify = new URL('/api/rule/ai/plugins/native/route', apiTarget)
  return async request => {
    if (!request.url?.startsWith(prefix + '/') || !request.headers.cookie) return false
    try {
      const response = await fetch(verify, {
        headers: { Cookie: request.headers.cookie, 'X-Tianshu-Dsh-Port': String(port) },
        redirect: 'error', signal: AbortSignal.timeout(10000),
      })
      await response.body?.cancel()
      if (response.status === 204 && response.headers.get('x-tianshu-dsh-port') === String(port)) return
    } catch { /* 未取得当前账户的确认，禁止转发。 */ }
    return false
  }
}

// 使用现有 /assets/ 长缓存与 JSON gzip。原 public 路径仍供旧版页面使用。
const publicDir = path.join(projectRoot, 'public')
function versionedPublicAssets() {
  const paths = readdirSync(path.join(publicDir, 'maps'))
    .filter(name => /^dashboard-.*\.(geojson|json)$/.test(name)).map(name => 'maps/' + name)
  const assets = [...paths, 'fonts/font.woff2'].map(file => ({ url: '/' + file, source: readFileSync(path.join(publicDir, file)) }))
  return [...assets, ...chinaChildAssets(publicDir)].map(({ url, source }) => {
    const digest = createHash('sha256').update(source).digest('hex').slice(0, 16)
    const { name, ext } = path.parse(url)
    return { url, fileName: `assets/${name}-${digest}${ext === '.geojson' ? '.json' : ext}`, source }
  })
}

export default defineConfig(({ mode, command }) => {
  const staticAssets = command === 'build' ? versionedPublicAssets() : []
  const mapAssets = Object.fromEntries(staticAssets.filter(asset => asset.url.startsWith('/maps/'))
    .map(asset => [asset.url, '/' + asset.fileName]))
  // 仅用于开发服务器配置，不将根目录中的凭据注入浏览器。
  const env = loadSourceEnvironment(path.resolve(projectRoot, '..'), 'server')
  const apiTarget = env.VITE_DEV_PROXY || `http://localhost:${env.SERVER_PORT || 8080}`
  const ProxyAgent = apiTarget.startsWith('https:') ? HttpsAgent : HttpAgent
  const nativePortBase = Number(env.VITE_DSH_NATIVE_PORT_BASE || env.TIANSHU_DSH_NATIVE_PORT_BASE || 18760)
  const nativePortCount = Number(env.TIANSHU_DSH_NATIVE_PORT_COUNT || 10)
  if (!Number.isInteger(nativePortBase) || !Number.isInteger(nativePortCount) || nativePortCount < 1 || nativePortCount > 128
      || nativePortBase < 1024 || nativePortBase + nativePortCount > 65536) throw Error('Harness 内部端口池仅支持 1024 至 65535 范围内的 1 至 128 个端口')
  const nativePrefixes = Array.from({ length: nativePortCount }, (_, index) => `/dsh-native/${nativePortBase + index}`)

  return {
    envDir: false,
    base: './',
    // Monaco 的 AMD loader 会暴露全局 define；LogicFlow 的部分依赖仍包含 UMD
    // 分支，懒加载设计器时不能让这些已打包依赖再次向 Monaco 注册匿名模块。
    define: {
      'define.amd': 'false',
      'import.meta.env.TIANSHU_MAP_ASSETS': JSON.stringify(mapAssets),
    },
    optimizeDeps: {
      // LogicFlow 由血缘、决策树和决策流路由懒加载；依赖图变化后强制刷新
      // 预构建缓存，避免浏览器拿到旧的 @logicflow/core 入口而返回 504。
      force: mode === 'development',
      include: ['@logicflow/core', '@logicflow/extension', '@logicflow/layout/es/dagre/index.js'],
      rolldownOptions: {
        transform: {
          define: { 'define.amd': 'false' }
        }
      }
    },
    plugins: [
      vue(),
      {
        name: 'dsh-entry',
        configureServer: server => serveDshEntry(server, nativePrefixes),
        configurePreviewServer: server => serveDshEntry(server, nativePrefixes),
      },
      {
        name: 'dashboard-china-child-maps-dev',
        apply: 'serve',
        configureServer(server) {
          let children
          server.watcher.on('change', file => {
            if (/dashboard-china-ADM[123]\.geojson$/.test(file)) children = null
          })
          server.middlewares.use((req, res, next) => {
            const url = req.url.split('?')[0]
            if (!/^\/maps\/dashboard-china-ADM[23]-\d+\.json$/.test(url)) return next()
            children ??= new Map(chinaChildAssets(publicDir).map(asset => [asset.url, asset.source]))
            if (!children.has(url)) { res.statusCode = 404; res.end(); return }
            res.setHeader('Content-Type', 'application/json; charset=utf-8')
            res.end(children.get(url))
          })
        }
      },
      {
        name: 'versioned-dashboard-assets',
        apply: 'build',
        generateBundle() {
          for (const { fileName, source } of staticAssets) this.emitFile({ type: 'asset', fileName, source })
        },
        transformIndexHtml(html) {
          const font = staticAssets.find(asset => asset.url === '/fonts/font.woff2')
          return html.replace('./fonts/font.woff2', './' + font.fileName)
        },
      },
      viteStaticCopy({
        targets: [
          ...[
            ['prettier/LICENSE', 'prettier-MIT.txt'],
            ['prettier/THIRD-PARTY-NOTICES.md', 'prettier-THIRD-PARTY-NOTICES.md'],
            ['@dprint/formatter/LICENSE', 'dprint-formatter-MIT.txt'],
            ['sql-formatter/LICENSE', 'sql-formatter-MIT.txt'],
            ['nearley/LICENSE.txt', 'nearley-MIT.txt'],
            ['xml-formatter/LICENSE', 'xml-formatter-MIT.txt'],
            ['xml-parser-xo/LICENSE', 'xml-parser-xo-MIT.txt'],
          ].map(([file, rename]) => ({
            src: normalizePath(path.resolve(projectRoot, 'node_modules', file)),
            dest: 'licenses',
            rename,
          })),
          ...['cmaps', 'standard_fonts', 'wasm'].map(dir => ({
            src: normalizePath(path.resolve(projectRoot, 'node_modules/pdfjs-dist', dir)),
            dest: 'vendor/pdfjs'
          })),
          {
            src: normalizePath(path.resolve(projectRoot, 'node_modules/vditor/dist')),
            dest: 'vendor/vditor'
          },
          {
            src: normalizePath(path.resolve(projectRoot, 'node_modules/monaco-editor/min/vs')),
            dest: '.'
          }
        ]
      })
    ],
    resolve: {
      alias: {
        '@': path.resolve(projectRoot, 'src')
      },
      extensions: ['.mjs', '.js', '.mts', '.ts', '.jsx', '.tsx', '.json', '.vue']
    },
    server: {
      port: Number(env.VITE_PORT || 9090),
      strictPort: true,
      // file:// 文档的来源为 null。跳过 Vite 的空 204，让代理把预检交给服务端的 CORS 白名单。
      cors(request, callback) {
        const pathname = request.url.split('?')[0]
        const projectApi = /^\/api\/rule\/(?:auth\/token$|sync\/execute\/[^/]+$|openapi\/[^/]+$|runtime\/(?:experiment\/execute\/|executions\/|external-calls\/))/.test(pathname)
        callback(null, { origin: projectApi && request.headers.origin === 'null' ? false : defaultAllowedOrigins })
      },
      proxy: {
        '^/actuator/health/readiness$': {
          target: env.VITE_DEV_PROXY || `http://localhost:${env.SERVER_PORT || 8080}`,
          changeOrigin: true,
        },
        ...Object.fromEntries(nativePrefixes.map((prefix, index) => {
          const port = nativePortBase + index
          return [prefix, {
            target: `http://127.0.0.1:${port}`,
            bypass: nativePortGuard(apiTarget, prefix, port),
            changeOrigin: false,
            ws: true,
            rewrite: path => path.startsWith(prefix) ? path.slice(prefix.length) || '/' : path,
          }]
        })),
        // MCP 同源校验和 Office WebSocket 都需要保留浏览器的 Host。
        '/api/rule/ai/': {
          target: env.VITE_DEV_PROXY || `http://localhost:${env.SERVER_PORT || 8080}`,
          ws: true,
          changeOrigin: false
        },
        '/api': {
          target: apiTarget,
          // 大包会有数千个分块。复用空闲连接，避免系统短时间内分配大量临时端口。
          agent: new ProxyAgent({ keepAlive: true, maxFreeSockets: 16 }),
          changeOrigin: true
        }
      }
    },
    css: {
      preprocessorOptions: {
        scss: {
          additionalData(source, filename) {
            const normalized = normalizePath(filename || '')
            if (normalized === variablesFile || normalized === elementOverrideFile) return source
            // 变量名沿用历史 `$--*` 形式，在 Sass module 中会被视为私有成员，
            // 因此迁移期间继续使用 @import 注入以保持现有组件行为。
            return `@import "@/styles/variables.scss";\n${source}`
          },
          silenceDeprecations: ['legacy-js-api', 'import']
        }
      }
    },
    build: {
      sourcemap: false
    }
  }
})
