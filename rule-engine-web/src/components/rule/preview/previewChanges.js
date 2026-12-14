import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'

export const changeLabels = { added: '新增', removed: '删除', modified: '修改' }
export const changeTone = { added: 'success', removed: 'danger', modified: 'warning' }

export function fieldChanges(lane) {
  const fields = lane.fields.filter(f => f.status !== 'unchanged')
  return fields.concat(lane.children.flatMap(fieldChanges))
}

// 画布和详情均按引擎快照的节点、连线 ID 取差异。坐标和缩放不参与比较。
export function compareGraph(modelType, before, after) {
  const { sections } = buildRuleVersionDiff({ modelType, leftModelJson: before, rightModelJson: after })
  const changes = []
  for (const section of sections) {
    if (!['edges', 'nodes'].includes(section.key)) continue
    const kind = section.key === 'edges' ? 'edge' : 'node'
    for (const lane of section.lanes) {
      if (lane.status === 'unchanged') continue
      const part = lane.right || lane.left
      if (!part.identity?.startsWith(kind + ':')) continue
      const id = part.identity.slice(kind.length + 1)
      const fields = fieldChanges(lane)
      const expression = fields.find(f => f.key === 'conditionExpression')
      changes.push({ id, kind, status: lane.status, title: part.title,
        fields: expression && fields.every(f => ['conditionExpression', 'rightOperand'].includes(f.key)) ? [expression] : fields })
    }
  }
  return changes
}
