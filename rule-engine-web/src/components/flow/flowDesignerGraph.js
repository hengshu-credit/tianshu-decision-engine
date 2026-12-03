import { getEndNodeAppearance, normalizeEndScope } from '@/utils/endNodeScope'
import { hasUsableConditionLeaf, normalizeConditionTreeOperands, previewConditionTreeExpression } from '@/utils/decisionConditionTree'
import { graphContainsDirectedCycle } from '@/utils/flowGraphCycle'

export const FLOW_THEME_COLOR = 'var(--el-color-primary)'
export const ANCHOR_CLICK_TOLERANCE = 10
export const DYNAMIC_GROUP_STYLE = Object.freeze({
  fill: 'var(--tianshu-designer-accent-bg)',
  stroke: 'var(--tianshu-designer-accent-border)',
  strokeWidth: 2,
})
export const DYNAMIC_GROUP_TEXT_STYLE = Object.freeze({
  color: 'var(--tianshu-text-primary)',
  fontSize: 14,
  fontWeight: 600,
})

function applyDynamicGroupTheme(node) {
  if (!node || (node.type !== 'dynamic-group' && !(node.properties && node.properties.isGroup))) return node
  node.properties = {
    ...(node.properties || {}),
    style: { ...DYNAMIC_GROUP_STYLE, ...(node.properties && node.properties.style) },
    textStyle: { ...DYNAMIC_GROUP_TEXT_STYLE, ...(node.properties && node.properties.textStyle) },
  }
  return node
}

const COMMON_MENU_OPTIONS = [
  { type: 'exclusive-gateway', label: '条件判断', icon: 'Sort', color: '#FA8C16' },
  { type: 'script-task', label: '执行动作', icon: 'Document', color: '#2F54EB' },
  { type: 'end-event', label: '结束', icon: 'Remove', color: '#FF4D4F' }
]

export const FLOW_MENU_OPTIONS = {
  flow: [COMMON_MENU_OPTIONS[0], COMMON_MENU_OPTIONS[1], { type: 'join-gateway', label: '聚合', icon: 'CopyDocument', color: '#8C8C8C' }, COMMON_MENU_OPTIONS[2]],
  tree: COMMON_MENU_OPTIONS
}

/**
 * 清理设计器属性编辑器中的当前焦点。
 *
 * LogicFlow 的画布空白区域本身不会接管浏览器焦点，内容选择器关闭后
 * 引用输入框因此仍会保持焦点，导致用户点击空白处时看起来仍处于输入态。
 */
export function blurActiveDesignerControl() {
  if (typeof document === 'undefined') return false
  const active = document.activeElement
  if (!active || active === document.body) return false

  const isControl =
    (typeof active.matches === 'function' &&
      active.matches('input, textarea, select, [contenteditable="true"]')) ||
    (typeof active.closest === 'function' &&
      active.closest('.el-input, .el-select, .var-picker-wrap, .operand-picker'))
  if (!isControl || typeof active.blur !== 'function') return false

  active.blur()
  return true
}

export function isDesignerInteractiveTarget(target) {
  if (!target || typeof target.closest !== 'function') return false
  return Boolean(
    target.closest(
      'input, textarea, select, button, [role="button"], [contenteditable="true"], ' +
        '.el-input, .el-select, .var-picker-wrap, .el-popper'
    )
  )
}

const DIRECTION_VECTOR = {
  top: { x: 0, y: -1 },
  right: { x: 1, y: 0 },
  bottom: { x: 0, y: 1 },
  left: { x: -1, y: 0 }
}

const ANCHOR_DIRECTIONS = ['top', 'right', 'bottom', 'left']

const OPPOSITE_DIRECTION = { top: 'bottom', right: 'left', bottom: 'top', left: 'right' }
const LAYOUT_GRID_SIZE = 20
// 公共主干与目标端口之间留出半个执行动作节点的宽度。
export const MERGE_ENTRY_GAP = 80

const DEFAULT_LAYOUT_OPTIONS = {
  horizontalGap: 240,
  // 偶数分支的半间距也须落在 LogicFlow 的 20px 网格上。
  verticalGap: 160,
  collisionGap: 36,
  maxCollisionAttempts: 100,
  rootColumns: 3,
}

const TOOLBAR_LAYOUT = {
  originX: 400,
  originY: 300,
  columns: 4,
  horizontalGap: 220,
  verticalGap: 140,
}

function getPointerPosition(payload) {
  const event = payload && payload.e
  if (!event || !Number.isFinite(event.clientX) || !Number.isFinite(event.clientY)) return null
  return { x: event.clientX, y: event.clientY }
}

export function createAnchorGesture(payload) {
  const point = getPointerPosition(payload)
  if (!point) return null
  return {
    startX: point.x,
    startY: point.y,
    maxDistance: 0
  }
}

export function updateAnchorGesture(gesture, payload) {
  const point = getPointerPosition(payload)
  if (!gesture || !point) return gesture
  const distance = Math.hypot(point.x - gesture.startX, point.y - gesture.startY)
  return {
    ...gesture,
    maxDistance: Math.max(gesture.maxDistance, distance)
  }
}

export function isAnchorClickGesture(gesture) {
  return Boolean(gesture && gesture.maxDistance <= ANCHOR_CLICK_TOLERANCE)
}

export function resolveAnchorDirection(anchor, node) {
  const deltaX = anchor.x - node.x
  const deltaY = anchor.y - node.y
  if (Math.abs(deltaX) > Math.abs(deltaY)) return deltaX >= 0 ? 'right' : 'left'
  return deltaY >= 0 ? 'bottom' : 'top'
}

function cloneGraphData(graph) {
  return JSON.parse(JSON.stringify(graph || { nodes: [], edges: [] }))
}

function resolveAnchorIdDirection(anchorId) {
  const match = String(anchorId || '').match(/_(\d+)$/)
  return match ? ANCHOR_DIRECTIONS[match[1]] || null : null
}

