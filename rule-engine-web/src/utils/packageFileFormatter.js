import { format, visit } from 'jsonc-parser'
import { MAX_PACKAGE_TEXT_BYTES } from './pythonEditor'

function formatJson(text, path, eol) {
  const comments = /\.jsonc$/i.test(path)
  // 只改空白，保留大整数、小数原文、转义方式、键顺序和 JSONC 注释。
  visit(text, {
    onError(_code, _offset, _length, line, column) {
      throw Object.assign(new SyntaxError('请检查 JSON 的括号、引号和分隔符'), {
        position: { lineNumber: line + 1, column: column + 1 },
      })
    },
  }, { disallowComments: !comments, allowTrailingComma: comments })
  const edits = format(text, undefined, {
    tabSize: 2, insertSpaces: true, eol, insertFinalNewline: text.endsWith('\n'),
  })
  // 大数组每个元素都会产生一处缩进编辑，顺序拼接，避免逐项复制整份文件。
  const parts = []
  let start = 0
  for (const { offset, length, content } of edits) {
    parts.push(text.slice(start, offset), content)
    start = offset + length
  }
  parts.push(text.slice(start))
  return parts.join('')
}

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
  json: formatJson, toml: formatToml, sql: formatSql, xml: formatXml,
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
