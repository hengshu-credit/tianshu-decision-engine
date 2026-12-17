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