function resolveStoredAnchorDirection(edge, node, role) {
  if (!edge || !node) return null
  const point = role === 'source' ? edge.startPoint : edge.endPoint
  if (point && Number.isFinite(point.x) && Number.isFinite(point.y) &&
    (Math.abs(point.x - node.x) > 1 || Math.abs(point.y - node.y) > 1)) {
    return resolveAnchorDirection(point, node)
  }
  return resolveAnchorIdDirection(role === 'source' ? edge.sourceAnchorId : edge.targetAnchorId)
}

function fallbackDirection(sourceNode, targetNode) {
  const deltaX = targetNode.x - sourceNode.x
  const deltaY = targetNode.y - sourceNode.y
  if (Math.abs(deltaX) >= Math.abs(deltaY)) return { x: deltaX >= 0 ? 1 : -1, y: 0 }
  return { x: 0, y: deltaY >= 0 ? 1 : -1 }
}

function mergeAxis(sourceValue, targetValue, fallbackValue) {
  if (sourceValue && targetValue && sourceValue !== targetValue) return sourceValue
  return sourceValue || targetValue || fallbackValue || 0
}

export function resolveEdgeDirections(edge, sourceNode, targetNode) {
  const sourceDirection = resolveStoredAnchorDirection(edge, sourceNode, 'source')
  const targetDirection = resolveStoredAnchorDirection(edge, targetNode, 'target')
  const sourceVector = DIRECTION_VECTOR[sourceDirection] || { x: 0, y: 0 }
  const targetVector = DIRECTION_VECTOR[targetDirection] || { x: 0, y: 0 }
  const fallback = fallbackDirection(sourceNode, targetNode)
  const hasAnchorConstraint = Boolean(sourceDirection || targetDirection)
  const x = mergeAxis(sourceVector.x, -targetVector.x, hasAnchorConstraint ? 0 : fallback.x)
  const y = mergeAxis(sourceVector.y, -targetVector.y, hasAnchorConstraint ? 0 : fallback.y)
  return {
    x: x || (y ? 0 : fallback.x),
    y: y || (x ? 0 : fallback.y),
    sourceDirection,
    targetDirection
  }
}

function getLayoutNodeSize(node) {
  const properties = node.properties || {}
  if (node.type === 'dynamic-group' || properties.isGroup) {
    return {
      width: properties.width || node.width || 200,
      height: properties.height || node.height || 120
    }
  }
  if (node.type === 'script-task') return { width: 160, height: 42 }
  if (node.type === 'exclusive-gateway' || node.type === 'join-gateway') return { width: 56, height: 56 }
  return { width: 50, height: 50 }
}

function overlapsPlacedNode(candidate, node, placed, gap) {
  const size = getLayoutNodeSize(node)
  return placed.some(item => {
    const placedSize = getLayoutNodeSize(item.node)
    return Math.abs(candidate.x - item.x) < (size.width + placedSize.width) / 2 + gap &&
      Math.abs(candidate.y - item.y) < (size.height + placedSize.height) / 2 + gap
  })
}

function collisionOffset(attempt, direction, options) {
  if (attempt === 0) return { x: 0, y: 0 }
  if (direction.x || direction.y) {
    const step = Math.ceil(attempt / 2)
    const sign = attempt % 2 === 1 ? 1 : -1
    return direction.x
      ? { x: 0, y: sign * step * options.verticalGap }
      : { x: sign * step * options.horizontalGap, y: 0 }
  }
  const step = Math.ceil(attempt / 2)
  const sign = attempt % 2 === 1 ? 1 : -1
  return { x: sign * step * options.horizontalGap, y: step * options.verticalGap }
}

function findNonOverlappingPosition(base, node, placed, direction, options) {
  for (let attempt = 0; attempt <= options.maxCollisionAttempts; attempt++) {
    const offset = collisionOffset(attempt, direction, options)
    const candidate = { x: base.x + offset.x, y: base.y + offset.y }
    if (!overlapsPlacedNode(candidate, node, placed, options.collisionGap)) return candidate
  }
  return base
}

export function edgePriority(edge, fallbackIndex = 0) {
  const value = Number(edge?.properties?.priority)
  return Number.isFinite(value) ? value : (fallbackIndex + 1) * 10
}

function branchOffsets(nodes, edges, byId, directions, incoming, options) {
  const sourceCounts = new Map()
  const priorities = new Map()
  const groups = new Map(nodes.map(node => [node.id, new Map()]))
  edges.forEach(edge => {
    const direction = directions.get(edge)
    const key = edge.sourceAnchorId || direction.sourceDirection || `${direction.x}:${direction.y}`
    const sourceIndex = sourceCounts.get(edge.sourceNodeId) || 0
    sourceCounts.set(edge.sourceNodeId, sourceIndex + 1)
    priorities.set(edge, edgePriority(edge, sourceIndex))
    const outgoing = groups.get(edge.sourceNodeId)
    if (!outgoing.has(key)) outgoing.set(key, [])
    outgoing.get(key).push(edge)
  })
  const crossAxis = group => {
    const direction = directions.get(group[0])
    return ['top', 'bottom'].includes(direction.sourceDirection) || !direction.x ? 'x' : 'y'
  }
  const targets = (group, axis) => {
    if (byId.get(group[0].sourceNodeId).type === 'exclusive-gateway') {
      const ordered = [...group].sort((a, b) => priorities.get(a) - priorities.get(b))
      return [...new Set(ordered.map(edge => edge.targetNodeId))]
    }
    return [...new Set(group.map(edge => edge.targetNodeId))].sort((a, b) =>
      byId.get(a)[axis] - byId.get(b)[axis] || String(a).localeCompare(String(b), 'en', { numeric: true }))
  }
  const spacing = (extents, axis) => {
    const minimum = axis === 'x' ? options.horizontalGap : options.verticalGap
    const required = Math.max(minimum, ...extents.slice(1).map((extent, index) => (extent + extents[index]) / 2))
    const step = LAYOUT_GRID_SIZE * 2
    return Math.ceil(required / step) * step // 半间距仍落在网格上。
  }
  const spans = { x: new Map(), y: new Map() }
  const span = (id, axis, visiting = new Set()) => {
    const size = getLayoutNodeSize(byId.get(id))
    let extent = (axis === 'x' ? size.width : size.height) + options.collisionGap
    if (visiting.has(id)) return extent
    // 共享汇合节点的后续子树只排一次，不计入每条入分支的宽度。
    if (new Set(incoming.get(id).map(edge => edge.sourceNodeId)).size > 1) return extent
    if (spans[axis].has(id)) return spans[axis].get(id)
    const next = new Set([...visiting, id])
    groups.get(id).forEach(group => {
      if (crossAxis(group) !== axis) return
      const extents = targets(group, axis).map(child => span(child, axis, next))
      const step = spacing(extents, axis)
      extent = Math.max(extent, ...extents.map((childExtent, index) => childExtent + 2 * Math.abs(index - (extents.length - 1) / 2) * step))
    })
    spans[axis].set(id, extent)
    return extent
  }
  const offsets = new Map()
  groups.forEach(outgoing => outgoing.forEach(group => {
    const axis = crossAxis(group)
    const children = targets(group, axis)
    const step = spacing(children.map(id => span(id, axis)), axis)
    group.forEach(edge => {
      const source = byId.get(edge.sourceNodeId)
      const target = byId.get(edge.targetNodeId)
      const sourceOffset = Number.isFinite(edge.startPoint?.[axis]) ? edge.startPoint[axis] - source[axis] : 0
      const targetOffset = Number.isFinite(edge.endPoint?.[axis]) ? edge.endPoint[axis] - target[axis] : 0
      offsets.set(edge, { axis, value: (children.indexOf(target.id) - (children.length - 1) / 2) * step + sourceOffset - targetOffset })
    })
  }))
  return offsets
}

