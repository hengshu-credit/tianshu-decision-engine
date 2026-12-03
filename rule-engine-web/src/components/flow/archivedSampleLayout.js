import pricingLayout from '../../../../docker/hengshu-supplier/integration/pricing_layout.json'
import { MERGE_ENTRY_GAP } from './flowDesignerGraph'

// Archived sample drawings keep their IDs across imports. Compare their original geometry,
// including hand-routable bends and label positions, before applying a presentation layout.
const creditStart = 'node_1795020845618_5mgk4jda2'
const pricingStart = 'node_1795024197447_aroi1hfqw'
const signatures = new Map([
  ['31276b86', 'labels'], // Compact PLUS in the previously shipped package
  ['f6b9dac0', 'pricing'], // LLDJ in both the SQL seed and the transfer package
  ['f0539e3e', 'admission'], // SQL seed, one independent end per rejection
  ['93ade95c', 'admission'], // admission with post-review steps
  ['6001f8ba', 'admission'], // PLUS with final limit checks
  ['9c03edcf', 'whitelist'],
  ['24bc5b88', 'kyc'], // landmarks
  ['76291e3a', 'kyc'], // liveness
  ['902c97cf', 'kyc'], // consistency
  // Exact presentations from the previous release, including copies saved by the designer.
  ['3c195b2c', 'placedAdmission'],
  ['7e50932b', 'placedAdmission'],
  ['a4e77318', 'placedAdmission'], // 已共用主干、但主干紧贴结论节点的授信与加额版
  ['18726395', 'placedAdmission'],
  ['289baeec', 'placedAdmission'], // 共用主干、入口直段为 30px 的已交付布局
  ['2c9500ed', 'placedAdmission'],
  ['b05e58f8', 'labels'],
  ['4c5d080a', 'pricing'],
  ['aa4854d0', 'kyc'],
  ['ae4c7a21', 'kyc'], // The designer omits empty KYC edge text on save
  ['abe6b496', 'kyc'],
  ['ff3a72d0', 'kyc'],
])

function geometrySignature({ nodes, edges }) {
  const point = p => p && [p.x, p.y]
  const text = t => typeof t === 'object' && t ? [t.value, t.x, t.y] : t
  const byId = (left, right) => left[0] < right[0] ? -1 : left[0] > right[0] ? 1 : 0
  const geometry = [
    nodes.map(n => [n.id, n.type, n.properties?.nodeName, n.properties?.width, n.properties?.height,
      n.x, n.y, text(n.text)]).sort(byId),
    edges.map(e => [e.id, e.type, e.sourceNodeId, e.targetNodeId, e.sourceAnchorId, e.targetAnchorId,
      point(e.startPoint), point(e.endPoint), e.pointsList?.map(point), text(e.text), e.points, e.properties?.edgeLineType]).sort(byId),
  ]
  // FNV-1a indexes the small, fixed catalogue after the entry ID and size check.
  let hash = 2166136261
  const data = JSON.stringify(geometry)
  for (let i = 0; i < data.length; i++) hash = Math.imul(hash ^ data.charCodeAt(i), 16777619)
  return (hash >>> 0).toString(16)
}

function place(node, x, y) {
  node.x = x
  node.y = y
}

function anchor(node, side) {
  const width = node.type === 'script-task' ? 160 : node.type.endsWith('gateway') ? 56 : 50
  const height = node.type === 'script-task' ? 42 : width
  return { x: node.x + [0, width / 2, 0, -width / 2][side], y: node.y + [-height / 2, 0, height / 2, 0][side] }
}

function branchLabel(points) {
  const segments = points.slice(1).map((end, index) => ({ start: points[index], end }))
  const length = ({ start, end }) => Math.abs(start.x - end.x) + Math.abs(start.y - end.y)
  const { start, end } = segments.reduce((best, next) => length(next) > length(best) ? next : best)
  return [(start.x + end.x) / 2, (start.y + end.y) / 2]
}

function router(edges) {
  const byEndpoints = new Map(edges.map(e => [e.sourceNodeId + '/' + e.targetNodeId, e]))
  return (source, target, from, to, bends = [], labelPoint) => {
    const edge = byEndpoints.get(source.id + '/' + target.id)
    const start = anchor(source, from), end = anchor(target, to)
    const points = [start, ...bends.map(([x, y]) => ({ x, y })), end]
    edge.sourceAnchorId = source.id + '_' + from
    edge.targetAnchorId = target.id + '_' + to
    edge.startPoint = start
    edge.endPoint = end
    edge.pointsList = points
    if (edge.text) {
      const value = typeof edge.text === 'string' ? edge.text : edge.text.value
      const [x, y] = labelPoint || branchLabel(points)
      edge.text = { ...(typeof edge.text === 'object' ? edge.text : {}), value, x, y }
    }
  }
}

