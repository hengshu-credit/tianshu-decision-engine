import { format, visit } from 'jsonc-parser'

export function formatJsonText(text, path = '', eol = text.includes('\r\n') ? '\r\n' : '\n') {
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
