import { attachmentFormats } from './attachments'

const supported = new Set(attachmentFormats.split(','))
export function canAttach(name) {
  return supported.has(name.slice(name.lastIndexOf('.')).toLowerCase()) && !/\.pdf$/i.test(name)
}
export function textFile(name) {
  return !/\.(pdf|docx|xlsx|pptx|png|jpe?g|exe|zip)$/i.test(name)
}
function splitTsvLine(line) {
  const cells = []
  let cell = ''
  let quoted = false
  for (let i = 0; i < line.length; i += 1) {
    const char = line[i]
    if (char === '"') {
      if (quoted && line[i + 1] === '"') {
        cell += '"'
        i += 1
      } else quoted = !quoted
    } else if (char === '\t' && !quoted) {
      cells.push(cell)
      cell = ''
    } else cell += char
  }
  cells.push(cell)
  return cells
}
export function parseTsv(text) {
  const lines = String(text || '').replace(/\r\n?/g, '\n').split('\n')
  if (lines.at(-1) === '') lines.pop()
  if (!lines.length) return { headers: [], rows: [] }
  const headers = splitTsvLine(lines.shift())
  const rawRows = lines.filter((line) => line.length).map(splitTsvLine)
  const columnCount = Math.max(1, headers.length, ...rawRows.map((row) => row.length))
  return {
    headers: Array.from({ length: columnCount }, (_, index) => headers[index] || `列 ${index + 1}`),
    rows: rawRows.map((row) => Array.from({ length: columnCount }, (_, index) => row[index] || '')),
  }
}
export function safeFilename(name) {
  return Boolean(name && name === name.trim() && name.length <= 104 && new TextEncoder().encode(name).length <= 255 &&
    !/^[.]|[.]$|[%/\\:*?"<>|\p{Cc}\p{Cf}]|^(con|prn|aux|nul|com\d|lpt\d)(\.|$)/iu.test(name))
}

function binaryFile(delivery) {
  const { name, size, data } = delivery
  if (!safeFilename(name) || !data || data.length > 13981016 || !size || size > 10485760) return null
  try {
    const raw = atob(data)
    if (raw.length !== Number(size)) return null
    const bytes = Uint8Array.from(raw, (c) => c.charCodeAt(0))
    const file = new File([bytes], name, { type: 'application/octet-stream' })
    return { name, file, size: file.size, generated: true, binary: true, delivery: { ...delivery, data: undefined } }
  } catch {
    return null
  }
}

// 保存由服务端在本轮完成时处理。解析或重新打开历史时只展示对应回执。
export function generatedFiles(answer, deliveries) {
  const receipts = deliveries?.filter((d) => d.kind === 'GENERATED' && d.size !== 0) || []
  const files = []
  const pattern = /^`{3}file:([^\r\n]+)\r?\n([\s\S]*?)\r?\n`{3}[ \t]*\r?$/gm
  for (const [, raw, body] of answer.matchAll(pattern)) {
    const name = raw.trim()
    if (!body || body.length > 120000 || body.includes('\0') || !textFile(name) || !safeFilename(name)) continue
    if (files.length === 6) break
    const file = new File([body], name, { type: 'text/plain;charset=utf-8' })
    const receipt = receipts[files.length]
    const delivery = receipt?.name === name ? receipt : undefined
    files.push({ name, file, size: file.size, generated: true, delivery })
  }
  for (const receipt of deliveries || []) {
    if (files.length === 6) break
    if (receipt.kind !== 'BINARY') continue
    const binary = binaryFile(receipt)
    if (binary) files.push(binary)
  }
  return files
}

export function historyFiles({ answer, deliveries }) {
  const files = []
  for (const delivery of deliveries || []) {
    if (!['UPLOAD', 'BINARY'].includes(delivery.kind) || delivery.status !== 'SAVED' || !delivery.savedName) continue
    const sftp = { source: 'ENGINE', projectId: null, path: 'ai/' + delivery.savedName }
    const binary = delivery.kind === 'BINARY'
    files.push({ name: delivery.name, size: delivery.size, sftp, delivery, binary, generated: binary })
  }
  return [...files, ...generatedFiles(answer, deliveries)]
}

// 只恢复本轮用户提交的附件。回答中生成的文件不能跟着问题再次提交。
export function messageInputFiles(files) {
  return (Array.isArray(files) ? files : []).filter((file) =>
    file?.delivery?.kind === 'UPLOAD' || (!file?.generated && !['GENERATED', 'BINARY'].includes(file?.delivery?.kind)),
  )
}

export function fileStatus(item) {
  if (item.unsaved) return '修改仅保留在当前页面'
  const d = item.delivery
  if (!d) return ''
  if (d.status === 'SAVED') return '已保存到个人 SFTP · /ai/' + d.savedName
  if (d.status === 'READ_ONLY') return '只读模式，未写入 SFTP'
  if (d.status === 'NO_ACCESS') return '个人 SFTP 不可写，未保存'
  if (d.status === 'INVALID_CONTENT') return '文件内容超限或无效，未保存'
  return 'SFTP 自动保存失败，请及时下载'
}

export function downloadFile(name, data) {
  // 浏览器会按 text/plain 自动给 Dockerfile、Makefile 等无后缀文件补 .txt。
  const url = URL.createObjectURL(name.includes('.') ? data : data.slice(0, data.size, 'application/octet-stream'))
  const a = document.createElement('a')
  a.download = name
  a.href = url
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 30000)
}

export function transcript(row) {
  const lines = ['# ' + row.title]
  for (const message of row.messages) {
    lines.push('## ' + (message.local ? '天枢操作' : '用户'), message.text)
    if (message.names?.length) lines.push('附件 · ' + message.names.join('、'))
    if (message.labels?.length) lines.push('引用 · ' + message.labels.join('、'))
    if (message.answer) lines.push('## 助手' + (message.model ? ' · ' + message.model : ''), message.answer)
    if (message.engineAction?.result)
      lines.push('### 引擎回执', '```json\n' + JSON.stringify(message.engineAction.result, null, 2) + '\n```')
    if (message.failed) lines.push('运行失败 · ' + message.status)
  }
  return lines.join('\n\n') + '\n'
}

export function exportConversation(row) {
  const title = row.title.replace(/[%/\\:*?"<>|\p{Cc}]/gu, '_').slice(0, 60)
  downloadFile(title + '.md', new Blob([transcript(row)], { type: 'text/markdown;charset=utf-8' }))
}

export function conversationLink(id) {
  return location.origin + location.pathname + '#/ai?conversation=' + encodeURIComponent(id)
}

export function linkedIds(text) {
  const prefix = conversationLink('')
  return [...new Set(text.split(prefix).slice(1).map((part) => part.match(/^([a-zA-Z0-9-]{12,64})(?![a-zA-Z0-9-])/)?.[1]).filter(Boolean))]
}