// Leave through the outer ports for the top and bottom rows. The middle
// branches peel off a few pixels apart and own the full horizontal label lane.
function fanBranches(hub, branches, connect) {
  branches.forEach((branch, index) => {
    const outer = index === 0 || index === branches.length - 1
    const port = outer ? (index === 0 ? 0 : 2) : 1
    const depth = Math.min(index, branches.length - index - 1)
    const lane = outer ? hub.x : anchor(hub, port).x + depth * 10
    const bends = []
    if (!outer && branch.y !== hub.y) bends.push([lane, hub.y])
    if (branch.y !== hub.y) bends.push([lane, branch.y])
    const startX = branch.y === hub.y ? anchor(hub, port).x : lane
    connect(hub, branch, port, 3, bends, [(startX + anchor(branch, 3).x) / 2, branch.y])
  })
}

function mergeBranches(hub, branches, connect) {
  const sourceX = Math.max(...branches.map(n => anchor(n, 1).x))
  const targetX = anchor(hub, 3).x
  const trunkX = (sourceX + targetX) / 2
  for (const branch of branches) {
    const bends = branch.y === hub.y ? [] : [[trunkX, branch.y], [trunkX, hub.y]]
    const caption = [(anchor(branch, 1).x + trunkX) / 2, branch.y]
    connect(branch, hub, 1, 3, bends, caption)
  }
}

function mergeAdmissionResults(hub, exits, approved, result, connect) {
  // 通过出口与七个拒绝出口共用一列，把公共主干放在出口列与结论节点之间。
  place(result, exits[0].x, result.y)
  const turnY = (anchor(approved, 0).y + anchor(result, 2).y) / 2
  connect(approved, result, 0, 2, [[approved.x, turnY], [result.x, turnY]])
  const halfWidth = hub.x - anchor(hub, 3).x
  hub.x = anchor(result, 1).x + 2 * MERGE_ENTRY_GAP + halfWidth
  mergeBranches(hub, [...exits, result], connect)
}

// The archive builders consume this same geometry when writing a new LLDJ package.
function layoutPricing(nodes, edges, connect) {
  const byId = new Map(nodes.map(n => [n.id, n]))
  nodes.forEach(n => place(n, ...pricingLayout.nodes[n.id]))
  edges.forEach(edge => {
    const { ports, points, label } = pricingLayout.edges[edge.id]
    connect(byId.get(edge.sourceNodeId), byId.get(edge.targetNodeId), ...ports, points.slice(1, -1), label)
  })
}

function layoutKyc(nodes, edges, connect) {
  const gate = nodes.find(n => n.type === 'exclusive-gateway')
  const byId = new Map(nodes.map(n => [n.id, n]))
  const branches = edges.filter(e => e.sourceNodeId === gate.id).map(e => byId.get(e.targetNodeId)).sort((a, b) => a.y - b.y)
  const join = byId.get(edges.find(e => e.sourceNodeId === branches[0].id).targetNodeId)
  const centerY = 80 + (branches.length - 1) * 60
  const start = nodes.find(n => n.type === 'start-event')
  const previousStep = byId.get(edges.find(e => e.targetNodeId === gate.id).sourceNodeId)
  const gateX = previousStep === start ? 240 : 440
  place(start, 80, centerY)
  if (previousStep !== start) {
    place(previousStep, 240, centerY)
    connect(start, previousStep, 1, 3)
  }
  place(gate, gateX, centerY)
  connect(previousStep, gate, 1, 3)
  branches.forEach((n, i) => place(n, gateX + 360, 80 + i * 120))
  place(join, gateX + 600, centerY)
  fanBranches(gate, branches, connect)
  mergeBranches(join, branches, connect)
  let previous = join
  for (let i = 0; i < nodes.length; i++) {
    const edge = edges.find(e => e.sourceNodeId === previous.id)
    if (!edge) break
    const next = byId.get(edge.targetNodeId)
    place(next, previous.x + 180, centerY)
    connect(previous, next, 1, 3)
    previous = next
  }
}

function layoutWhitelist(nodes, connect) {
  nodes = [...nodes].sort((a, b) => a.x - b.x)
  nodes.forEach((node, i) => {
    const row = Math.floor(i / 4)
    const col = row % 2 === 0 ? i % 4 : 3 - i % 4
    place(node, 120 + col * 220, 80 + row * 120)
    if (i === 0) return
    if (i % 4 === 0) connect(nodes[i - 1], node, 2, 0)
    else if (row % 2) connect(nodes[i - 1], node, 3, 1)
    else connect(nodes[i - 1], node, 1, 3)
  })
}

