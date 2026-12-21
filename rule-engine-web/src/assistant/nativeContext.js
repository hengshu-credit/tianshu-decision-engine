// 跨路由时 iframe 可能重建。只在本标签页内存短存，绑定控制台身份、会话和来源面板。
const responses = new Map()

export function retainQuote(detail, response) {
  if (!detail.requestId || !detail.sessionId) return
  const { requestId, sessionId, owner, panel } = detail
  responses.set(requestId, { requestId, sessionId, owner, panel, response })
  setTimeout(() => responses.delete(requestId), 60000)
}

export function clearQuote(id, owner) {
  if (responses.get(id)?.owner === owner) responses.delete(id)
}

export function pendingQuotes(owner, panel) {
  return Array.from(responses.values()).filter(row => row.owner === owner && row.panel === panel)
}
