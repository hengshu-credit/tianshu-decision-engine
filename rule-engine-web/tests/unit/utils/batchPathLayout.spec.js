import { pathLayout } from '@/views/test/trace/pathLayout'

const step = (site, name, calls = 2) => ({ site, name, calls, pathId: 'path-' + site, kind: 'action' })
function distribution(matches, directTarget = 'exit') {
  return { kind: 'rule', modelType: 'FLOW', children: [
    step('s','开始'),
    { kind: 'gate', pathId: 'condition', calls: 2, children: [
      { kind: 'branch', pathId: 'yes', targetId: 'task', targetName: '执行动作', calls: matches,
        children: matches ? [step('task','执行动作', matches)] : [] },
      { kind: 'branch', pathId: 'no', fallback: true, targetId: directTarget, targetName: '跳出当前规则', calls: 2 - matches },
    ] },
    { ...step('exit','跳出当前规则'), nodeType: 'end' },
  ] }
}

test.each([0, 1, 2])('直接到达公共结束节点的默认边只连一次，条件分支命中 %i 笔', matches => {
  const graph = pathLayout(distribution(matches))
  expect(graph.boxes.map(item => item.name)).toEqual(['开始','判断','执行动作','跳出当前规则'])
  expect(graph.routes.filter(route => route.via).map(route => route.via.calls)).toEqual([matches, 2 - matches])
  expect(graph.routes).toHaveLength(matches ? 4 : 3)
  const exit = graph.boxes.at(-1)
  const fallback = graph.routes.find(route => route.via?.fallback)
  expect(fallback.points.split(' ').at(-1)).toBe([exit.x - 80, exit.y].join(','))
})

test('同名但不同 ID 的目标不能按标签合并', () => {
  const graph = pathLayout(distribution(1, 'other-exit'))
  expect(graph.boxes.filter(item => item.name === '跳出当前规则')).toHaveLength(2)
})
