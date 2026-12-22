import init, { PositionEncoding, Workspace } from '@astral-sh/ruff-wasm-web'
import wasmUrl from '@astral-sh/ruff-wasm-web/ruff_wasm_bg.wasm?url'

let ready

// 首次主动格式化时才加载本地 WASM，初始化失败后允许重试。
export async function formatPython(source) {
  try {
    ready ??= init({ module_or_path: wasmUrl })
    await ready
  } catch {
    ready = null
    throw new Error('无法加载 Python 格式化工具，请重试')
  }
  const workspace = new Workspace({
    'line-length': 88, 'indent-width': 4,
    format: { 'line-ending': 'auto', 'quote-style': 'preserve' },
  }, PositionEncoding.Utf16)
  try {
    return workspace.format(source)
  } catch (cause) {
    const issue = workspace.check(source).find(item => item.code === 'invalid-syntax')
    if (!issue) throw cause
    const { row, column } = issue.start_location
    throw Object.assign(new Error(`第 ${row} 行第 ${column} 列存在语法错误，${issue.message}`), {
      position: { lineNumber: row, column },
    })
  } finally {
    workspace.free()
  }
}