function mergeIncomingPositions(candidates) {
  const position = {}
  for (const axis of ['x', 'y']) {
    const average = candidates.reduce((sum, candidate) => sum + candidate[axis], 0) / candidates.length
    const lower = Math.max(-Infinity, ...candidates.filter(candidate => candidate.direction[axis] > 0).map(candidate => candidate[axis]))
    const upper = Math.min(Infinity, ...candidates.filter(candidate => candidate.direction[axis] < 0).map(candidate => candidate[axis]))
    position[axis] = lower <= upper ? Math.max(lower, Math.min(upper, average)) : average
  }
  return position
}

function compactGridPosition(index, origin, columns, horizontalGap, verticalGap) {
  return {
    x: origin.x + (index % columns) * horizontalGap,
    y: origin.y + Math.floor(index / columns) * verticalGap,
  }
}

function getStableTopologicalOrder(nodes, edges) {
  const stableOrder = new Map(nodes.map((node, index) => [node.id, index]))
  const indegree = new Map(nodes.map(node => [node.id, 0]))
  const outgoing = new Map(nodes.map(node => [node.id, []]))
  edges.forEach(edge => {
    indegree.set(edge.targetNodeId, indegree.get(edge.targetNodeId) + 1)
    outgoing.get(edge.sourceNodeId).push(edge)
  })
  const queue = nodes.filter(node => indegree.get(node.id) === 0)
    .sort((a, b) => stableOrder.get(a.id) - stableOrder.get(b.id))
  const result = []
  while (queue.length) {
    const node = queue.shift()
    result.push(node)
    outgoing.get(node.id).forEach(edge => {
      const nextIndegree = indegree.get(edge.targetNodeId) - 1
      indegree.set(edge.targetNodeId, nextIndegree)
      if (nextIndegree === 0) {
        queue.push(nodes[stableOrder.get(edge.targetNodeId)])
        queue.sort((a, b) => stableOrder.get(a.id) - stableOrder.get(b.id))
      }
    })
  }
  nodes.forEach(node => {
    if (!result.some(item => item.id === node.id)) result.push(node)
  })
  return result
}

function refreshDynamicGroupBounds(nodes) {
  const byId = new Map(nodes.map(node => [node.id, node]))
  nodes.filter(node => node.type === 'dynamic-group' || (node.properties && node.properties.isGroup)).forEach(group => {
    applyDynamicGroupTheme(group)
    const members = ((group.properties && group.properties.children) || [])
      .map(id => byId.get(id))
      .filter(Boolean)
    const models = members.map(node => {
      const size = getLayoutNodeSize(node)
      return { x: node.x, y: node.y, width: size.width, height: size.height }
    })
    const bounds = calculateGroupBounds(models)
    if (!bounds) return
    group.x = bounds.x
    group.y = bounds.y
    group.properties = {
      ...(group.properties || {}),
      width: bounds.width,
      height: bounds.height
    }
  })
}

function clearEdgeGeometry(edge) {
  delete edge.startPoint
  delete edge.endPoint
  delete edge.pointsList
  delete edge.points
  if (edge.text && typeof edge.text === 'object') edge.text = edge.text.value || ''
}

function layoutAnchorOffset(node, direction) {
  const size = getLayoutNodeSize(node)
  const vector = DIRECTION_VECTOR[direction]
  return { x: vector.x * size.width / 2, y: vector.y * size.height / 2 }
}

// 布局以节点的四个实际端口为准；旧版制品可能同时保存了拖动前的端点坐标。
function setLayoutAnchor(edge, node, role, direction) {
  edge[role + 'AnchorId'] = node.id + '_' + ANCHOR_DIRECTIONS.indexOf(direction)
  const offset = layoutAnchorOffset(node, direction)
  edge[role === 'source' ? 'startPoint' : 'endPoint'] = { x: node.x + offset.x, y: node.y + offset.y }
}

