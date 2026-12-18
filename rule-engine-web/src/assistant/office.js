import { officeClose, officeImport } from '@/api/aiOffice'

export const formats = { xlsx: 'Excel', docx: 'Word', pptx: 'PPT' }
export const isOffice = (name) => /\.(xlsx|docx|pptx)$/i.test(name)
export const canName = (title) =>
  title && title.length <= 100 && !/^[.]|[%/\\:*?"<>|\p{Cc}]|[. ]$/u.test(title)
export function releaseDocuments(s) {
  for (const doc of s.documents) officeClose(doc.id).catch(() => {})
  s.documents = []
  s.officeId = ''
}

export async function addOffice(s, item, isCurrent) {
  if (s.officePending) return
  const conversation = s.conversation
  s.officePending = true
  s.officeError = ''
  try {
    if (!isCurrent() || !item?.name || !isOffice(item.name)) throw Error('请选择已有的 Office 文件')
    const mode = s.planning || s.archived ? 'read-only' : s.permissionMode
    const { data } = await officeImport(item.file && mode ? { ...item, permissionMode: mode } : item)
    if (!isCurrent() || conversation !== s.conversation) {
      officeClose(data.id).catch(() => {})
      return
    }
    if (data.delivery) item.delivery = data.delivery
    s.documents.push({ ...data, source: item })
    return data.id
  } catch (e) {
    if (conversation === s.conversation) s.officeError = e.message || '文档创建失败，请重试'
  } finally {
    s.officePending = false
  }
}
