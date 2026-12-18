export const attachmentFormats = '.txt,.md,.html,.htm,.csv,.json,.xml,.log,.sql,.yaml,.yml,.tsv,.ql,.xlsx,.docx,.pptx,.pdf,.png,.jpg,.jpeg'

export function attachmentError(files) {
  if (files.some((f) => !f.size)) return '不能引用空文件'
  if (files.length > 6 || files.reduce((n, f) => n + f.size, 0) > 10485760)
    return '每次最多 6 个附件，总计不超过 10 MiB'
  if (new Set(files.map((f) => f.name)).size !== files.length) return '请勿添加同名附件'
  if (files.filter((f) => /\.pdf$/i.test(f.name)).length > 1) return '请每次选择一份 PDF 进行预览'
  return ''
}

export function sftpLocation({ source, projectId, path }) {
  const space = source !== 'ENGINE' ? '数据源 #' + source : projectId ? '项目 #' + projectId : '个人目录'
  return space + ' /' + path
}
