import { officeClose, officeCloseKeepalive, officeImport } from '@/api/aiOffice'

export const formats = { xlsx: 'Excel', docx: 'Word', pptx: 'PPT' }
export const OFFICE_DEFAULT_MAX_MIB = 10
export const OFFICE_MIN_MAX_MIB = 1
export const OFFICE_MAX_MAX_MIB = 50
export const OFFICE_DEFAULT_CLEANUP_MINUTES = 30
export const OFFICE_MIN_CLEANUP_MINUTES = 5
export const OFFICE_MAX_CLEANUP_MINUTES = 1440
export const isOffice = (name) => /\.(xlsx|docx|pptx)$/i.test(name)
function bounded(value, fallback, min, max) {
  const number = Number(value)
  return Number.isFinite(number) ? Math.min(max, Math.max(min, Math.round(number))) : fallback
}
export const officeMaxMiB = (settings) =>
  bounded(settings?.officeMaxMiB, OFFICE_DEFAULT_MAX_MIB, OFFICE_MIN_MAX_MIB, OFFICE_MAX_MAX_MIB)
export const officeMaxBytes = (settings) => officeMaxMiB(settings) * 1024 * 1024
export const officeCleanupMinutes = (settings) =>
  bounded(settings?.officeCleanupMinutes, OFFICE_DEFAULT_CLEANUP_MINUTES, OFFICE_MIN_CLEANUP_MINUTES, OFFICE_MAX_CLEANUP_MINUTES)
export const canName = (title) =>
  title && title.length <= 100 && !/^[.]|[%/\\:*?"<>|\p{Cc}]|[. ]$/u.test(title)
export function releaseDocuments(s, { keepalive = false } = {}) {
  const close = keepalive ? officeCloseKeepalive : officeClose
  for (const doc of s.documents) Promise.resolve(close(doc.id)).catch(() => {})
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
    const { data } = await officeImport(item.file && mode ? { ...item, permissionMode: mode } : item, {
      maxBytes: officeMaxBytes(s.settings),
      cleanupMinutes: officeCleanupMinutes(s.settings),
    })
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
