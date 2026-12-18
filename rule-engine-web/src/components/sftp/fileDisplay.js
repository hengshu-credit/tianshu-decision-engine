const images = { jpg: 'jpeg', jpeg: 'jpeg', png: 'png', gif: 'gif', webp: 'webp', bmp: 'bmp' }

export function previewType(name) {
  const ext = name.toLowerCase().split('.').pop()
  if (Object.hasOwn(images, ext)) return 'image/' + images[ext]
  if (ext === 'pdf') return 'application/pdf'
  if (/^(json|jsonl|xml|txt|log|md|csv|tsv|sql|yaml|yml|py|ql|ini|properties|js|html|css|pmml)$/.test(ext)) return 'text/plain'
  return ''
}

export function fileIcon(entry) {
  if (entry.directory) return 'FolderOpened'
  if (previewType(entry.name).startsWith('image/')) return 'Picture'
  if (/\.(csv|xlsx?|tsv)$/i.test(entry.name)) return 'Grid'
  if (/\.(zip|7z|gz|tar)$/i.test(entry.name)) return 'Box'
  return 'Document'
}

export function fileSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 ** 2) return (bytes / 1024).toFixed(1) + ' KB'
  if (bytes < 1024 ** 3) return (bytes / 1024 ** 2).toFixed(1) + ' MB'
  return (bytes / 1024 ** 3).toFixed(1) + ' GB'
}

export function fileRows(entries, query, sort) {
  const term = query.trim().toLowerCase()
  return entries.filter(entry => entry.name.toLowerCase().includes(term)).sort((a, b) => {
    if (a.directory !== b.directory) return a.directory ? -1 : 1
    const diff = sort === 'name' ? 0 : b[sort] - a[sort]
    return diff || a.name.localeCompare(b.name, 'zh-CN', { numeric: true })
  })
}

export function validPath(value) {
  return value.length <= 1024 && value.split('/').every(part =>
    part.trim() && part !== '.' && part !== '..' && part.length <= 255 && !/[\\:*?]|[. ]$/.test(part))
}

export function acceptFile(name, accept) {
  if (!accept) return true
  return accept.split(',').some(ext => name.toLowerCase().endsWith(ext.trim().toLowerCase()))
}