function prepareLayoutAnchors(edges, byId, incoming) {
  edges.forEach(edge => {
    const source = byId.get(edge.sourceNodeId)
    const target = byId.get(edge.targetNodeId)
    const sourceDirection = resolveAnchorIdDirection(edge.sourceAnchorId) || resolveStoredAnchorDirection(edge, source, 'source')
    const targetDirection = resolveAnchorIdDirection(edge.targetAnchorId) || resolveStoredAnchorDirection(edge, target, 'target')
    const fallback = fallbackDirection(source, target)
    const horizontal = fallback.x > 0 ? 'right' : 'left'
    const vertical = fallback.y > 0 ? 'bottom' : 'top'
    const direction = sourceDirection || OPPOSITE_DIRECTION[targetDirection] || (fallback.x ? horizontal : vertical)
    setLayoutAnchor(edge, source, 'source', direction)
    setLayoutAnchor(edge, target, 'target', targetDirection || OPPOSITE_DIRECTION[direction])
  })
  // 同向汇合的并行分支使用同一个迎向来线的入口，让聚合节点回到各分支中间。
  const merges = []
  incoming.forEach((entries, id) => {
    if (entries.length < 2) return
    const byDirection = new Map()
    for (const edge of entries) {
      if (edge.type && edge.type !== 'polyline') continue
      const direction = resolveAnchorIdDirection(edge.sourceAnchorId)
      if (!byDirection.has(direction)) byDirection.set(direction, [])
      byDirection.get(direction).push(edge)
    }
    byDirection.forEach((group, direction) => {
      if (new Set(group.map(edge => edge.sourceNodeId)).size < 2) return
      group.forEach(edge => setLayoutAnchor(edge, byId.get(id), 'target', OPPOSITE_DIRECTION[direction]))
      const polylines = group.filter(edge => edge.type === 'polyline')
      if (new Set(polylines.map(edge => edge.sourceNodeId)).size > 1) merges.push(polylines)
    })
  })
  return merges
}

export function branchCaption(properties = {}, legacyText = '') {
  const name = properties.conditionName?.trim()
  let expression = properties.conditionExpr?.trim()
  if (!expression && properties.conditionConfig) {
    try {
      const value = properties.conditionConfig
      const tree = normalizeConditionTreeOperands(typeof value === 'string' ? JSON.parse(value) : cloneGraphData(value))
      if (tree?.children?.length) {
        expression = hasUsableConditionLeaf(tree) && previewConditionTreeExpression(tree).expression || '条件未完成'
      }
    } catch {
      expression = '请检查条件配置'
    }
  }
  // 标签只展示摘要；条件名称和完整表达式始终保留在属性面板中。
  const summary = value => {
    const chars = Array.from(value)
    return chars.length <= 24 ? value : chars.slice(0, 23).join('') + '…'
  }
  if (!expression) return summary(name || legacyText || '默认分支')
  if (!name || name === expression) return summary(expression)
  return summary(name) + '\n' + summary(expression)
}

function orthogonalRoute(start, end, axis, lane) {
  const points = [start, { ...start, [axis]: lane }, { ...end, [axis]: lane }, end]
  const result = []
  points.forEach(point => {
    const last = result.at(-1)
    if (last && last.x === point.x && last.y === point.y) return
    const previous = result.at(-2)
    if (previous && (previous.x === last.x && last.x === point.x || previous.y === last.y && last.y === point.y)) result.pop()
    result.push(point)
  })
  return result
}

function routeCrossesNode(points, node) {
  const size = getLayoutNodeSize(node)
  const left = node.x - size.width / 2, right = node.x + size.width / 2
  const top = node.y - size.height / 2, bottom = node.y + size.height / 2
  return points.slice(1).some((point, index) => {
    const previous = points[index]
    return previous.x === point.x
      ? point.x > left && point.x < right && Math.max(previous.y, point.y) > top && Math.min(previous.y, point.y) < bottom
      : point.y > top && point.y < bottom && Math.max(previous.x, point.x) > left && Math.min(previous.x, point.x) < right
  })
}

function snapCoordinate(value, gridSize) {
  return gridSize > 0 ? Math.round(value / gridSize) * gridSize : value
}

function setLayoutRoute(edge, points, axis, lane, branchEnd) {
  edge.pointsList = points
  edge.startPoint = points[0]
  edge.endPoint = points.at(-1)
  if (!edge.text) return
  const value = typeof edge.text === 'string' ? edge.text : edge.text.value
  if (branchEnd) {
    edge.text = { value, ...branchEnd, [axis]: (branchEnd[axis] + lane) / 2 }
  } else if (points.length === 2) {
    edge.text = { value, x: (points[0].x + points[1].x) / 2, y: (points[0].y + points[1].y) / 2 }
  }
}

// 同侧分出的远端分支先转弯，让每条分支的独立线段都能标注条件。
function separateOutgoingBranches(edges, routes, crossesOtherNode) {
  const groups = new Map()
  for (const edge of edges) {
    const route = routes.get(edge)
    if (!route || edge.pointsList?.length !== 4) continue
    const { axis } = route
    const cross = axis === 'x' ? 'y' : 'x'
    const common = edge.startPoint
    const other = edge.endPoint
    const offset = other[cross] - common[cross]
    const key = JSON.stringify([edge.sourceNodeId,
      common.x, common.y, axis, edge.pointsList[1][axis], Math.sign(offset)])
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push({ edge, common, other, axis, distance: Math.abs(offset) })
  }

  for (const branches of groups.values()) {
    if (branches.length < 2) continue
    branches.sort((a, b) => b.distance - a.distance)
    const corridor = Math.min(...branches.map(({ common, other, axis }) => Math.abs(common[axis] - other[axis])))
    const spacing = Math.min(16, corridor / (branches.length + 1))
    const lanes = branches.map(({ common, other, axis }, i) =>
      common[axis] + Math.sign(other[axis] - common[axis]) * (i + 1) * spacing)
    const paths = branches.map(({ edge, axis }, i) => orthogonalRoute(edge.startPoint, edge.endPoint, axis, lanes[i]))
    // 保留已经验证过的路径，若新通道会穿过其他节点就不移动这一组。
    if (branches.some(({ edge }, i) => crossesOtherNode(edge, paths[i]))) continue
    branches.forEach(({ edge, axis, other }, i) => {
      setLayoutRoute(edge, paths[i], axis, lanes[i], other)
    })
  }
}

