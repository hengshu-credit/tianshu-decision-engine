import { createRequire } from 'node:module'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = fileURLToPath(new URL('.', import.meta.url))
const web = resolve(here, '../../../rule-engine-web')
const out = resolve(here, '../../../output/billing-preview')
const require = createRequire(resolve(web, 'package.json'))
const { build } = await import(pathToFileURL(require.resolve('vite')))
const { default: vue } = await import(pathToFileURL(require.resolve('@vitejs/plugin-vue')))
const { output } = await build({
  configFile: false,
  root: web,
  publicDir: false,
  envDir: false,
  plugins: [vue()],
  resolve: {
    alias: [
      { find: /^@\/(router|api\/(governance|project|definition))$/, replacement: resolve(here, 'governance.js') },
      { find: '@/system/systemBrand', replacement: resolve(here, 'brand.js') },
      { find: '@', replacement: resolve(web, 'src') },
    ],
    extensions: ['.mjs', '.js', '.ts', '.json', '.vue'],
    dedupe: ['vue', 'element-plus', '@element-plus/icons-vue', 'fflate'],
  },
  define: { 'process.env.NODE_ENV': JSON.stringify('production') },
  css: {
    preprocessorOptions: {
      scss: {
        additionalData(source, file) {
          return /(?:variables|element-override)\.scss$/.test(file)
            ? source
            : '@import "@/styles/variables.scss";\n' + source
        },
        silenceDeprecations: ['legacy-js-api', 'import'],
      },
    },
  },
  build: {
    write: false,
    cssCodeSplit: false,
    modulePreload: false,
    assetsInlineLimit: 5000000,
    rolldownOptions: { input: resolve(here, 'main.js'), output: { format: 'es', codeSplitting: false } },
  },
})
const chunks = output.filter((item) => item.type === 'chunk')
const css = output.find((item) => item.fileName.endsWith('.css'))
if (chunks.length !== 1 || !css || output.length !== 2) throw new Error('离线资源不完整')
const font = await readFile(resolve(web, 'public/fonts/font.woff2'), 'base64')
const style =
  '@font-face{font-family:AlimamaFangYuanTiVF;src:url(data:font/woff2;base64,' +
  font +
  ') format("woff2")}' +
  css.source
const script = chunks[0].code.replace(/<\/script/gi, '<\\/script')
const html =
  '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>天枢决策引擎 · 账单管理与计费明细</title><style>' +
  style +
  '</style></head><body><div id="app"></div><script type="module">' +
  script +
  '</script></body></html>'
await mkdir(out, { recursive: true })
for (const name of ['index', 'billing-v2', 'billing-v3', 'billing-v4', 'billing-v5'])
  await writeFile(resolve(out, name + '.html'), html)
