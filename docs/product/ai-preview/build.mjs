import { enginePage } from './engine/build.mjs'
import { createRequire } from 'node:module'
import { mkdir, readFile, writeFile, copyFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = fileURLToPath(new URL('.', import.meta.url))
const web = resolve(here, '../../../rule-engine-web')
const out = resolve(here, '../../../output/ai-preview')
const require = createRequire(resolve(web, 'package.json'))
const { build } = await import(pathToFileURL(require.resolve('vite')))
const { default: vue } = await import(pathToFileURL(require.resolve('@vitejs/plugin-vue')))
const engine = await enginePage(build, vue, web, here)
const { output } = await build({
  configFile: false,
  root: web,
  envDir: false,
  publicDir: false,
  plugins: [vue()],
  resolve: {
    alias: {
      '@': resolve(web, 'src'),
    },
    dedupe: ['vue', '@element-plus/icons-vue', 'element-plus', 'fflate', 'yaml', 'pdfjs-dist'],
    extensions: ['.js', '.mjs', '.vue', '.json'],
  },
  define: { 'process.env.NODE_ENV': JSON.stringify('production') },
  css: {
    preprocessorOptions: {
      scss: {
        additionalData: (src, file) =>
          file.endsWith('.vue') ? '@import "@/styles/variables.scss";\n' + src : src,
        silenceDeprecations: ['import', 'legacy-js-api'],
      },
    },
  },
  build: {
    assetsInlineLimit: 5000000,
    write: false,
    cssCodeSplit: false,
    modulePreload: false,
    rolldownOptions: { input: resolve(here, 'main.js'), output: { format: 'es', codeSplitting: false } },
  },
})
const script = output.find((item) => item.type === 'chunk')
const css = output.find((item) => item.fileName.endsWith('.css'))
if (output.length !== 2 || !script || !css) throw new Error('原型必须能离线单独运行')
const font = await readFile(resolve(web, 'public/fonts/font.woff2'), 'base64')
const license = await readFile(resolve(web, 'public/fonts/AlimamaFangYuanTiVF-LICENSE.txt'), 'utf8')
const page = `<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data: blob:; font-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src https: http://127.0.0.1:* http://localhost:*; frame-src 'self' about:; worker-src blob: data:">
<title>天枢 AI 助手 · 场景清单与交互原型</title>
<!-- ${license.replaceAll('--', '—')} -->
<style>@font-face{font-family:AlimamaFangYuanTiVF;src:url(data:font/woff2;base64,${font}) format('woff2')}${css.source}</style></head>
<body><div id="app"></div><script type="module">window.__enginePage=${JSON.stringify(engine).replaceAll('<', '\\u003c')};\n${script.code.replace(/<\/script/gi, '<\\/script')}</script></body></html>`
await mkdir(out, { recursive: true })
await writeFile(resolve(out, 'index.html'), page)
for (const file of ['oauth-callback.html', 'serve.mjs']) await copyFile(resolve(here, file), resolve(out, file))
await writeFile(
  resolve(out, 'start-oauth-preview.cmd'),
  '@echo off\r\nnode "%~dp0serve.mjs" --open\r\nif errorlevel 1 pause\r\n',
)
