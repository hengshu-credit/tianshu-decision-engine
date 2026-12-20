export const attachmentFormats = '.txt,.md,.html,.htm,.csv,.json,.xml,.log,.sql,.yaml,.yml,.tsv,.ql,.xlsx,.docx,.pptx,.pdf,.png,.jpg,.jpeg'

const supportedExtensions = new Set(attachmentFormats.split(','))
const clipboardMimeExtensions = new Map([
  ['image/png', 'png'],
  ['image/jpeg', 'jpg'],
  ['image/jpg', 'jpg'],
  ['application/pdf', 'pdf'],
  ['text/plain', 'txt'],
  ['text/markdown', 'md'],
  ['text/csv', 'csv'],
  ['text/html', 'html'],
  ['text/xml', 'xml'],
  ['application/xml', 'xml'],
  ['application/json', 'json'],
  ['application/sql', 'sql'],
  ['text/yaml', 'yaml'],
  ['application/x-yaml', 'yaml'],
  ['application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', 'xlsx'],
  ['application/vnd.openxmlformats-officedocument.wordprocessingml.document', 'docx'],
  ['application/vnd.openxmlformats-officedocument.presentationml.presentation', 'pptx'],
])

function fileExtension(name) {
  const match = /\.([a-z0-9]{1,12})$/i.exec(String(name || '').trim())
  return match ? '.' + match[1].toLowerCase() : ''
}

function mimeType(file) {
  return String(file?.type || '').split(';', 1)[0].toLowerCase()
}

function uniqueName(name, used) {
  if (!used.has(name)) return name
  const dot = name.lastIndexOf('.')
  const stem = dot > 0 ? name.slice(0, dot) : name
  const suffix = dot > 0 ? name.slice(dot) : ''
  let index = 2
  let candidate = `${stem}-${index}${suffix}`
  while (used.has(candidate)) candidate = `${stem}-${++index}${suffix}`
  return candidate
}

/** 为同一轮中的附件分配可区分的文件名，允许内容相同或不同的文件重复添加。 */
export function uniqueAttachmentName(name, usedNames = []) {
  const used = usedNames instanceof Set ? usedNames : new Set(usedNames || [])
  const value = String(name || '').trim() || '粘贴文件'
  return uniqueName(value, used)
}

/** 复制附件元数据并同步更新本地 File 的文件名。 */
export function renameAttachment(item, name) {
  if (!item || item.name === name) return item
  const file = item.file ? asNamedFile(item.file, name) : item.file
  return { ...item, name, ...(file ? { file, size: file.size } : {}) }
}

/** 为本地、剪贴板和 SFTP 入口统一分配本轮唯一文件名。 */
export function normalizeAttachments(items, existingNames = []) {
  const used = new Set(existingNames || [])
  return (Array.isArray(items) ? items : []).map((item) => {
    const name = uniqueAttachmentName(item?.name, used)
    used.add(name)
    return renameAttachment(item, name)
  })
}

function clipboardCandidates(data) {
  const found = []
  const seen = new Set()
  for (const item of Array.from(data?.items || [])) {
    if (item?.kind !== 'file' || typeof item.getAsFile !== 'function') continue
    try {
      const file = item.getAsFile()
      if (file && !seen.has(file)) {
        seen.add(file)
        found.push(file)
      }
    } catch {
      // 浏览器可能在剪贴板权限变化时拒绝读取单个项目，继续读取其他项目。
    }
  }
  for (const file of Array.from(data?.files || [])) {
    if (file && !seen.has(file)) {
      seen.add(file)
      found.push(file)
    }
  }
  return found
}

function asNamedFile(file, name) {
  if (file.name === name) return file
  return new File([file], name, { type: file.type || 'application/octet-stream', lastModified: file.lastModified })
}

async function convertImageToPng(file, name) {
  if (typeof createImageBitmap !== 'function' || typeof document === 'undefined') return null
  let bitmap
  try {
    bitmap = await createImageBitmap(file)
    const canvas = document.createElement('canvas')
    canvas.width = bitmap.width
    canvas.height = bitmap.height
    const context = canvas.getContext('2d')
    if (!context) return null
    context.drawImage(bitmap, 0, 0)
    const blob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'))
    if (!blob) return null
    const base = name.replace(/\.[^.]+$/, '') || '粘贴图片'
    return new File([blob], `${base}.png`, { type: 'image/png' })
  } catch {
    return null
  } finally {
    bitmap?.close?.()
  }
}

/** 返回剪贴板中可提交的文件对象，普通文本粘贴不会经过此函数。 */
export function clipboardFileItems(data) {
  return clipboardCandidates(data)
}

/** 将截图或剪贴板文件补齐文件名，并保持与普通附件相同的类型边界。 */
export async function clipboardAttachments(data, existingNames = []) {
  const used = new Set(existingNames)
  const files = []
  const rejected = []
  for (const source of clipboardCandidates(data)) {
    const type = mimeType(source)
    const sourceName = String(source.name || '').trim()
    const extension = fileExtension(sourceName)
    const inferred = clipboardMimeExtensions.get(type)
    let name = sourceName && sourceName.toLowerCase() !== 'blob' ? sourceName : ''
    if (!name || !extension) {
      if (!inferred) {
        rejected.push(sourceName || type || '剪贴板文件')
        continue
      }
      name = `${type.startsWith('image/') ? '粘贴图片' : '粘贴文件'}.${inferred}`
    }
    let file = asNamedFile(source, name)
    let fileExtensionName = fileExtension(file.name)
    if (!supportedExtensions.has(fileExtensionName)) {
      if (type.startsWith('image/')) {
        const converted = await convertImageToPng(file, name)
        if (converted) {
          file = converted
          fileExtensionName = '.png'
        }
      }
      if (!supportedExtensions.has(fileExtensionName)) {
        rejected.push(sourceName || type || file.name)
        continue
      }
    }
    name = uniqueName(name, used)
    used.add(name)
    if (file.name !== name) file = asNamedFile(file, name)
    files.push({ name, size: file.size, file })
  }
  return { files, rejected }
}

export function attachmentError(files) {
  if (files.some((f) => !f.size)) return '不能引用空文件'
  if (files.length > 6 || files.reduce((n, f) => n + f.size, 0) > 10485760)
    return '每次最多 6 个附件，总计不超过 10 MiB'
  if (files.filter((f) => /\.pdf$/i.test(f.name)).length > 1) return '请每次选择一份 PDF 进行预览'
  return ''
}

export function sftpLocation({ source, projectId, path }) {
  const space = source !== 'ENGINE' ? '数据源 #' + source : projectId ? '项目 #' + projectId : '个人目录'
  return space + ' /' + path
}
