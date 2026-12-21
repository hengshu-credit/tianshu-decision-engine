import { orderedBranches } from './graphExecution'
import { parseMetadataResponse } from './metadataResponse'
import { formatConditionTreeDescription } from './expressionDisplay'

export function parseGroup(value) {
  try {
    const root = parseMetadataResponse(value)
    if (Array.isArray(root)) return { type: 'group', op: 'AND', children: root }
    return root?.type === 'group' && Array.isArray(root.children) ? root : null
  } catch { return null }
}

// 旧快照只含 LogicFlow 形状。双格式按 ID 读取引擎业务配置，坐标仍由原始画布提供。
export function normalizeGraph(model) {
  const shapes = model.logicflow
  if (!shapes) return model
  const kinds = { 'start-event': 'start', 'end-event': 'end', 'script-task': 'task', 'exclusive-gateway': 'decision', 'join-gateway': 'join' }
  const combine = (key, convert) => {
    const records = model[key] || []
    const drawing = shapes[key] || []
    const byId = new Map(drawing.map(v => [v.id, v]))
    if (!records.length) return drawing.map(convert)
    return records.map(record => byId.has(record.id) ? { ...convert(byId.get(record.id)), ...record } : record)
  }
  return {
    ...model,
    nodes: combine('nodes', n => ({ ...n.properties, id: n.id, type: kinds[n.type] || n.type,
      name: n.properties?.nodeName || n.name, actionData: n.properties?.actionData || [] })),
    edges: combine('edges', e => ({ id: e.id, name: e.properties?.conditionName || e.name,
      source: e.sourceNodeId, target: e.targetNodeId, conditionExpression: e.properties?.conditionExpr || '',
      priority: e.properties?.priority, conditionConfig: parseGroup(e.properties?.conditionConfig) })),
  }
}

export function decisionTableGraph(model, rows = null) {
  const nodes = [], edges = []
  const states = { nodes: new Map(), edges: new Map(), conditions: new Map() }
  const rules = model.rules || []
  const policy = (model.hitPolicy || 'FIRST').toUpperCase()
  const first = policy === 'FIRST'
  const unique = policy === 'UNIQUE'
  const conflict = unique && rows?.filter(row => row.hit).length > 1
  const idOf = (rule, index) => 'table-' + (rule.id != null ? 'id-' + rule.id : rule.uid ? 'uid-' + rule.uid : 'position-' + index)
  function node(id, type, name, x, y, status, actionData = []) {
    nodes.push({ id, type, name, x, y, actionData })
    states.nodes.set(id, status)
  }
  function edge(id, source, target, name, status, conditionConfig) {
    const conditionExpression = conditionConfig ? formatConditionTreeDescription(conditionConfig) : ''
    edges.push({ id, source, target, name, conditionConfig, conditionExpression })
    states.edges.set(id, status)
  }
  if (!rules.length) return null
  node('start', 'start', '开始', 60, 180, 'done')
  edge('entry', 'start', idOf(rules[0], 0), '', 'hit')
  rules.forEach((rule, i) => {
    const row = rows?.[i]
    const id = idOf(rule, i)
    const x = 320 + i * 380
    const next = rules[i + 1] ? idOf(rules[i + 1], i + 1) : 'finish'
    const status = { hit: 'hit', miss: 'miss', skipped: 'skipped' }[row?.status] || 'pending'
    const executed = ['hit', 'miss'].includes(status)
    const match = status === 'hit'
    const root = rule.conditionRoot || { type: 'group', op: 'AND', children: (rule.conditions || []).map((v, j) =>
      ({ ...model.conditions?.[j], ...v, type: 'leaf' })) }
    const actions = (rule.actions || rule.actionData || []).map((v, j) => ({ ...model.actions?.[j], type: 'assign', ...v }))
    node(id, 'decision', rule.ruleName || rule.name || '规则 ' + (i + 1), x, 180, status)
    node(id + '-action', 'task', 'R' + (i + 1) + ' 配置动作', x, 440,
      match && !conflict ? 'done' : executed ? 'skipped' : 'pending', actions)
    edge(id + '-yes', id, id + '-action', unique ? '唯一命中时执行' : '满足',
      conflict && match ? 'skipped' : status, root)
    if (row?.conditionTree) states.conditions.set(id + '-yes', row.conditionTree)
    edge(id + '-no', id, next, unique ? '继续检查' : '不满足',
      !executed ? 'pending' : unique || !match ? 'hit' : 'skipped')
    if (!first && !unique) edge(id + '-next', id + '-action', next, '继续', match ? 'hit' : 'skipped')
  })
  const finished = rows?.length && ['hit', 'miss'].includes(rows.at(-1).status) && (!first || !rows.at(-1).hit)
  node('finish', 'task', first ? '无命中' : unique ? '检查唯一命中' : '完成评估', 320 + rules.length * 380, 180, finished ? 'done' : 'pending')
  return { nodes, edges, evidence: rows ? states : null, conflict }
}

