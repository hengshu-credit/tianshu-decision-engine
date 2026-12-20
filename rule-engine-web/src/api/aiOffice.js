import request from './request'

const root = '/rule/ai/office'
const options = { timeout: 130000, inlineError: true }
export const sftpPdf = ({ name, sftp }, maxBytes) =>
  request.post(root + '/pdf', sftp ? { reference: sftp, maxBytes } : { name, maxBytes }, { ...options, responseType: 'blob' })
export function retainPdf(file, conversation, mode, maxBytes) {
  const body = new FormData()
  body.append('file', file, file.name)
  body.append('conversation', conversation)
  body.append('permissionMode', mode)
  if (maxBytes) body.append('maxBytes', String(maxBytes))
  return request.post('/rule/ai/files/pdf', body, options)
}
export function officeImport(item, settings = {}) {
  const body = new FormData()
  if (item.file) {
    body.append('file', item.file, item.name)
    if (item.permissionMode) body.append('permissionMode', item.permissionMode)
  }
  else if (item.sftp) body.append('reference', new Blob([JSON.stringify(item.sftp)], { type: 'application/json' }))
  else body.append('sftp', item.name)
  if (settings.maxBytes) body.append('maxBytes', String(settings.maxBytes))
  if (settings.cleanupMinutes) body.append('cleanupMinutes', String(settings.cleanupMinutes))
  return request.post(root + '/import', body, options)
}
export const officeClose = (id) => request.delete(root + '/' + id, { inlineError: true })
export function officeCloseKeepalive(id) {
  const url = '/api' + root + '/' + encodeURIComponent(id)
  try {
    return fetch(url, { method: 'DELETE', credentials: 'include', keepalive: true })
  } catch {
    return Promise.resolve()
  }
}
export const officeSessions = () => request.get(root + '/sessions', { inlineError: true })
export const officeCloseAll = () => request.delete(root + '/sessions', { inlineError: true })
export const officeActive = (id) => request.get(root + '/' + id + '/active', { inlineError: true })
export const officeSave = (id, name) => request.post(root + '/' + id + '/sftp', { name }, options)
export const officeDownload = (id) =>
  request.post(root + '/' + id + '/export', null, { ...options, responseType: 'blob' })