// 汇合通道沿出边方向位于最靠前的来源端口与目标端口之间。
function preferredMergeLane(lower, upper) {
  return upper - Math.min(MERGE_ENTRY_GAP, (upper - lower) / 2)
}

function routeIncomingBranches(group, nodes, anchors, endpoint, crossesOtherNode) {
  const vector = DIRECTION_VECTOR[anchors.get(group[0]).sourceDirection]
  const axis = vector.x ? 'x' : 'y', sign = vector[axis]
  const end = endpoint(group[0], 'target')
  const starts = group.map(edge => endpoint(edge, 'source'))
  const lower = Math.max(...starts.map(p => p[axis] * sign)), upper = end[axis] * sign
  if (lower >= upper) return
  const tryLane = projected => {
    const lane = projected * sign
    const paths = starts.map(start => orthogonalRoute(start, end, axis, lane))
    if (paths.some((path, i) => crossesOtherNode(group[i], path))) return false
    group.forEach((edge, i) => setLayoutRoute(edge, paths[i], axis, lane, starts[i]))
    return true
  }
  if (tryLane(preferredMergeLane(lower, upper))) return

  // 主干越过节点边界才会改变碰撞结果。只需试边界之间的空隙，窄于一格也可汇合。
  const boundaries = [lower, upper]
  for (const node of nodes) {
    const size = getLayoutNodeSize(node)
    const radius = (axis === 'x' ? size.width : size.height) / 2
    for (const boundary of [node[axis] * sign - radius, node[axis] * sign + radius]) {
      if (boundary > lower && boundary < upper) boundaries.push(boundary)
    }
  }
  boundaries.sort((a, b) => b - a)
  for (let i = 1; i < boundaries.length; i++) {
    if (boundaries[i] < boundaries[i - 1] && tryLane((boundaries[i] + boundaries[i - 1]) / 2)) return
  }
}

function routeLayoutEdges(nodes, edges, byId, anchors, merges, options) {
  const groups = new Map()
  edges.forEach(edge => {
    const anchor = anchors.get(edge)
    // 直线、弧线及混合方向锚点继续使用各自的路由器。
    if (edge.type !== 'polyline' || OPPOSITE_DIRECTION[anchor.sourceDirection] !== anchor.targetDirection) return
    const key = JSON.stringify([edge.sourceNodeId, edge.sourceAnchorId || anchor.sourceDirection])
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(edge)
  })
  const endpoint = (edge, role) => {
    const node = byId.get(role === 'source' ? edge.sourceNodeId : edge.targetNodeId)
    const offset = anchors.get(edge)[role]
    return { x: node.x + offset.x, y: node.y + offset.y }
  }
  const crossesOtherNode = (edge, points) => nodes.some(node =>
    node.id !== edge.sourceNodeId && node.id !== edge.targetNodeId && routeCrossesNode(points, node))
  const routes = new Map()
  groups.forEach(group => {
    const direction = DIRECTION_VECTOR[anchors.get(group[0]).sourceDirection]
    const axis = direction.x ? 'x' : 'y'
    const crossAxis = axis === 'x' ? 'y' : 'x'
    const sign = direction[axis]
    const lower = Math.max(...group.map(edge => endpoint(edge, 'source')[axis] * sign)) + LAYOUT_GRID_SIZE
    const upper = Math.min(...group.map(edge => endpoint(edge, 'target')[axis] * sign)) - LAYOUT_GRID_SIZE
    // 主干使用双倍网格间距，两侧主干的中点仍能精确落在节点网格上。
    const step = LAYOUT_GRID_SIZE * 2
    // 条件标签使用分叉以后、靠近各自目标的独立线段。
    const hasCaption = group.length > 1 && group.some(edge => edge.text)
    const preferred = hasCaption ? lower + (upper - lower) / 3 : upper
    const projectedLane = Math.max(Math.ceil(lower / step) * step, Math.floor(preferred / step) * step)
    if (projectedLane > upper) return
    const lane = projectedLane * sign
    const bent = group.some(edge => endpoint(edge, 'source')[crossAxis] !== endpoint(edge, 'target')[crossAxis])
    if (group.some(edge => crossesOtherNode(edge, orthogonalRoute(endpoint(edge, 'source'), endpoint(edge, 'target'), axis, lane)))) return
    group.forEach(edge => routes.set(edge, { axis, sign, lane, bent }))
  })

  const mergeTargets = new Set(merges.map(group => group[0].targetNodeId))
  nodes.forEach(node => {
    const incoming = edges.filter(edge => edge.targetNodeId === node.id)
    const outgoing = edges.filter(edge => edge.sourceNodeId === node.id)
    if (!incoming.length || !outgoing.length || incoming.length === 1 && outgoing.length === 1) return
    const connected = [...incoming, ...outgoing].map(edge => routes.get(edge))
    const reference = connected[0]
    if (!reference || connected.some(route => !route || route.axis !== reference.axis || route.sign !== reference.sign)) return
    if (!incoming.some(edge => routes.get(edge).bent) || !outgoing.some(edge => routes.get(edge).bent)) return
    const { axis, sign } = reference
    if (mergeTargets.has(node.id)) {
      // 入线按目标端口预留直段；将出线主干对称放置，保持拓扑布局分配的节点间距。
      const lower = Math.max(...incoming.map(edge => endpoint(edge, 'source')[axis] * sign))
      const upper = endpoint(incoming[0], 'target')[axis] * sign
      if (lower >= upper) return
      const lane = 2 * node[axis] - preferredMergeLane(lower, upper) * sign
      if (outgoing.every(edge => (endpoint(edge, 'target')[axis] - lane) * sign >= LAYOUT_GRID_SIZE &&
        !crossesOtherNode(edge, orthogonalRoute(endpoint(edge, 'source'), endpoint(edge, 'target'), axis, lane)))) {
        outgoing.forEach(edge => { routes.get(edge).lane = lane })
      }
      return
    }
    const before = Math.max(...incoming.map(edge => routes.get(edge).lane * sign))
    const after = Math.min(...outgoing.map(edge => routes.get(edge).lane * sign))
    const size = getLayoutNodeSize(node)
    if (after - before < (axis === 'x' ? size.width : size.height) + LAYOUT_GRID_SIZE * 2) return
    const candidate = { x: node.x, y: node.y, [axis]: snapCoordinate((before + after) / 2 * sign, options.gridSize) }
    const others = nodes.filter(other => other.id !== node.id).map(other => ({ node: other, x: other.x, y: other.y }))
    if (!overlapsPlacedNode(candidate, node, others, options.collisionGap)) {
      node[axis] = candidate[axis]
    }
  })

  groups.forEach(group => {
    const route = routes.get(group[0])
    if (!route) return
    const paths = group.map(edge => orthogonalRoute(endpoint(edge, 'source'), endpoint(edge, 'target'), route.axis, route.lane))
    if (group.some((edge, index) => crossesOtherNode(edge, paths[index]))) return
    group.forEach((edge, index) => {
      const path = paths[index]
      setLayoutRoute(edge, path, route.axis, route.lane, group.length > 1 ? path.at(-1) : null)
    })
  })
  separateOutgoingBranches(edges, routes, crossesOtherNode)
  merges.forEach(group => routeIncomingBranches(group, nodes, anchors, endpoint, crossesOtherNode))
}

