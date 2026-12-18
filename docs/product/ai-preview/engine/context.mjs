import { ruleDesignerLocation } from '../../../../rule-engine-web/src/utils/ruleDesignerNavigation.js'

// 这些 ID 只在内嵌的离线样例中有效，绝不拼入线上地址。
export const sample = {
  definitionId: '103',
  modelType: 'FLOW',
  projectId: '1',
  revisionId: '2103',
  lockVersion: 0,
  modelId: '41',
  edgeId: 'risk-reject',
  variableId: '2071',
  traceId: 'TS2612170007',
}

export function locationFor(action, context, snapshot) {
  const { definitionId, projectId, revisionId, modelId, traceId, edgeId, lockVersion } = context
  if (action === 'model' && modelId) return { name: 'ModelDetail', params: { id: modelId } }
  if (action === 'log' && projectId && traceId) return { name: 'ExecutionLog', query: { projectId, traceId } }
  if (action === 'variable' && projectId) return { name: 'VariableList', query: { projectId } }
  if (!definitionId) throw Error('请先选择规则')
  if (action === 'lifecycle')
    return { name: 'RuleDetail', params: { id: definitionId }, query: { focus: 'lifecycle' } }
  if (!['condition', 'designer', 'test'].includes(action)) throw Error('未知的定位目标')
  const target = ruleDesignerLocation(context)
  if (
    !target ||
    !revisionId ||
    lockVersion == null ||
    String(snapshot?.definitionId) !== String(definitionId) ||
    String(snapshot.id) !== String(revisionId) ||
    snapshot.lockVersion !== lockVersion
  )
    throw Error('规则或修订已变化，请重新分析')
  const query = { sourceType: 'REVISION', sourceId: String(revisionId) }
  if (action === 'condition') {
    const edges = JSON.parse(snapshot.modelJson).edges || []
    const index = edges.findIndex((edge) => edge.id === edgeId)
    if (index < 0 || !edgeId || edges.filter((e) => e.id === edgeId).length !== 1)
      throw Error('目标连线已变化，请重新分析')
    Object.assign(query, {
      validationPath: '$.edges[' + index + ']',
      validationSourceId: String(revisionId),
      validationLockVersion: String(lockVersion),
      validationMessage: '请在原分支条件中核对拒绝阈值',
    })
  }
  return { ...target, query }
}
