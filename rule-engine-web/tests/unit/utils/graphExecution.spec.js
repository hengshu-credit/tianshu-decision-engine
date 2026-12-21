import { graphExecution } from '@/utils/graphExecution'

const assign = (token, value, line) => ({ type: 'OPERATOR', token: '=', value, line,
  children: [{ type: 'VARIABLE', token }, { type: 'VALUE', token: String(value), value }] })
const block = (...children) => ({ type: 'BLOCK', children })
const branch = (value, yes, no) => ({ type: 'IF', children: [
  { type: 'OPERATOR', token: '>', evaluated: value !== undefined, value }, yes, no,
] })
const guard = (value, ...after) => ({ type: 'IF', evaluated: false, children: [
  { type: 'VARIABLE', token: '_tsDecisionMatched0', value }, block(...after),
] })
function model() {
  return {
    nodes: [
      { id: 's', type: 'start' }, { id: 'd', type: 'decision' },
      { id: 'a', type: 'task', name: '同名' }, { id: 'b', type: 'task', name: '同名' },
      { id: 'j', type: 'join' }, { id: 'e', type: 'end' },
    ],
    edges: [
      { id: 'sd', source: 's', target: 'd' },
      { id: 'default', source: 'd', target: 'j' },
      { id: 'db', source: 'd', target: 'b', priority: 20, conditionExpression: 'x > 0' },
      { id: 'da', source: 'd', target: 'a', priority: 10,
        conditionConfig: JSON.stringify({ type: 'group', children: [{ type: 'leaf', operator: '>', varCode: 'x', value: 10 }] }) },
      { id: 'aj', source: 'a', target: 'j' }, { id: 'bj', source: 'b', target: 'j' },
      { id: 'je', source: 'j', target: 'e' },
    ],
  }
}
const hits = path => [...path.edges].filter(([, status]) => status === 'hit').map(([id]) => id)

describe('决策图执行路径', () => {
  test('优先级、同名任务、直接进入汇合点的默认边与提前返回', () => {
    const action = assign('x', 5)
    const path = graphExecution(model(), [
      assign('x', null), assign('_tsDecisionMatched0', false),
      branch(false, block(), branch(true, block(action, assign('_tsDecisionMatched0', true)), block())),
      guard(true, assign('_result', { x: 5 })), { ...assign('_result', null), evaluated: false },
    ])
    expect(hits(path)).toEqual(['sd', 'db', 'bj', 'je'])
    expect(path.edges.get('da')).toBe('miss')
    expect(path.edges.get('default')).toBe('skipped')
    expect(path.nodes.has('a')).toBe(false)
    expect(path.tasks.get('b')).toEqual([action])
    expect(path.predicates.get('db').value).toBe(true)
    expect(path.steps.map(step => step.nodeId)).toEqual(['s', 'd', 'd', 'b', 'e'])
  })

  test('所有条件明确失败才进入默认分支，缺失条件和未执行判断均不推断命中', () => {
    const trace = value => [branch(false, block(), branch(value, block(), block())), guard(true)]
    expect(hits(graphExecution(model(), trace(false)))).toEqual(['sd', 'default', 'je'])
    expect(hits(graphExecution(model(), trace(undefined)))).toEqual(['sd'])
    expect(hits(graphExecution(model(), [branch(false, block())]))).toEqual(['sd'])
    expect(hits(graphExecution(model(), [branch(true, block(), block()), guard(false)]))).toEqual(['sd', 'da'])
  })

  test('默认分支内嵌判断独立归属，未走的平行边不随同一目标点亮', () => {
    const graph = model()
    graph.nodes.push({ type: 'decision', id: 'inner' })
    graph.edges[1].target = 'inner'
    graph.edges.push({ id: 'yes', source: 'inner', target: 'j', conditionExpression: 'q' },
      { id: 'no', source: 'inner', target: 'j' })
    const path = graphExecution(graph, [branch(false, block(), branch(false, block(), block(branch(false, block(), block()))))])
    expect(hits(path)).toEqual(['sd', 'default', 'no', 'je'])
    expect(path.edges.get('yes')).toBe('miss')
    expect(path.predicates.get('yes').value).toBe(false)
  })

  test.each([
    [true, false, ['sd', 'da', 'aj', 'je']],
    [false, true, ['sd', 'default', 'inner-b', 'bj', 'je']],
    [false, false, ['sd', 'default', 'inner-j', 'je']],
  ])('额度非正 %s，审批通过 %s，嵌套判断汇合后只走一条返回路径', (blocked, approved, expected) => {
    const graph = model()
    graph.nodes.push({ type: 'decision', id: 'inner' })
    graph.edges[1].target = 'inner'
    graph.edges[2] = { id: 'inner-b', source: 'inner', target: 'b', conditionExpression: 'approved' }
    graph.edges.push({ id: 'inner-j', source: 'inner', target: 'j' })
    const nested = block(assign('_tsDecisionMatched1', false), branch(approved, block(assign('bonus', 1000)), block()),
      { type: 'IF', children: [{ type: 'VARIABLE', token: '_tsDecisionMatched1', value: true },
        block(assign('_tsDecisionMatched0', true))] })
    const path = graphExecution(graph, [assign('_tsDecisionMatched0', false),
      branch(blocked, block(assign('bonus', 0)), nested), guard(true, assign('_result', {}))])
    expect(hits(path)).toEqual(expected)
    expect(path.steps.filter(step => step.predicate).map(step => step.nodeId)).toEqual(blocked ? ['d'] : ['d', 'inner'])
    expect(path.steps.at(-1).nodeId).toBe('e')
  })

  test('按编译器行号隔开初始化、连续多动作和任务内的 IF', () => {
    const graph = model()
    graph.nodes.push({ type: 'task', id: 'p' }, { type: 'task', id: 'q' })
    graph.edges[0].target = 'p'
    graph.edges.push({ id: 'pq', source: 'p', target: 'q' }, { id: 'qd', source: 'q', target: 'd' })
    const steps = [assign('x', null, 1), assign('x', 1, 3), assign('y', 2, 4),
      { ...branch(false, block()), line: 7 }, branch(true, block(), block())]
    const path = graphExecution(graph, steps)
    expect(path.tasks.get('p')).toEqual(steps.slice(1, 3))
    expect(path.tasks.get('q')).toEqual(steps.slice(3, 4))
    expect(hits(path)).toEqual(['sd', 'pq', 'qd', 'da', 'aj', 'je'])
  })
})
