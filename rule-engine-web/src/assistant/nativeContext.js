import { revisionTestSource } from '@/utils/ruleTestExecutionSource'

const validId = value => (typeof value === 'string' || Number.isSafeInteger(value)) &&
  /^[1-9]\d{0,18}$/.test(String(value)) && BigInt(value) <= 9223372036854775807n

// 页内版本切换不一定改 URL。仅为当前已加载的引用补充稳定标识，不能把表单或路由查询串带给模型。
export function referenceContext(context, route) {
  if (!context) return null
  const view = route.matched.at(-1)?.instances?.default
  const { type, id } = context
  const result = { type, id }
  if (!view || view.loading || view.loadError) return result
  const add = (key, value) => {
    if (validId(value)) result[key] = String(value)
  }
  const selected = view.detailVersion
  if (route.name === 'RuleDetail' && String(view.rule?.id) === id) {
    add('projectId', view.rule.projectId)
    if (selected?.group === 'VERSION') add('versionId', selected.row.id)
    add('revisionId', view.lifecycleRevisionId)
  } else if (route.name === 'ModelDetail' && String(view.workspaceModel?.id) === id) {
    add('projectId', view.workspaceModel.projectId)
    if (selected?.group === 'VERSION') add('versionId', selected.row.id)
    else add('draftId', selected?.row.id ?? view.workspaceDraft?.id)
  } else if (route.path.startsWith('/designer/') && String(view.definitionId) === id) {
    const source = revisionTestSource(view.viewRevision)
    if (source?.sourceType === 'VERSION') add('versionId', source.sourceId)
    if (source?.sourceType === 'REVISION') add('revisionId', source.sourceId)
  }
  return result
}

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