export function layoutGraphByAnchors(graph, layoutOptions = {}) {
  const result = cloneGraphData(graph)
  const options = { ...DEFAULT_LAYOUT_OPTIONS, ...layoutOptions }
  const businessNodes = (result.nodes || []).filter(node => node.type !== 'dynamic-group' && !(node.properties && node.properties.isGroup))
  const byId = new Map(businessNodes.map(node => [node.id, node]))
  const edges = (result.edges || []).filter(edge => byId.has(edge.sourceNodeId) && byId.has(edge.targetNodeId))
  const incoming = new Map(businessNodes.map(node => [node.id, []]))
  edges.forEach(edge => incoming.get(edge.targetNodeId).push(edge))
  const merges = prepareLayoutAnchors(edges, byId, incoming)
  const branchGaps = new Map()
  edges.forEach(edge => {
    if (byId.get(edge.sourceNodeId).type !== 'exclusive-gateway') return
    const legacyText = typeof edge.text === 'string' ? edge.text : edge.text?.value
    const caption = branchCaption(edge.properties, legacyText)
    edge.text = caption
    const width = Math.max(...caption.split('\n').map(line => Array.from(line).reduce(
      (sum, ch) => sum + (ch.charCodeAt(0) < 128 ? 9 : 12), 0)))
    branchGaps.set(edge.sourceNodeId, Math.max(branchGaps.get(edge.sourceNodeId) || 0,
      Math.ceil((width + 200) / 40) * 40))
  })
  const edgeDirections = new Map(edges.map(edge => [
    edge,
    resolveEdgeDirections(edge, byId.get(edge.sourceNodeId), byId.get(edge.targetNodeId))
  ]))
  const anchors = new Map(edges.map(edge => {
    const direction = edgeDirections.get(edge)
    const { sourceDirection, targetDirection } = direction
    return [edge, {
      sourceDirection,
      targetDirection,
      source: layoutAnchorOffset(byId.get(edge.sourceNodeId), sourceDirection),
      target: layoutAnchorOffset(byId.get(edge.targetNodeId), targetDirection),
    }]
  }))
  const offsets = branchOffsets(businessNodes, edges, byId, edgeDirections, incoming, options)
  const mergeGaps = new Map()
  for (const group of merges) {
    for (const edge of group) {
      const anchor = anchors.get(edge)
      const axis = DIRECTION_VECTOR[anchor.sourceDirection].x ? 'x' : 'y'
      const gap = axis === 'x' ? 'horizontalGap' : 'verticalGap'
      // 调用方主动缩短层距时保留紧凑布局，狭窄通道在路由时取中点。
      if (options[gap] < DEFAULT_LAYOUT_OPTIONS[gap]) continue
      const required = Math.abs(anchor.source[axis]) + Math.abs(anchor.target[axis]) + 2 * MERGE_ENTRY_GAP
      const step = options.gridSize
      mergeGaps.set(edge, step > 0 ? Math.ceil(required / step) * step : required)
    }
  }
  const positions = new Map()
  const placed = []
  const roots = businessNodes.filter(node => !incoming.get(node.id).length)
  const rootOrigin = (roots.length ? roots : businessNodes).reduce((origin, node) => ({
    x: Math.min(origin.x, node.x),
    y: Math.min(origin.y, node.y),
  }), { x: Number.POSITIVE_INFINITY, y: Number.POSITIVE_INFINITY })
  let rootIndex = 0

  getStableTopologicalOrder(businessNodes, edges).forEach(node => {
    const candidates = incoming.get(node.id).filter(edge => positions.has(edge.sourceNodeId)).map(edge => {
      const source = positions.get(edge.sourceNodeId)
      const direction = edgeDirections.get(edge)
      const offset = offsets.get(edge)
      const position = {
        x: source.x + direction.x * Math.max(options.horizontalGap, branchGaps.get(edge.sourceNodeId) || 0, mergeGaps.get(edge) || 0),
        y: source.y + direction.y * Math.max(options.verticalGap, mergeGaps.get(edge) || 0),
        direction,
      }
      position[offset.axis] += offset.value
      return position
    })
    const base = candidates.length
      ? mergeIncomingPositions(candidates)
      : compactGridPosition(
          rootIndex++,
          rootOrigin,
          options.rootColumns,
          options.horizontalGap,
          options.verticalGap
        )
    const layoutDirection = candidates[0]?.direction || { x: 0, y: 0 }
    const position = findNonOverlappingPosition(base, node, placed, layoutDirection, options)
    position.x = snapCoordinate(position.x, options.gridSize)
    position.y = snapCoordinate(position.y, options.gridSize)
    node.x = position.x
    node.y = position.y
    positions.set(node.id, position)
    placed.push({ node, ...position })
  })

  ;(result.edges || []).forEach(clearEdgeGeometry)
  routeLayoutEdges(businessNodes, edges, byId, anchors, merges, options)
  refreshDynamicGroupBounds(result.nodes || [])
  return result
}

