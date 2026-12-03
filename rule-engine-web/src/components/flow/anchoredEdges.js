import { generateRoundedCorners } from '@logicflow/core/es/util/geometry'

// LogicFlow snaps nodes before it constructs edges. Resolve the saved port on the
// actual node model, since the serialized coordinates can predate a move or resize.
function endpoint(node, id, point) {
  const anchor = node?.getAnchorInfo(id)
  if (anchor || !point) return anchor
  let closest
  let distance = Infinity
  for (const candidate of node?.anchors || []) {
    const delta = Math.hypot(candidate.x - point.x, candidate.y - point.y)
    if (delta < distance) {
      closest = candidate
      distance = delta
    }
  }
  return closest
}

const samePoint = (a, b) => a?.x === b?.x && a?.y === b?.y

function alignRoute(type, route, start, end) {
  if (!route?.length || !start || !end) return route
  if (route.length < 2 || (type === 'bezier' && route.length !== 4)) return []
  const first = route[0], last = route.at(-1)
  if (samePoint(first, start) && samePoint(last, end)) return route
  const points = route.map(({ x, y }) => ({ x, y }))
  if (type === 'bezier') {
    points[1].x += start.x - first.x
    points[1].y += start.y - first.y
    points[2].x += end.x - last.x
    points[2].y += end.y - last.y
  } else if (type === 'polyline' && points.length > 2) {
    // Keep the user's intermediate bends and the direction of each terminal segment.
    const firstAxis = first.x === points[1].x ? 'x' : 'y'
    const lastAxis = last.x === points.at(-2).x ? 'x' : 'y'
    points[1][firstAxis] = start[firstAxis]
    points.at(-2)[lastAxis] = end[lastAxis]
  } else if (type === 'polyline' && start.x !== end.x && start.y !== end.y) {
    // A formerly straight segment now needs the router to insert a bend.
    return []
  }
  points[0] = start
  points[points.length - 1] = end
  return points
}

function anchoredModel(Model, type) {
  return class extends Model {
    formatText(data) {
      // 显式标签坐标包含分支中点和手动拖动的位置。只有自动定位的文字才需要量取整条路径。
      if (typeof data.text !== 'string' || !data.text || type === 'line') return super.formatText(data)
      const shape = document.createElementNS('http://www.w3.org/2000/svg', 'path')
      if (type === 'bezier') {
        shape.setAttribute('d', this.path)
      } else {
        const radius = this.properties.radius ?? this.getEdgeStyle().radius
        const points = radius > 0 ? generateRoundedCorners(this.pointsList, radius, false) : this.pointsList
        shape.setAttribute('d', 'M' + points.map(p => `${p.x},${p.y}`).join(' L'))
      }
      const { x, y } = shape.getPointAtLength(shape.getTotalLength() / 2)
      return super.formatText({ ...data, text: { value: data.text, x, y } })
    }

    initEdgeData(data) {
      const route = data.pointsList
      const from = endpoint(this.graphModel.getNodeModelById(data.sourceNodeId), data.sourceAnchorId, route?.[0] || data.startPoint)
      const to = endpoint(this.graphModel.getNodeModelById(data.targetNodeId), data.targetAnchorId, route?.at(-1) || data.endPoint)
      const anchored = { ...data }
      if (from) Object.assign(anchored, { sourceAnchorId: from.id, startPoint: { x: from.x, y: from.y } })
      if (to) Object.assign(anchored, { targetAnchorId: to.id, endPoint: { x: to.x, y: to.y } })
      if (route) anchored.pointsList = alignRoute(type, route, anchored.startPoint, anchored.endPoint)
      super.initEdgeData(anchored)
    }
  }
}

export function registerAnchoredEdges(lf) {
  lf.register('line', ({ LineEdge, LineEdgeModel }) => ({ view: LineEdge, model: anchoredModel(LineEdgeModel, 'line') }))
  lf.register('polyline', ({ PolylineEdge, PolylineEdgeModel }) => ({ view: PolylineEdge, model: anchoredModel(PolylineEdgeModel, 'polyline') }))
  lf.register('bezier', ({ BezierEdge, BezierEdgeModel }) => ({ view: BezierEdge, model: anchoredModel(BezierEdgeModel, 'bezier') }))
}
