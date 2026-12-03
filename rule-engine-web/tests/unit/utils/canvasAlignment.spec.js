import { alignedPositions } from '@/utils/canvasAlignment'

const nodes = [
  { id: 'start', x: 0, y: 0, width: 20, height: 40 },
  { id: 'action', x: 30, y: 15, width: 40, height: 10 },
  { id: 'end', x: 100, y: 90, width: 30, height: 20 },
]

function positions(kind, input = nodes) {
  const changes = new Map(alignedPositions(input, kind).map(point => [point.id, point]))
  return input.map(node => changes.get(node.id) || node)
}

test.each([
  ['left', 'x', [0, 10, 5]],
  ['center', 'x', [52.5, 52.5, 52.5]],
  ['right', 'x', [105, 95, 100]],
  ['top', 'y', [0, -15, -10]],
  ['middle', 'y', [40, 40, 40]],
  ['bottom', 'y', [80, 95, 90]],
  ['distribute-x', 'x', [0, 47.5, 100]],
  ['distribute-y', 'y', [0, 50, 90]],
])('%s 按不同尺寸节点的外框计算，保留另一轴和原始节点', (kind, axis, expected) => {
  const before = nodes.map(node => ({ ...node }))
  const other = axis === 'x' ? 'y' : 'x'
  const result = positions(kind)
  expect(result.map(node => node[axis])).toEqual(expected)
  expect(result.map(node => node[other])).toEqual(nodes.map(node => node[other]))
  expect(nodes).toEqual(before)
})

test('重叠节点分布后留出相同净间距，重复分布不产生额外移动', () => {
  const overlapping = nodes.map(node => ({ ...node, x: 0 }))
  const arranged = positions('distribute-x', overlapping).map((point, i) => ({ ...overlapping[i], ...point }))
  expect(arranged.map(node => node.x)).toEqual([0, 54, 113])
  expect(alignedPositions(arranged, 'distribute-x')).toEqual([])
})

test('对齐至少两个节点，等距至少三个节点', () => {
  expect(alignedPositions(nodes.slice(0, 1), 'left')).toEqual([])
  expect(alignedPositions(nodes.slice(0, 2), 'distribute-x')).toEqual([])
})
