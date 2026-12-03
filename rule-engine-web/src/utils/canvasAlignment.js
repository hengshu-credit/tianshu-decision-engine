// LogicFlow 节点使用中心坐标。对齐取选区外框，等距取相邻节点边缘之间的净距离。
const operations = {
  left: ['x', 'width', 'start'],
  center: ['x', 'width', 'middle'],
  right: ['x', 'width', 'end'],
  top: ['y', 'height', 'start'],
  middle: ['y', 'height', 'middle'],
  bottom: ['y', 'height', 'end'],
  'distribute-x': ['x', 'width', 'distribute'],
  'distribute-y': ['y', 'height', 'distribute'],
}

export function alignedPositions(nodes, kind) {
  if (!Object.hasOwn(operations, kind)) return []
  const [axis, size, mode] = operations[kind]
  const distribute = mode === 'distribute'
  if (nodes.length < (distribute ? 3 : 2)) return []
  if (nodes.some(node => !Number.isFinite(node.x) || !Number.isFinite(node.y)
    || !Number.isFinite(node[size]) || node[size] <= 0)) return []

  const start = node => node[axis] - node[size] / 2
  const end = node => node[axis] + node[size] / 2
  const changes = []
  const move = (node, coordinate) => {
    if (Math.abs(node[axis] - coordinate) > 1e-6) {
      changes.push({ id: node.id, x: node.x, y: node.y, [axis]: coordinate })
    }
  }

  if (distribute) {
    const ordered = [...nodes].sort((a, b) => a[axis] - b[axis])
    let cursor = start(ordered[0])
    const occupied = ordered.reduce((sum, node) => sum + node[size], 0)
    const available = end(ordered.at(-1)) - cursor - occupied
    // 与 hscredit 相同，选区已挤满时从首个节点排开，避免继续压在一起。
    const gap = available < 0 ? 24 : available / (ordered.length - 1)
    for (const node of ordered) {
      move(node, cursor + node[size] / 2)
      cursor += node[size] + gap
    }
    return changes
  }

  const low = nodes.reduce((min, node) => Math.min(min, start(node)), Infinity)
  const high = nodes.reduce((max, node) => Math.max(max, end(node)), -Infinity)
  for (const node of nodes) {
    if (mode === 'start') move(node, low + node[size] / 2)
    else if (mode === 'end') move(node, high - node[size] / 2)
    else move(node, (low + high) / 2)
  }
  return changes
}