export function findToolbarNodePosition(nodes, layoutOptions = {}) {
  const options = { ...TOOLBAR_LAYOUT, ...layoutOptions }
  const graphNodes = nodes || []
  for (let index = 0; index < 200; index++) {
    const candidate = compactGridPosition(
      index,
      { x: options.originX, y: options.originY },
      options.columns,
      options.horizontalGap,
      options.verticalGap
    )
    const occupied = graphNodes.some(node =>
      Math.abs(node.x - candidate.x) < 180 &&
      Math.abs(node.y - candidate.y) < 100
    )
    if (!occupied) return candidate
  }
  return compactGridPosition(
    graphNodes.length,
    { x: options.originX, y: options.originY },
    options.columns,
    options.horizontalGap,
    options.verticalGap
  )
}

export function findAvailableNodePosition(nodes, sourceNode, direction, distance = 180) {
  const vector = DIRECTION_VECTOR[direction] || DIRECTION_VECTOR.bottom
  const graphNodes = nodes || []
  for (let step = 1; step <= 50; step++) {
    const position = {
      x: sourceNode.x + vector.x * distance * step,
      y: sourceNode.y + vector.y * distance * step
    }
    const occupied = graphNodes.some(node => node.id !== sourceNode.id && Math.abs(node.x - position.x) < 140 && Math.abs(node.y - position.y) < 100)
    if (!occupied) return position
  }
  return {
    x: sourceNode.x + vector.x * distance * 51,
    y: sourceNode.y + vector.y * distance * 51
  }
}

export function createFlowNodeData(type, { x, y, terminationScope } = {}) {
  const scope = normalizeEndScope(terminationScope)
  const labelMap = {
    'start-event': '开始',
    'end-event': getEndNodeAppearance(scope).name,
    'exclusive-gateway': '条件判断',
    'script-task': '执行动作',
    'join-gateway': '聚合'
  }
  const idSuffix = Date.now() + '_' + Math.random().toString(36).substr(2, 4).toUpperCase()
  return {
    type,
    x,
    y,
    properties: {
      nodeName: labelMap[type] || type,
      nodeCode: type.toUpperCase().replace(/-/g, '_') + '_' + idSuffix,
      nodeDesc: '',
      actionData: [],
      gatewayDirection: 'Diverging',
      ...(type === 'end-event' ? { terminationScope: scope } : {})
    }
  }
}

function getClosestAnchor(anchors, point) {
  return (anchors || []).reduce((closest, anchor) => {
    const distance = Math.pow(anchor.x - point.x, 2) + Math.pow(anchor.y - point.y, 2)
    if (!closest || distance < closest.distance) return { anchor, distance }
    return closest
  }, null)
}

function validateConnection(sourceNode, targetNode, sourceAnchor, targetAnchor) {
  const sourceResult = sourceNode.isAllowConnectedAsSource(targetNode, sourceAnchor, targetAnchor)
  if (!sourceResult.isAllPass) return sourceResult.msg || '该节点不允许作为连线起点'
  const targetResult = targetNode.isAllowConnectedAsTarget(sourceNode, sourceAnchor, targetAnchor)
  if (!targetResult.isAllPass) return targetResult.msg || '该节点不允许作为连线终点'
  return ''
}

export function addConnectedNode(lf, { sourceNode, sourceAnchor, type, direction, terminationScope, edgeType }) {
  const graph = lf.getGraphData() || {}
  const position = findAvailableNodePosition(graph.nodes, sourceNode, direction)
  const targetNode = lf.addNode(createFlowNodeData(type, { ...position, terminationScope }))
  try {
    const closest = getClosestAnchor(targetNode.anchors, sourceAnchor)
    if (!closest) throw new Error('目标节点缺少可连接锚点')
    const message = validateConnection(sourceNode, targetNode, sourceAnchor, closest.anchor)
    if (message) throw new Error(message)
    const edge = lf.addEdge({
      ...(edgeType ? { type: edgeType } : {}),
      sourceNodeId: sourceNode.id,
      targetNodeId: targetNode.id,
      sourceAnchorId: sourceAnchor.id,
      targetAnchorId: closest.anchor.id
    })
    lf.selectElementById(targetNode.id)
    return { node: targetNode, edge }
  } catch (error) {
    lf.deleteNode(targetNode.id)
    throw error
  }
}

export function calculateGroupBounds(models, padding = 40) {
  if (!models || models.length === 0) return null
  const bounds = models.map(model => {
    if (typeof model.getBounds === 'function') return model.getBounds()
    const halfWidth = (model.width || 0) / 2
    const halfHeight = (model.height || 0) / 2
    return {
      minX: model.x - halfWidth,
      maxX: model.x + halfWidth,
      minY: model.y - halfHeight,
      maxY: model.y + halfHeight
    }
  })
  const minX = Math.min(...bounds.map(item => item.minX)) - padding
  const maxX = Math.max(...bounds.map(item => item.maxX)) + padding
  const minY = Math.min(...bounds.map(item => item.minY)) - padding
  const maxY = Math.max(...bounds.map(item => item.maxY)) + padding
  return {
    x: (minX + maxX) / 2,
    y: (minY + maxY) / 2,
    width: maxX - minX,
    height: maxY - minY
  }
}

export function createDynamicGroup(lf) {
  const selected = lf.getSelectElements(true) || {}
  const dynamicGroup = lf.extension.dynamicGroup
  const models = (selected.nodes || [])
    .map(node => lf.getNodeModelById(node.id))
    .filter(model => model && !model.isGroup && !dynamicGroup.nodeGroupMap.has(model.id))
  if (models.length < 2) throw new Error('请至少选择两个尚未分组的节点')
  const bounds = calculateGroupBounds(models)
  const children = models.map(model => model.id)
  const group = lf.addNode({
    type: 'dynamic-group',
    x: bounds.x,
    y: bounds.y,
    text: '分组',
    properties: {
      style: { ...DYNAMIC_GROUP_STYLE },
      textStyle: { ...DYNAMIC_GROUP_TEXT_STYLE },
      children,
      width: bounds.width,
      height: bounds.height,
      collapsible: true,
      isRestrict: false,
      autoResize: true
    }
  })
  lf.clearSelectElements()
  lf.selectElementById(group.id)
  return group
}

