import { normalizeConditionTreeOperands, previewConditionTreeExpression, requiredConditionError } from '@/utils/decisionConditionTree'

// 缺省优先级取同一源节点的原始出边序号，不能使用排序后的位置或节点坐标。
export function edgePriority(edge, sourceIndex = 0) {
  const value = edge.properties?.priority
  return value != null && value !== '' && Number.isFinite(Number(value)) ? Number(value) : (sourceIndex + 1) * 10
}

// 未填完的可视化条件可能生成 "(true)"，此时以条件树为准，不能解锁优先级或当作兜底。
export function describeBranch(properties = {}) {
  const { conditionConfig: config, conditionExpr } = properties
  const expression = conditionExpr?.trim()
  if (config) {
    try {
      const tree = normalizeConditionTreeOperands(typeof config === 'string' ? JSON.parse(config) : JSON.parse(JSON.stringify(config)))
      if (tree?.type !== 'group') return { state: 'incomplete' }
      if (tree.children?.length && !tree.fallback) {
        if (requiredConditionError(tree)) return { state: 'incomplete' }
        const preview = previewConditionTreeExpression(tree)
        if (preview.error) return { state: 'incomplete' }
        return { state: 'condition', expression: expression || preview.expression }
      }
    } catch {
      return { state: 'incomplete' }
    }
  }
  return expression ? { state: 'condition', expression } : { state: 'fallback' }
}

const ranks = { condition: 0, incomplete: 1, fallback: 2 }

export function gatewayExits() {
  this.edgeOrderVersion
  if (!this.lf || !this.activeElement || this.isEdge) return []
  const source = this.activeElement.id
  return (this.lf.getNodeEdges?.(source) || [])
    .filter(edge => !edge.virtual && edge.sourceNodeId === source)
    .map((edge, index) => ({ edge, priority: edgePriority(edge, index), state: describeBranch(edge.properties).state }))
    .sort((a, b) => ranks[a.state] - ranks[b.state] || (a.state === 'condition' ? a.priority - b.priority : 0))
}

// P 值只属于画布标注，不写入分支名称或条件表达式。
export function branchCaption(properties = {}, legacyText = '') {
  const { state, expression } = describeBranch(properties)
  const name = properties.conditionName?.trim()
  const summary = (value, limit = 24) => {
    const chars = Array.from(value)
    return chars.length <= limit ? value : chars.slice(0, limit - 1).join('') + '…'
  }
  if (state === 'fallback') return summary(name || legacyText || '默认分支')
  if (state === 'incomplete') return name ? summary(name) + '\n条件未完成' : '条件未完成'
  const caption = name && name !== expression ? summary(name) + '\n' + summary(expression, 32) : summary(expression)
  return properties.priority == null ? caption : 'P' + properties.priority + ' · ' + caption
}

// 旧版业务边与画布边的顺序可能不同。按边 ID 还原业务优先级，保留画布的折点和手调标签位置。
export function prepareGatewayEdges(nodes, edges, businessEdges = []) {
  const gateways = new Set(nodes.filter(n => n.type === 'exclusive-gateway').map(n => n.id))
  const byId = new Map(), counts = new Map()
  for (const edge of businessEdges || []) {
    const index = counts.get(edge.source) || 0
    counts.set(edge.source, index + 1)
    if (edge.id != null) byId.set(edge.id, { ...edge, priority: edge.priority ?? (index + 1) * 10 })
  }
  // 同 P 值沿用编译器读取的业务边顺序。画布导出可能重新排列连线。
  const shapes = new Map(edges.map(edge => [edge.id, edge]))
  if (byId.size === edges.length && edges.every(edge => byId.has(edge.id)) && shapes.size === edges.length) {
    edges = Array.from(byId.keys(), id => shapes.get(id))
  }
  counts.clear()
  return edges.map(edge => {
    if (!gateways.has(edge.sourceNodeId)) return edge
    const index = counts.get(edge.sourceNodeId) || 0
    counts.set(edge.sourceNodeId, index + 1)
    const record = byId.get(edge.id)
    const properties = { ...edge.properties, priority: record?.priority ?? edgePriority(edge, index) }
    if (record) {
      if (record.name != null) properties.conditionName = record.name
      if (record.conditionExpression != null) properties.conditionExpr = record.conditionExpression
      if (Object.hasOwn(record, 'conditionConfig')) properties.conditionConfig = record.conditionConfig
    }
    // 仅有图形、没有业务条件字段的历史示意图保留原有标签。
    if (!record && !Object.hasOwn(properties, 'conditionExpr') && !properties.conditionConfig) return { ...edge, properties }
    const value = branchCaption(properties, typeof edge.text === 'string' ? edge.text : edge.text?.value)
    const text = typeof edge.text === 'object' && edge.text ? { ...edge.text, value } : value
    return { ...edge, properties, text }
  })
}