// 可视化树只跟随快照中可确认的父子关系。残缺图、合流、循环回到原图和节点明细。
export function treeRoot(model) {
  const nodes = new Map((model.nodes || []).map(node => [node.id, node]))
  const out = new Map()
  for (const edge of model.edges || []) {
    if (!out.has(edge.source)) out.set(edge.source, [])
    out.get(edge.source).push(edge)
  }
  const start = model.nodes?.find(n => n.type === 'start')
  if (!start || out.get(start.id)?.length !== 1) return null
  const visited = new Set()
  function visit(id, depth) {
    const n = nodes.get(id)
    if (!n || visited.has(id) || depth > 80) return null
    visited.add(id)
    const children = []
    for (const { edge } of orderedBranches(out.get(id) || [])) {
      const target = nodes.get(edge.target)
      if (!target) return null
      const nested = target.type === 'decision' ? visit(target.id, depth + 1) : null
      if (!nested && target.type === 'decision') return null
      const condition = parseGroup(edge.conditionConfig)
      children.push({ ...nested, id: target.id, edgeId: edge.id, status: 'config',
        branchLabel: edge.name || (condition || edge.conditionExpression ? '条件分支' : '其他'),
        conditionText: edge.conditionExpression || (condition ? formatConditionTreeDescription(condition) : ''),
        taskName: nested ? '' : target.name, label: nested?.label || target.scriptContent || target.script || '',
        actionData: target.actionData || [] })
    }
    return children.length ? { id, label: n.name || '判断', children } : null
  }
  return visit(out.get(start.id)[0].target, 0)
}

export function treeEvidence(model, tree) {
  const result = { nodes: new Map(), edges: new Map(), conditions: new Map() }
  const start = model.nodes?.find(n => n.type === 'start')
  if (!tree || !start) return result
  const bySource = new Map()
  for (const e of model.edges || []) {
    if (!bySource.has(e.source)) bySource.set(e.source, [])
    bySource.get(e.source).push(e)
  }
  const first = bySource.get(start.id)
  if (first?.length !== 1) return result
  result.nodes.set(start.id, 'done')
  result.edges.set(first[0].id, 'hit')
  function visit(id, branch, depth) {
    if (depth > 80) return
    const outgoing = bySource.get(id) || []
    const ordered = orderedBranches(outgoing).map(item => item.edge)
    if (!branch.children?.length || ordered.length !== branch.children.length) return
    result.nodes.set(id, 'done')
    branch.children.forEach((child, i) => {
      const edge = ordered[i]
      const status = child.status === 'blocked' ? 'miss' : child.status
      if (edge.id != null) {
        result.edges.set(edge.id, status)
        if (child.conditionTree) result.conditions.set(edge.id, child.conditionTree)
      }
      result.nodes.set(edge.target, child.hit ? 'hit' : 'skipped')
      if (child.hit) visit(edge.target, child, depth + 1)
    })
  }
  visit(first[0].target, tree, 0)
  return result
}
