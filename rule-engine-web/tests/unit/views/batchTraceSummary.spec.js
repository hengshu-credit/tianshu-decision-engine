import { mount } from '@test-utils'
import BatchTraceSummary from '@/views/test/BatchTraceSummary.vue'
import { executeTestRun } from '@/api/testRuns'

vi.mock('@/api/testRuns', () => ({ executeTestRun: vi.fn(), downloadTestRun: vi.fn() }))

const node = (pathId, kind, name, extras = {}) => ({ pathId, kind, name, calls: 6, rootCount: 4, children: [], ...extras })
const makeSummary = paths => ({ root: { executions: 10, success: 8, failed: 2, childCalls: 20, avgMs: 2, p95Ms: 4 },
  coverage: { ready: 8, noTrace: 1, truncated: 1, invalid: 0, pending: 0 }, rootPaths: paths })
function render(paths) {
  return mount(BatchTraceSummary, { props: { summary: makeSummary(paths) } })
}

test('子规则按调用路径和制品分开，重复调用只计一次订单，零分、跳过和缺失均保留', async () => {
  const assessment = node('child-a', 'rule', '指标评分', { modelType: 'SCORE_ADV', ruleId: '22', revisionId: '7',
    scoreCount: 5, avgScore: 0, scoreMedian: 0, scoreP95: 10, scoreBins: [{ label: '低分', count: 4 }],
    children: [node('g1', 'group', '加权条件', { scoreCount: 4, avgScore: 0, hit: 1, evaluated: 4, miss: 3, skip: 1, unknown: 1 })] })
  const panel = render([node('f', 'rule', '授信', { modelType: 'FLOW', children: [
    node('a', 'branch', '复核', { children: [assessment] }),
    node('b', 'branch', '通过', { children: [{ ...assessment, pathId: 'child-b', revisionId: '9', avgScore: 77, children: [] }] }),
  ] })])
  try {
    expect(panel.get('.trace-overview').text()).toContain('80%')
    await panel.get('[data-path="a"]').trigger('click')
    await panel.get('[data-path="child-a"]').trigger('click')
    expect(panel.get('.trace-detail').text()).toContain('复杂评分卡')
    expect(panel.get('.trace-detail').text()).toContain('修订 7')
    expect(panel.get('.trace-detail').text()).toContain('6 次')
    expect(panel.get('.trace-detail').text()).toContain('4 笔')
    expect(panel.get('.score-summary').text()).toContain('平均得分0')
    expect(panel.get('.score-summary').text()).toContain('低分')
    expect(panel.get('.trace-table').text()).toContain('25%')
    await panel.get('[data-path="g1"]').trigger('click')
    expect(panel.get('.trace-detail').text()).toContain('跳过 1')
    expect(panel.get('.trace-detail').text()).toContain('未记录 1')
    await panel.get('[data-path="b"]').trigger('click')
    await panel.get('[data-path="child-b"]').trigger('click')
    expect(panel.get('.trace-detail').text()).toContain('修订 9')
    expect(panel.get('.score-summary').text()).toContain('平均得分77')
    expect(executeTestRun).not.toHaveBeenCalled()
  } finally { panel.unmount() }
})

test.each([
  ['TABLE', '决策行统计'], ['TREE', '叶子与分支'], ['FLOW', '路径分布'], ['RULE_SET', '规则项统计'],
  ['CROSS', '落格分布'], ['CROSS_ADV', '落格分布'], ['SCORE', '评分分布'], ['SCORE_ADV', '评分分布'],
  ['SCRIPT', '脚本执行分布'], ['EXPERIMENT', '分组分布'],
])('%s 只按实际类型展示，不把无判定当成未命中', (modelType, title) => {
  const panel = render([node('root', 'rule', '根规则', { modelType, children: [node('x', 'condition', '条件',
    { evaluated: 0, hit: null, miss: null, skip: 2, unknown: 4 })] })])
  try {
    expect(panel.get('.trace-detail').text()).toContain(title)
    expect(panel.get('.trace-detail').text()).not.toContain('0%')
    expect(panel.get('.trace-detail').text()).toContain('未记录')
  } finally { panel.unmount() }
})