function layoutAdmission(nodes, connect) {
  // Read the archived left-to-right workflow. At regular gateways the rejection
  // sits below the main row. PLUS ends with the deny action below its second gateway.
  nodes = [...nodes].sort((a, b) => a.x - b.x ||
    (a.properties.nodeName === '额度非正，拒绝并清零' || b.properties.nodeName === '额度非正，拒绝并清零'
      ? b.y - a.y : a.y - b.y))
  const spineX = 240
  place(nodes[0], 60, 60)
  place(nodes[1], spineX, 60)
  connect(nodes[0], nodes[1], 1, 3)
  const exits = []
  // 主线上先执行检查、再判断；通过继续向下，拒绝从判断节点向右引出。
  let previous = nodes[1]
  for (let i = 2; i < 23; i += 3) {
    const [stage, gate, exit] = nodes.slice(i, i + 3)
    const stageY = previous.y + 70
    place(stage, spineX, stageY)
    place(gate, spineX, stageY + 70)
    place(exit, 540, gate.y)
    connect(previous, stage, 2, 0)
    connect(stage, gate, 2, 0)
    connect(gate, exit, 1, 3)
    exits.push(exit)
    previous = gate
  }
  const tail = nodes.slice(23, 28)
  // 底部沿额度、期数、利率、通过结果折返；向右接入授信结论。
  const turnY = previous.y + 90
  const positions = [[spineX, turnY], [spineX, turnY + 100], [460, turnY + 100],
    [680, turnY + 100], [680, turnY]]
  tail.forEach((node, i) => place(node, ...positions[i]))
  connect(previous, tail[0], 2, 0)
  connect(tail[0], tail[1], 2, 0)
  connect(tail[1], tail[2], 1, 3)
  connect(tail[2], tail[3], 1, 3)
  if (nodes.length === 28) {
    connect(tail[3], tail[4], 0, 2)
    return
  }
  // The seven rejections and the approval share one trunk into the post-review step.
  place(nodes[28], 860, 600)
  mergeAdmissionResults(nodes[28], exits, tail[3], tail[4], connect)
  nodes.slice(29, 33).forEach((node, index) => {
    place(node, 1080, 600 - 120 * index)
    connect(nodes[28 + index], node, index ? 0 : 1, index ? 2 : 3)
  })
  if (nodes.length === 33) return
  const [gate, deny, allowed, increase, finish] = nodes.slice(33)
  place(gate, 1080, 120)
  place(deny, 1080, 20)
  place(allowed, 1300, 120)
  place(increase, 1520, 120)
  place(finish, 1300, 20)
  connect(nodes[32], gate, 0, 2)
  connect(gate, deny, 0, 2)
  connect(gate, allowed, 1, 3)
  connect(allowed, increase, 1, 3)
  connect(allowed, finish, 0, 2)
  connect(deny, finish, 1, 3)
  connect(increase, finish, 0, 1, [[increase.x, finish.y]])
}

export function layoutArchivedSample(graph, defaultType) {
  const { nodes, edges } = graph || {}
  if (!Array.isArray(nodes) || !Array.isArray(edges) || (defaultType && defaultType !== 'polyline')) return graph
  const first = nodes.find(n => n.type === 'start-event')?.id
  if (first !== pricingStart && first !== creditStart && first !== 'start') return graph
  if (![8, 9, 10, 13, 14, 28, 33, 38].includes(nodes.length)) return graph
  const name = signatures.get(geometrySignature(graph))
  if (!name) return graph
  const result = { ...graph, nodes: nodes.map(n => ({ ...n })), edges: edges.map(e => ({ ...e })) }
  const connect = router(result.edges)
  if (name === 'labels' || name === 'placedAdmission') {
    if (name === 'placedAdmission') {
      const hub = result.nodes.find(n => n.properties.nodeName === '授信结论分层')
      const byId = new Map(result.nodes.map(n => [n.id, n]))
      const branches = result.edges.filter(e => e.targetNodeId === hub.id).map(e => byId.get(e.sourceNodeId))
      const returned = branches.reduce((bottom, n) => n.y > bottom.y ? n : bottom)
      const approval = result.edges.find(e => e.targetNodeId === returned.id)
      mergeAdmissionResults(hub, branches.filter(n => n !== returned), byId.get(approval.sourceNodeId), returned, connect)
      const outgoing = result.edges.find(e => e.sourceNodeId === hub.id)
      connect(hub, byId.get(outgoing.targetNodeId), 1, 3)
    }
    for (const edge of result.edges) {
      if (!edge.text?.value) continue
      const [x, y] = branchLabel(edge.pointsList)
      edge.text = { ...edge.text, x, y }
    }
    return result
  }
  if (name === 'pricing') layoutPricing(result.nodes, result.edges, connect)
  else if (name === 'kyc') layoutKyc(result.nodes, result.edges, connect)
  else if (name === 'whitelist') layoutWhitelist(result.nodes, connect)
  else layoutAdmission(result.nodes, connect)
  return result
}
