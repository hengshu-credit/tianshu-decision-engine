// 在项目已经 npm ci 的前端环境中生成独立评审稿，不修改控制台的入口或路由。
import { createRequire } from 'node:module'
import { readFile, writeFile, mkdir } from 'node:fs/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { resolve } from 'node:path'

const here = fileURLToPath(new URL('.', import.meta.url))
const web = resolve(here, '../../../rule-engine-web')
const out = resolve(here, '../../../output/rule-preview-design-1214')
const require = createRequire(resolve(web, 'package.json'))
const { build } = await import(pathToFileURL(require.resolve('vite')))
const { default: vue } = await import(pathToFileURL(require.resolve('@vitejs/plugin-vue')))
const { output } = await build({
  configFile: false, root: web, publicDir: false, envDir: false, plugins: [vue()],
  resolve: {
    // 只读样例没有控制台路由。避免编辑器的 HTTP 跳转依赖引入整套工作台。
    alias: [{ find: /^@\/router$/, replacement: resolve(here, 'offlineRouter.js') },
      { find: '@', replacement: resolve(web, 'src') }],
    extensions: ['.mjs', '.js', '.ts', '.json', '.vue'],
    dedupe: ['vue', 'element-plus', '@element-plus/icons-vue', '@logicflow/core', '@logicflow/extension', 'diff-match-patch', 'monaco-editor'],
  },
  define: { 'process.env.NODE_ENV': JSON.stringify('production'), 'define.amd': 'false' },
  css: { preprocessorOptions: { scss: {
    additionalData(source, file) {
      return /(?:variables|element-override)\.scss$/.test(file) ? source
        : '@import "@/styles/variables.scss";\n' + source
    },
    silenceDeprecations: ['legacy-js-api', 'import'],
  } } },
  build: {
    write: false, cssCodeSplit: false, modulePreload: false, assetsInlineLimit: 5000000,
    rolldownOptions: { input: resolve(here, 'preview.js'), output: { format: 'es', codeSplitting: false } },
  },
})
const chunks = output.filter(o => o.type === 'chunk')
const css = output.find(o => o.fileName.endsWith('.css'))
if (chunks.length !== 1 || !css) throw new Error('未生成完整的内联资源')
const font = await readFile(resolve(web, 'public/fonts/font.woff2'), 'base64')
const html = (await readFile(resolve(here, 'index.html'), 'utf8'))
  .replace('<!-- styles -->', () => '<style>@font-face{font-family:AlimamaFangYuanTiVF;src:url(data:font/woff2;base64,' + font + ') format("woff2")}' + css.source + '</style>')
  .replace('<!-- entry -->', () => '<script type="module">' + chunks[0].code.replace(/<\/script/gi, '<\\/script') + '</script>')
await mkdir(out, { recursive: true })
for (const suffix of ['', '-v2', '-v3', '-v4', '-v5', '-v6', '-v7', '-v8', '-v9', '-v10']) {
  await writeFile(resolve(out, 'rule-preview' + suffix + '.html'), html)
}
