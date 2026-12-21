import { parseMetadataResponse } from './metadataResponse'

function conditional(edge) {
  if (edge.conditionExpression?.trim()) return true
  function usable(node) {
    if (!node || node.fallback) return false
    if (node.type === 'leaf') return node.operator !== '*'
    return node.children?.some(usable)
  }
  try { return !!usable(parseMetadataResponse(edge.conditionConfig)) } catch { return false }
}

// 与 GraphScriptGenerator 一致，按每个源节点的原始顺序补优先级，默认边总在判断链最后。
export function orderedBranches(edges) {
  return edges.map((edge, i) => ({
    edge, conditional: conditional(edge), priority: edge.priority ?? (i + 1) * 10,
  })).sort((a, b) => Number(b.conditional) - Number(a.conditional) || a.priority - b.priority)
}

function statements(item) {
  if (!item) return []
  if (Array.isArray(item)) return item.flatMap(statements)
  if (['STATEMENT', 'BLOCK'].includes(item.type)) return statements(item.children || [])
  return ['DEFINE_FUNCTION', 'DEFINE_MACRO'].includes(item.type) ? [] : [item]
}

const assignment = item => item?.token === '=' && item.children?.[0]?.token
const flag = token => /^_tsDecisionMatched\d+$/.test(token)
const guard = item => item.type === 'IF' && item.children?.[0]?.type === 'VARIABLE' && flag(item.children[0].token)
const evaluated = item => item?.evaluated !== false && typeof item?.value === 'boolean'

// 编译器将连续任务写入同一语句块，每个任务前插入注释，任务间另有一个空行。
// 旧日志无行号时按顶层动作分组，同步写入跟随赋值。无法定位的语句只在全局展示。
function taskGroups(tasks, list) {
  if (!tasks.length || !list.length) return []
  if (tasks.length === 1) return [list]
  function lastLine(item) {
    return (item.children || []).reduce((last, child) => Math.max(last, lastLine(child)), item.line || 0)
  }
  const groups = []
  for (const [i, stmt] of list.entries()) {
    if (!i || stmt.line - lastLine(list[i - 1]) >= 3) groups.push([])
    groups.at(-1).push(stmt)
  }
  if (groups.length === tasks.length) return groups
  const counts = tasks.map(task => task.actionData?.length || 1)
  const expected = counts.reduce((a, b) => a + b, 0)
  const actions = []
  for (const stmt of list) {
    const last = actions.at(-1)
    if (list.length > expected && assignment(last?.at(-1)) &&
      (stmt.token === 'setRuntimeValue' || stmt.children?.[1]?.token === 'roundScale')) last.push(stmt)
    else actions.push([stmt])
  }
  if (expected !== actions.length) return []
  let cursor = 0
  return counts.map(count => {
    cursor += count
    return actions.slice(cursor - count, cursor).flat()
  })
}

// 只在有汇合保护 IF 时需要寻找公共后继。保持与编译器相同的广度优先顺序，优先显式 join。
function mergeTarget(edges, outgoing, nodes) {
  const paths = edges.map(edge => {
    const reached = new Set([edge.target])
    for (const id of reached) for (const next of outgoing.get(id) || []) reached.add(next.target)
    return reached
  })
  const shared = [...paths[0]].filter(id => paths.every(path => path.has(id)))
  return shared.find(id => nodes.get(id)?.type === 'join') ?? shared[0]
}

