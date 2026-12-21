import { layoutGraphByAnchors } from '@/components/flow/flowDesignerGraph'
import { fmt, label, rate } from './format'

export function branchGroups(root) {
  const groups = []
  const visit = list => {
    for (const gate of list.filter(row => row.kind === 'gate')) {
      const branches = (gate.children || []).filter(n => n.kind === 'branch')
      if (!branches.length) continue
      const total = branches.reduce((sum, row) => sum + row.calls, 0)
      groups.push({ gate, branches, total })
      for (const branch of branches) visit(branch.children || [])
    }
  }
  visit(root.kind === 'gate' ? [root] : root.children || [])
  return groups
}

// 只使用追踪还原的动作序列和条件分支。跨规则调用点没有图边证据，保持在下级调用表。
export function pathLayout(root) {
  const nodes = [], edges = [], byId = new Map(), links = new Map()
  const step = row => ['action','gate'].includes(row.kind)
  const start = root.kind === 'gate' ? [root] : (root.children || []).filter(step)
  if (!start.length) return null
  function box(row, depth) {
    const type = row.kind === 'gate' ? 'exclusive-gateway' : row.nodeType === 'start' ? 'start-event'
      : row.nodeType === 'end' && ['返回','结束','完成'].includes(row.name) ? 'end-event' : 'script-task'
    const id = row.pathId
    nodes.push({ id, type, x: depth * 240, y: 0, properties: {} })
    byId.set(id,row)
    return id
  }
  function connect(from,to,via) {
    const id = 'link-' + edges.length
    const text = via ? fmt(via.row.calls) + ' 次 · ' + rate(via.row.calls,via.total) : ''
    edges.push({ id, type: 'polyline', sourceNodeId: from, targetNodeId: to, sourceAnchorId: from + '_1', targetAnchorId: to + '_3',
      properties: { conditionName: text }, text })
    if (via) links.set(id,via.row)
  }
  function walk(list, ends, depth, continuation) {
    for (const [index, row] of list.entries()) {
      if (nodes.length > 100) return []
      const id = box(row,depth++)
      for (const end of ends) connect(end.id,id,end.via)
      ends = [{ id }]
      if (row.kind !== 'gate') continue
      const branches = (row.children || []).filter(n => n.kind === 'branch')
      const total = branches.reduce((sum, b) => sum + b.calls,0)
      if (!branches.length) continue
      ends = []
      const next = list[index + 1] || continuation
      for (const branch of branches) {
        const body = (branch.children || []).filter(step)
        const link = { id, via: { row: branch, total } }
        // 分支直接到达公共后续节点时，追踪在父序列中只记录一次该节点。
        // 保留分支连线及其命中数，按设计节点 ID 连接，不能用同名占位框替代。
        if (!body.length && branch.targetId != null && branch.targetId === next?.site) {
          ends.push(link)
          continue
        }
        const tails = walk(body.length ? body : [branch], [link], depth, next)
        if (branch.calls && body.length) ends.push(...tails)
        if (nodes.length > 100) return []
      }
    }
    return ends
  }
  walk(start,[],0)
  if (nodes.length > 100) return { large: true }
  const graph = layoutGraphByAnchors({ nodes, edges },{ horizontalGap: 208, verticalGap: 116, gridSize: 0, collisionGap: 44 })
  const positions = new Map(graph.nodes.map(n => [n.id,n]))
  const boxes = graph.nodes.map(n => {
    const row = byId.get(n.id)
    const name = row.kind === 'branch' ? row.targetName || label(row) : label(row)
    return { ...n, row, name, short: name.length > 10 ? name.slice(0,9) + '…' : name }
  })
  const routes = graph.edges.map(edge => {
    const from = positions.get(edge.sourceNodeId), to = positions.get(edge.targetNodeId)
    const points = edge.pointsList?.length ? edge.pointsList : [
      { x: from.x + (from.type === 'script-task' ? 80 : 28), y: from.y },
      { x: to.x - (to.type === 'script-task' ? 80 : 28), y: to.y },
    ]
    const via = links.get(edge.id)
    const text = via && typeof edge.text === 'string' ? { value: edge.text, x: (points[0].x + points.at(-1).x)/2, y: to.y } : edge.text
    return { id: edge.id, via, text, points: points.map(p => p.x + ',' + p.y).join(' ') }
  })
  const xs = boxes.map(n => n.x), ys = boxes.map(n => n.y)
  const x = Math.min(...xs)-100, y = Math.min(...ys)-68
  const width = Math.max(...xs)-x+100, height = Math.max(...ys)-y+68
  return { boxes, routes, width, height, viewBox: [x,y,width,height].join(' ') }
}