test('分流条件独立统计，不与分组分布混用比例和入组率', async () => {
  const panel = render([node('root', 'rule', '分流实验', { modelType: 'EXPERIMENT', children: [
    node('route', 'stage', '分流条件', { site: 'ROUTE', success: 5, failed: 1, children: [
      node('decision', 'rule', '独立条件规则', { modelType: 'TABLE', revisionId: '11' }),
    ] }),
    node('production', 'stage', '生产组', { site: 'PRODUCTION', children: [
      node('choice', 'variant', '基础方案', { site: '5', ratio: 40, calls: 3 }),
    ] }),
  ] })])
  try {
    await panel.get('[data-path="route"]').trigger('click')
    const report = panel.get('.trace-detail')
    expect(report.text()).toContain('分流条件执行')
    expect(report.text()).toContain('失败 1')
    expect(report.text()).not.toContain('分组分布')
    expect(report.text()).not.toContain('配置比例')
    expect(report.text()).not.toContain('实际入组率')
    await panel.get('[data-path="decision"]').trigger('click')
    expect(report.text()).toContain('决策行统计')
    await panel.get('[data-path="production"]').trigger('click')
    expect(report.text()).toContain('分组分布')
    expect(report.text()).toContain('配置比例')
    expect(report.text()).toContain('40%')
    expect(report.text()).toContain('实际入组率')
    expect(report.text()).toContain('50%')
  } finally { panel.unmount() }
})

test('交叉表按实际行列坐标区分同值格子，未留存的坐标不推算命中', async () => {
  const panel = render([node('root', 'rule', '交叉表格', { modelType: 'CROSS_ADV', children: [
    node('a', 'cell', '组合一', { rowLabel: '甲', columnLabel: 'A', calls: 3, hit: 1 }),
    node('b', 'cell', '组合二', { rowLabel: '乙', columnLabel: 'B', calls: 2 }),
  ] })])
  try {
    expect(panel.get('.matrix').text()).toContain('甲')
    expect(panel.get('.matrix').text()).toContain('乙')
    expect(panel.get('.matrix button').text()).toBe('1 次')
    expect(panel.get('.matrix').text()).toContain('—')
    await panel.get('.matrix button').trigger('click')
    expect(panel.get('.trace-detail').text()).toContain('组合一')
  } finally { panel.unmount() }
})

test('有执行但无可分析路径时保留概览和缺口', () => {
  const panel = render([])
  try {
    expect(panel.text()).toContain('无可分析追踪')
    expect(panel.text()).toContain('无追踪 1')
    expect(panel.text()).toContain('截断 1')
  } finally { panel.unmount() }
})

test('追踪缺口和解析不完整警告独立于统计口径帮助展示', async () => {
  const panel = render([])
  try {
    expect(panel.get('.trace-guidance').text()).toContain('无追踪 1 · 截断 1')
    expect(panel.get('.trace-guidance').text()).not.toContain('根执行按笔去重')
    const summary = { ...makeSummary([]), coverage: { ready: 10, noTrace: 0, truncated: 0, invalid: 0, pending: 0 } }
    await panel.setProps({ summary: { ...summary, incomplete: true } })
    expect(panel.get('.trace-guidance .failed').text()).toContain('部分路径未能完整解析')
    await panel.setProps({ summary })
    expect(panel.find('.trace-guidance').exists()).toBe(false)
  } finally { panel.unmount() }
})

test('复杂评分卡按组与维度合并档位，平均贡献只计一次，样本不一致时不拼公式', async () => {
  const field = { kind: 'REFERENCE', refType: 'VARIABLE', refId: 14, label: '收入', code: 'income', valueType: 'INTEGER' }
  const bands = [5000, 3000].map((threshold, i) => node('band' + i, 'band', '档位 ' + i, {
    conditions: [{ field, operator: '>=', threshold }], points: i ? 0 : 40, evaluated: i ? 2 : 4, hit: 2, skip: i ? 2 : 0,
  }))
  const dim = node('dimension', 'dimension', '月收入', { weight: 2, avgScore: 20, scoreCount: 4, children: bands })
  const group = node('group', 'group', '偿付', { weight: 0.5, children: [dim] })
  const score = node('rule', 'rule', '评分', { modelType: 'SCORE_ADV', initialScore: 300, scoreCount: 4, avgScore: 320, children: [group] })
  const panel = render([score])
  try {
    expect(panel.findAll('.score-table tbody tr')).toHaveLength(2)
    expect(panel.get('.score-table td[rowspan]').attributes('rowspan')).toBe('2')
    expect(panel.get('.score-table').text()).toContain('组权重 0.5')
    expect(panel.get('.score-condition').text()).toContain('≥ 5000')
    expect(panel.findAll('.score-condition')).toHaveLength(2)
    expect(panel.get('.score-formula').text()).toContain('≈ 320')
    await panel.get('.score-condition button').trigger('click')
    expect(panel.get('[aria-current=true]').attributes('data-path')).toBe('band0')
    expect(panel.get('.score-predicate').text()).toContain('≥ 5000')
    expect(panel.get('.score-predicate').text()).toContain('原始分 40')
    const other = { ...group, children: [{ ...dim, scoreCount: 3 }] }
    await panel.setProps({ summary: makeSummary([{ ...score, children: [other] }]) })
    expect(panel.get('.score-table').text()).toContain('组权重')
    expect(panel.find('.score-formula').exists()).toBe(false)
  } finally { panel.unmount() }
})

