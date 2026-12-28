import { formatJsonText } from './formatJsonText'
import { MAX_PACKAGE_TEXT_BYTES } from './pythonEditor'

let tomlReady
async function formatToml(text) {
  const { createStreaming } = await import('@dprint/formatter')
  const { default: url } = await import('@dprint/toml/plugin.wasm?url')
  tomlReady ??= createStreaming(fetch(url)).catch(() => {
    tomlReady = null
    throw new Error('无法加载 TOML 格式化工具，请重试')
  })
  const formatter = await tomlReady
  return formatter.formatText({ filePath: 'model.toml', fileText: text })
}

async function formatSql(text) {
  const { format } = await import('sql-formatter')
  return format(text, {
    language: 'mysql', tabWidth: 2,
    paramTypes: { named: [':'], custom: [{ regex: /[#$]\{[\w.]+\}|%(?:\(\w+\))?s/.source }] },
  })
}

async function formatXml(text, _path, eol) {
  const { default: format } = await import('xml-formatter')
  return format(text, { indentation: '  ', lineSeparator: eol, collapseContent: true, strictMode: true })
}

const stylePlugins = () => [import('prettier/plugins/postcss')]
const plugins = {
  yaml: () => [import('prettier/plugins/yaml')],
  markdown: () => [import('prettier/plugins/markdown')],
  html: () => [import('prettier/plugins/html')],
  css: stylePlugins, scss: stylePlugins, less: stylePlugins,
  babel: () => [import('prettier/plugins/babel'), import('prettier/plugins/estree')],
  typescript: () => [import('prettier/plugins/typescript'), import('prettier/plugins/estree')],
}

function prettier(parser) {
  return async (text, path) => {
    const [{ format }, ...loaded] = await Promise.all([import('prettier/standalone'), ...plugins[parser]()])
    return format(text, {
      parser, plugins: loaded, filepath: path, tabWidth: 2, printWidth: 100, endOfLine: 'auto',
      embeddedLanguageFormatting: 'off', quoteProps: 'preserve',
    })
  }
}

// 模型包混有脚本、文档和数据文件，只为具有相应解析器的语言提供编辑动作。
const formatters = {
  python: async text => (await import('./pythonFormatter')).formatPython(text),
  json: formatJsonText, toml: formatToml, sql: formatSql, xml: formatXml,
  yaml: prettier('yaml'), markdown: prettier('markdown'), html: prettier('html'),
  css: prettier('css'), scss: prettier('scss'), less: prettier('less'),
  javascript: prettier('babel'), typescript: prettier('typescript'),
}

export function canFormatPackageFile(language) {
  return Object.hasOwn(formatters, language)
}

export async function formatPackageFile(language, path, text, eol = text.includes('\r\n') ? '\r\n' : '\n') {
  if (!canFormatPackageFile(language) || !text.trim()) return text
  try {
    const formatted = await formatters[language](text, path, eol)
    const result = formatted.replace(/\r?\n/g, eol)
    if (new TextEncoder().encode(result).length > MAX_PACKAGE_TEXT_BYTES) {
      throw new Error('格式化后超过 512 KiB，保存后将无法在线编辑')
    }
    return result
  } catch (error) {
    const start = error.loc?.start
    if (start) error.position = { lineNumber: start.line, column: start.column }
    throw error
  }
}