export function getPersistableGraphData(lf) {
  const graph = lf.getGraphData() || {}
  const virtualEdgeIds = new Set((lf.graphModel.edges || []).filter(edge => edge.virtual).map(edge => edge.id))
  return {
    ...graph,
    nodes: graph.nodes || [],
    edges: (graph.edges || []).filter(edge => !virtualEdgeIds.has(edge.id))
  }
}

export function getBusinessGraphData(graph) {
  const nodes = (graph.nodes || []).filter(node => node.type !== 'dynamic-group' && !(node.properties && node.properties.isGroup))
  const nodeIds = new Set(nodes.map(node => node.id))
  return {
    nodes,
    edges: (graph.edges || []).filter(edge => nodeIds.has(edge.sourceNodeId) && nodeIds.has(edge.targetNodeId))
  }
}

function designerNodeName(node) {
  return (node.properties && node.properties.nodeName) || node.id
}

function edgeHasCondition(edge) {
  const properties = edge.properties || {}
  if (String(properties.conditionExpr || '').trim()) return true
  return hasUsableConditionLeaf(properties.conditionConfig)
}

export function validateDesignerGraphStructure(graph, { treeMode = false } = {}) {
  const nodes = (graph && graph.nodes) || []
  const edges = (graph && graph.edges) || []
  const errors = []
  const starts = nodes.filter(node => node.type === 'start-event')
  if (starts.length === 0) errors.push('缺少开始节点')
  if (starts.length > 1) errors.push('开始节点只能有一个')
  const incoming = new Map(nodes.map(node => [node.id, []]))
  const outgoing = new Map(nodes.map(node => [node.id, []]))
  edges.forEach(edge => {
    if (outgoing.has(edge.sourceNodeId)) outgoing.get(edge.sourceNodeId).push(edge)
    if (incoming.has(edge.targetNodeId)) incoming.get(edge.targetNodeId).push(edge)
  })

  nodes.forEach(node => {
    const inputEdges = incoming.get(node.id) || []
    const outputEdges = outgoing.get(node.id) || []
    const name = designerNodeName(node)
    if (node.type === 'start-event') {
      if (inputEdges.length) errors.push(`开始节点「${name}」不能有入边`)
      if (outputEdges.length !== 1)
        errors.push(`节点「${name}」必须且只能有一条出边`)
    } else if (node.type === 'script-task' || node.type === 'join-gateway') {
      if (outputEdges.length !== 1)
        errors.push(`节点「${name}」必须且只能有一条出边`)
    } else if (node.type === 'end-event') {
      if (outputEdges.length) errors.push(`结束节点「${name}」不能有出边`)
    } else if (node.type === 'exclusive-gateway') {
      if (outputEdges.length < 2)
        errors.push(`条件判断节点「${name}」至少需要两个出口`)
      const defaults = outputEdges.filter(edge => !edgeHasCondition(edge))
      if (defaults.length > 1)
        errors.push(`条件判断节点「${name}」最多只能有一个默认分支`)
    }
    if (treeMode && node.type === 'join-gateway')
      errors.push(`决策树不允许使用聚合节点「${name}」，请使用决策流`)
    if (!treeMode && node.type === 'join-gateway' && inputEdges.length < 2)
      errors.push(`聚合节点「${name}」至少需要两个入边`)
    if (treeMode && node.type !== 'start-event' && inputEdges.length > 1)
      errors.push(`节点「${name}」有多条入边，决策树不允许分支汇合`)
  })

  const nodeIds = nodes.map(node => node.id)
  if (graphContainsDirectedCycle(edges, nodeIds))
    errors.push(`${treeMode ? '决策树' : '决策流'}不允许存在有向环路`)
  if (starts.length === 1) {
    const reachable = new Set()
    const queue = [starts[0].id]
    while (queue.length) {
      const id = queue.shift()
      if (reachable.has(id)) continue
      reachable.add(id)
      ;(outgoing.get(id) || []).forEach(edge => queue.push(edge.targetNodeId))
    }
    const unreachable = nodes.filter(node => !reachable.has(node.id))
    if (unreachable.length)
      errors.push(`存在从开始节点不可达的节点：${unreachable.map(designerNodeName).join('、')}`)
    if (!nodes.some(node => reachable.has(node.id) && node.type === 'end-event'))
      errors.push('缺少从开始节点可达的结束节点')
  }
  return errors
}

export function convertLegacyModel(old) {
  const lfNodes = (old.nodes || []).map((n, i) => {
    let type = 'script-task'
    if (n.type === 'start') type = 'start-event'
    else if (n.type === 'end') type = 'end-event'
    else if (n.type === 'decision') type = 'exclusive-gateway'
    else if (n.type === 'join') type = 'join-gateway'
    const properties = {
      nodeName: n.name || '',
      nodeCode: n.id,
      nodeDesc: '',
      actionData: n.actionData || [],
    }
    if (type === 'end-event') {
      properties.terminationScope = normalizeEndScope(n.terminationScope)
      if (!properties.nodeName)
        properties.nodeName = getEndNodeAppearance(
          properties.terminationScope
        ).name
    }
    return {
      id: n.id,
      type,
      x: n.x || 160 + i * 200,
      y: n.y || 300,
      properties,
    }
  })
  const lfEdges = (old.edges || []).map((e, i) => ({
    id: 'edge_' + Date.now() + '_' + i,
    type: 'polyline',
    sourceNodeId: e.source,
    targetNodeId: e.target,
    properties: {
      conditionName: e.conditionExpression || '',
      conditionExpr: e.conditionExpression || '',
      priority: Number.isFinite(Number(e.priority))
        ? Number(e.priority)
        : (i + 1) * 10,
    },
  }))
  return { nodes: lfNodes, edges: lfEdges }
}