test('分支去向使用同一判断的已确认到达次数作为分母，跳转后展示该路径', async () => {
  const panel = render([node('root', 'rule', '准入', { modelType: 'TREE', children: [
    node('check', 'gate', '额度判断', { unresolvedCalls: 2, children: [
      node('ok', 'branch', '通过', { calls: 3 }), node('no', 'branch', '复核', { calls: 1 }),
    ] }),
  ] })])
  try {
    expect(panel.get('.trace-detail').text()).toContain('去向不明 2 次')
    expect(panel.findAll('.trace-rate').map(r => r.text())).toEqual(['75%', '25%'])
    await panel.get('.trace-table button').trigger('click')
    expect(panel.get('.breadcrumb').text()).toContain('额度判断')
    expect(panel.get('[aria-current=true]').attributes('data-path')).toBe('ok')
  } finally { panel.unmount() }
})

test('测试组允许一笔进入多个组，只有入组记录时不推算入组率', async () => {
  const panel = render([node('experiment','rule','分流',{ modelType: 'EXPERIMENT', children: [
    node('test','stage','测试组',{ site:'TEST', calls:4, children:[
      node('v1','variant','空跑 A',{ calls:3, rootCount:3, site:'A', ratio:0, failed:1 }),
      node('v2','variant','空跑 B',{ calls:4, rootCount:4, site:'B', ratio:0, failed:0 }),
    ] }),
  ] })])
  try {
    expect(panel.get('.experiment-overview').text()).toContain('测试入组 4 笔')
    expect(panel.get('.experiment-overview').text()).toContain('测试组调用 7 次')
    expect(panel.get('.experiment-table').text()).not.toContain('%')
    await panel.get('.experiment-table tbody button').trigger('click')
    expect(panel.get('.breadcrumb').text()).toContain('空跑 A')
    expect(panel.get('.node-metrics').text()).toContain('失败 1')
  } finally { panel.unmount() }
})

test('复杂交叉表同名表头使用坐标区分，零分和未落格不合并，分母取成功查询', async () => {
  const panel = render([node('matrix','rule','授信',{ modelType:'CROSS_ADV',success:5,located:3,unmatched:1,
    colFields:['期数'],rowFields:['评级'],colLevels:[[{ value:6 },{ value:6 }]],rowLevels:[[{ value:'A' }]],
    children: [1,0].map(i => node('cell'+i,'cell','重复名称',{
      rowIndex:0,columnIndex:i,landed:i+1,hit:4,configured:i*20,
    })),
  })])
  try {
    expect(panel.get('.outcomes').text()).toContain('落格率 60%')
    expect(panel.get('.outcomes').text()).toContain('证据不足 1')
    expect(panel.findAll('.matrix button')).toHaveLength(2)
    expect(panel.get('.matrix button').text()).toContain('配置 0')
    await panel.findAll('.matrix-mode button')[1].trigger('click')
    expect(panel.get('.matrix button').text()).toContain('20%')
    expect(panel.get('.matrix tbody tr:last-child th:last-child').text()).toBe('60%')
  } finally { panel.unmount() }
})

test('QL 脚本赋值不计布尔命中，行号未知不推测源码位置', () => {
  const panel = render([node('s','rule','额度脚本',{modelType:'SCRIPT',children:[
    node('if','gate','判断',{ operation:'判断',line:7,column:3,evaluated:4,hit:3,miss:1 }),
    node('stmt','line','赋值',{operation:'赋值',skip:1}),
  ]})])
  try {
    const rows = panel.findAll('.script-trace tbody tr')
    expect(rows[0].text()).toContain('第 7 行 · 3 列')
    expect(rows[0].text()).toContain('75%')
    expect(rows[1].text()).not.toContain('%')
    expect(rows[1].get('td').text()).toBe('—')
  } finally { panel.unmount() }
})