export function graphExecution(model, trace) {
  const nodes = new Map(model.nodes.map(node => [node.id, node]))
  const start = model.nodes.find(node => node.type === 'start')
  const outgoing = new Map()
  for (const [index, raw] of (model.edges || []).entries()) {
    const edge = raw.id == null ? { ...raw, id: 'trace-edge-' + index } : raw
    if (!outgoing.has(edge.source)) outgoing.set(edge.source, [])
    outgoing.get(edge.source).push(edge)
  }
  const path = { nodes: new Map(), edges: new Map(), predicates: new Map(), conditions: new Map(),
    tasks: new Map(), steps: [], nodesById: nodes }
  if (!start || !trace.length) return path
  let output, end

  function recordTasks(tasks, list) {
    const actions = list.filter(item => item.evaluated !== false && !flag(assignment(item)) &&
      assignment(item) !== '_result' && item.type !== 'RETURN')
    const init = []
    if (!path.steps.length) {
      while (actions.length && assignment(actions[0]) && actions[0].children[1]?.token === 'null' &&
        (actions[0].line ? actions[1]?.line !== actions[0].line + 1 || actions[1]?.children?.[1]?.token === 'null'
          : actions.length > tasks.length)) init.push(actions.shift())
    }
    if (init.length) path.steps.push({ nodeId: start.id, statements: init })
    const groups = taskGroups(tasks, actions)
    if (!groups.length && actions.length) path.steps.push({ statements: actions })
    groups.forEach((items, i) => {
      const nodeId = tasks[i].id
      path.tasks.set(nodeId, items)
      path.steps.push({ nodeId, statements: items })
    })
  }

  // 同一判断的 else if 是兄弟边，默认分支内的 IF 属于下一节点。只消费当前节点的出边数。
  function choose(nodeId, branches, test) {
    let selected
    let known = true
    for (const [index, { edge, conditional }] of branches.entries()) {
      if (selected) {
        path.edges.set(edge.id, 'skipped')
        continue
      }
      if (conditional && index) test = statements(test?.children?.[2])[0]
      const predicate = test?.type === 'IF' && test.children?.[0]
      if (conditional && !evaluated(predicate)) known = false
      if (!known) break
      if (conditional) {
        path.predicates.set(edge.id, predicate)
        path.steps.push({ nodeId, edgeId: edge.id, predicate })
      }
      if (!conditional || predicate.value) {
        path.edges.set(edge.id, 'hit')
        selected = { edge, body: test?.children?.[conditional ? 1 : 2] }
      } else path.edges.set(edge.id, 'miss')
    }
    path.nodes.set(nodeId, selected ? 'hit' : known ? 'miss' : 'pending')
    return selected
  }

  function walk(id, list, stop, depth) {
    if (depth > 128) return false
    output ||= list.find(item => assignment(item) === '_result' && item.evaluated !== false)
    const tasks = []
    while (id != null && id !== stop?.id && nodes.has(id) && !path.nodes.has(id)) {
      const node = nodes.get(id)
      const edges = outgoing.get(id) || []
      path.nodes.set(id, 'done')
      if (node.type === 'task') tasks.push(node)
      if (node.type === 'end') end = id
      if (node.type === 'decision' && edges.some(conditional)) {
        // 任务内部也可能有 IF。业务判断位于本块末尾，后面至多跟一个编译器生成的汇合保护。
        const marker = list.findLast(guard)
        const gate = list.findLastIndex(item => item.type === 'IF' && !guard(item))
        recordTasks(tasks, gate < 0 ? list : list.slice(0, gate))
        const selected = choose(id, orderedBranches(edges), list[gate])
        if (!selected) return false
        const body = statements(selected.body)
        if (!marker) return walk(selected.edge.target, body.concat(list.slice(gate + 1)), stop, depth + 1)
        const merge = mergeTarget(edges, outgoing, nodes)
        const reached = evaluated(marker.children[0]) && marker.children[0].value
        if (!reached && selected.edge.target === merge) path.edges.delete(selected.edge.id)
        if (!walk(selected.edge.target, body, { id: merge, reached }, depth + 1) || !reached) return false
        return walk(merge, statements(marker.children[1]), stop, depth + 1)
      }
      if (edges.length !== 1 || !nodes.has(edges[0].target) || path.nodes.has(edges[0].target)) break
      const next = edges[0]
      if (next.target === stop?.id && !stop.reached) break
      path.edges.set(next.id, 'hit')
      id = next.target
    }
    recordTasks(tasks, list)
    return id === stop?.id
  }

  walk(start.id, statements(trace), undefined, 0)
  if (output) path.steps.push({ nodeId: end, statements: [output] })
  return path
}
