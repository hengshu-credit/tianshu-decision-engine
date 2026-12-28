import request from './request'

const root = '/rule/ai'
const review = root + '/review'
export const reviewSnapshot = (id) => request.get(review + '/' + encodeURIComponent(id), { inlineError: true })
export const decideReview = (data) =>
  request.post(review + '/decide', data, { timeout: 180000, inlineError: true })
export const restoreEngineRequest = (id, data) =>
  request.post(root + '/restore/request/' + encodeURIComponent(id), data, { timeout: 180000, inlineError: true })
export const restoreEngineRuleDraft = (definitionId, revisionId, data) =>
  request.post(root + '/restore/rule-draft/' + encodeURIComponent(definitionId) + '/' + encodeURIComponent(revisionId), data, { inlineError: true })
export const restoreEngineRuleCreate = (id, data) =>
  request.post(root + '/restore/rule/' + encodeURIComponent(id), data, { inlineError: true })
export const saveTurnChange = (conversation, data) =>
  request.post(root + '/history/' + encodeURIComponent(conversation) + '/changes', data, { inlineError: true })
export const saveConversationVersions = (conversation, state) =>
  request.post(root + '/history/' + encodeURIComponent(conversation) + '/versions', { state }, { inlineError: true })
export function readFieldSheet(file) {
  const body = new FormData()
  body.append('file', file, file.name)
  return request.post(root + '/field-sheet', body, { inlineError: true, timeout: 60000 })
}
export const aiOptions = () => request.get(root + '/options')
export const aiPlugins = (model, reasoningEffort) =>
  request.get(root + '/plugins', { params: { model, reasoningEffort }, inlineError: true, timeout: 120000 })
// 服务端单次启动或重启总预算 15 分钟，另留 1 分钟用于传输和超时回执。
const nativeConnectionTimeout = 16 * 60 * 1000
export const aiNativePluginMarket = signal =>
  request.get(root + '/plugins/native', { inlineError: true, timeout: nativeConnectionTimeout, signal })
export const restartAiNativePluginMarket = (channel, signal) =>
  request.post(root + '/plugins/native/restart', { channel }, { inlineError: true, timeout: nativeConnectionTimeout, signal })
export const stopAiNativePluginMarket = () =>
  request.post(root + '/plugins/native/stop', null, { inlineError: true, timeout: 30000 })
export const aiPluginAction = (data) =>
  request.post(root + '/plugins', data, { inlineError: true, timeout: 180000 })
const extensions = root + '/extensions'
export const aiLibrary = () => request.get(extensions, { inlineError: true })
export const saveExtension = (row, key = '', discover = false) =>
  request.post(extensions + (discover ? '/models' : ''), row, {
    inlineError: true,
    timeout: 30000,
    headers: key ? { 'X-AI-Provider-Key': key } : {},
  })
export const toggleExtension = (id, enabled) =>
  request.post(extensions + '/' + encodeURIComponent(id) + '/enabled', null, {
    params: { enabled },
    inlineError: true,
  })
export const removeExtension = (id) =>
  request.delete(extensions + '/' + encodeURIComponent(id), { inlineError: true })
export const aiHistory = () => request.get(root + '/history', { inlineError: true })
export const archiveAiHistory = (id, archived) =>
  request.post(root + '/history/' + encodeURIComponent(id) + '/archive', null, { params: { archived } })
export const aiStatus = (id) => request.get(root + '/status/' + encodeURIComponent(id), { inlineError: true })
export const deleteAiHistory = (id) => request.delete(root + '/history/' + encodeURIComponent(id))
export const aiWrite = (name, text) => request.post(root + '/files', { name, text })
export function aiWriteBinary(name, file) {
  const form = new FormData()
  form.append('file', file, name)
  return request.post(root + '/files/binary', form, { inlineError: true, timeout: 60000 })
}
export const runWorkspace = (task, signal) =>
  request.post(root + '/workspace', task, { signal, timeout: 120000, inlineError: true })
export const stopChat = (conversation) =>
  request.post(root + '/stop/' + encodeURIComponent(conversation), null, { inlineError: true })
// XHR 的 responseText 是累计文本。只消费完整行，结束时必须收到平台回执。
function chatStream(onText, onTrace) {
  let offset = 0
  let result, error
  function read(text) {
    while (offset < text.length) {
      const end = text.indexOf('\n', offset)
      if (end < 0) break
      const row = text.slice(offset, end)
      offset = end + 1
      if (!row.trim() || error) continue
      try {
        const packet = JSON.parse(row)
        if (packet.error) error = packet.error
        else if (packet.result) result = packet.result
        else if (typeof packet.delta === 'string' && onText) onText(packet.delta, packet.reset)
        else if (packet.trace && onTrace) onTrace(packet.trace)
      } catch {
        error = '回答数据格式异常'
      }
    }
  }
  return {
    adapter: 'xhr',
    responseType: 'text',
    onDownloadProgress({ event }) {
      const xhr = event?.target
      if (xhr?.getResponseHeader('Content-Type')?.includes('application/x-ndjson')) read(xhr.responseText)
    },
    transformResponse(text, headers) {
      if (!headers.get('Content-Type')?.includes('application/x-ndjson')) {
        return typeof text === 'string' && text ? JSON.parse(text) : text
      }
      read(text)
      if (error || !result) throw Error(error || '回答传输中断，未收到完成回执')
      return result
    },
  }
}
export function askAssistant(payload, files, signal, oauthToken, evidence, engineTools, links = [], onText, mode, workspaceTool, turnId, networkAccess, onTrace) {
  const body = new FormData()
  if (workspaceTool) body.append('workspaceTool', workspaceTool)
  if (turnId) body.append('turnId', turnId)
  if (networkAccess != null) body.append('networkAccess', String(networkAccess))
  const streaming = Boolean(onText || onTrace)
  if (streaming) body.append('stream', 'true')
  if (mode) body.append('permissionMode', mode)
  for (const id of links) body.append('conversationRef', id)
  if (engineTools) body.append('engineTools', 'true')
  if (evidence) body.append('clientEvidence', evidence)
  body.append('payload', JSON.stringify(payload))
  for (const file of files) body.append('files', file, file.name)
  return request.post(root + '/chat', body, {
    ...(streaming ? chatStream(onText, onTrace) : {}),
    timeout: 165000,
    signal,
    inlineError: true,
    headers: oauthToken ? { 'X-AI-MCP-Token': oauthToken } : {},
  })
}
