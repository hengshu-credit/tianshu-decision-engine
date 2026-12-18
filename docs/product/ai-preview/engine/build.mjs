import { readFile } from 'node:fs/promises'
import { resolve } from 'node:path'

// 从正式路由和一级视图注册表选择原组件，避免在助手维护第二套页面和 URL。
export async function enginePage(build, vue, web, here) {
  const source = await readFile(resolve(web, 'src/router/index.js'), 'utf8')
  const menus = await readFile(resolve(web, 'src/router/menuViews.js'), 'utf8')
  const names = ['DecisionFlow', 'RuleDetail', 'ModelDetail', 'ExecutionLog', 'VariableList']
  const records = names.map((name) => {
    const found = source.match(new RegExp("path: '([^']+)',\\s*name: '" + name + "',\\s*component: ([^\\n]+)"))
    const path = found?.[1]
    const file =
      found?.[2]?.match(/import\('([^']+\.vue)'\)/)?.[1] ||
      menus.match(new RegExp('default as ' + name + " } from '([^']+)'"))?.[1]
    if (!path || !file) throw Error('天枢路由已变更，请检查 ' + name)
    return { name, path: '/' + path, file }
  })
  const views =
    records.map((r) => 'import ' + r.name + ' from ' + JSON.stringify(r.file)).join('\n') +
    '\nexport default [' +
    records
      .map((r) => '{...' + JSON.stringify({ name: r.name, path: r.path }) + ',component:' + r.name + '}')
      .join(',') +
    ']'
  const { output } = await build({
    root: web,
    configFile: false,
    envDir: false,
    publicDir: false,
    logLevel: 'error',
    plugins: [
      vue(),
      {
        name: 'tianshu-preview-views',
        resolveId(id) {
          if (id === 'virtual:engine-views') return '\0' + id
        },
        load(id) {
          if (id === '\0virtual:engine-views') return views
        },
      },
    ],
    resolve: {
      alias: [
        { find: /^@\/router$/, replacement: resolve(here, 'engine/router.js') },
        { find: '@', replacement: resolve(web, 'src') },
      ],
      extensions: ['.js', '.mjs', '.vue', '.json'],
      dedupe: [
        'vue',
        'vue-router',
        'element-plus',
        '@element-plus/icons-vue',
        '@logicflow/core',
        '@logicflow/extension',
        'monaco-editor',
        'axios',
      ],
    },
    define: { 'process.env.NODE_ENV': JSON.stringify('production'), 'define.amd': 'false' },
    css: {
      preprocessorOptions: {
        scss: {
          additionalData: (src, file) =>
            /(?:variables|element-override)\.scss$/.test(file)
              ? src
              : '@import "@/styles/variables.scss";\n' + src,
          silenceDeprecations: ['import', 'legacy-js-api'],
        },
      },
    },
    build: {
      write: false,
      assetsInlineLimit: 10000000,
      cssCodeSplit: false,
      modulePreload: false,
      rolldownOptions: { input: resolve(here, 'engine/entry.js'), output: { format: 'es', codeSplitting: false } },
    },
  })
  const js = output.find((f) => f.type === 'chunk')
  const css = output.find((f) => f.fileName.endsWith('.css'))
  if (!js || !css || output.length !== 2)
    throw Error('原生页面资源未全部内联 ' + output.map((f) => f.fileName).join(','))
  return (
    '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="connect-src \'none\'"><style>' +
    css.source +
    '\nhtml,body,#app,.layout-main{margin:0;height:100%;min-height:0} .layout-main{overflow:auto;background:white;padding:8px;box-sizing:border-box}</style></head><body><main class="layout-main"><div id="app"></div></main><script type="module">' +
    js.code.replace(/<\/script/gi, '<\\/script') +
    '</script></body></html>'
  )
}
