import { mount } from '@test-utils'
import ScorePreview from '@/components/rule/preview/ScorePreview.vue'
import ResourceVersionPreview from '@/components/common/ResourceVersionPreview.vue'
import MatrixPreview from '@/components/rule/preview/MatrixPreview.vue'
import { readRuntimeWrite } from '@/components/rule/preview/runtimeWrite'
import { decisionTableGraph, normalizeGraph, treeRoot, treeEvidence } from '@/utils/previewGraph'
import { compareGraph } from '@/components/rule/preview/previewChanges'
import { experimentTree, snapshotRows } from '@/components/rule/preview/configModel'
import { buildResourcePreview } from '@/utils/resourceVersionPreview'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'
import fixtures from '../../e2e/support/rulePreviewFixtures.cjs'

const { samples } = fixtures
const Trace = (await vi.importActual('@/components/common/TraceTree.vue')).default

describe('统一规则预览的快照和执行证据', () => {
  it.each([0, false, '', null, { nested: [1, false] }])('运行时赋值保留值 %j 和目标路径', value => {
    const source = { type: 'FUNCTION', token: 'setRuntimeValue', evaluated: true, children: [
      { evaluated: true, value: 'applicant.amount' }, { evaluated: true, value },
    ] }
    const write = readRuntimeWrite(source)
    expect(write).toMatchObject({ value, binding: null, path: 'applicant.amount' })
    expect(write.invocation).toBe('setRuntimeValue("applicant.amount", ' + JSON.stringify(value) + ')')
    expect(readRuntimeWrite({ ...source, evaluated: false })).toBeNull()
    expect(readRuntimeWrite({ ...source, type: 'METHOD' })).toBeNull()
    expect(readRuntimeWrite({ ...source, children: [{ value: 'x' }, { evaluated: false }] })).toBeNull()
  })

  it('新插入行不能把后续未变条件涂成差异', () => {
    const after = samples.TABLE.after
    const before = { ...after, rules: [after.rules[0], after.rules[2]] }
    const { sections } = buildRuleVersionDiff({ modelType: 'TABLE', leftModelJson: before, rightModelJson: after })
    const left = buildResourcePreview({ modelType: 'TABLE', modelJson: before }, 'RULE')
    const right = buildResourcePreview({ modelType: 'TABLE', modelJson: after }, 'RULE')
    const lanes = sections.find(s => s.key === 'rules').lanes
    const rows = (preview, side) => snapshotRows(preview.sections.find(s => s.key === 'rule:rules'), preview.designer.model, lanes, side)
    expect(rows(left, 'left').map(v => v.change)).toEqual(['', ''])
    expect(rows(right, 'right').map(v => v.change)).toEqual(['', 'added', ''])
  })

  it('决策表依据 FIRST、ALL、UNIQUE 区分停止、继续和冲突', () => {
    const model = samples.TABLE.after
    const rows = [true, true, false].map(hit => ({ hit, status: hit ? 'hit' : 'miss' }))
    const first = decisionTableGraph(model)
    const all = decisionTableGraph({ ...model, hitPolicy: 'ALL' }, rows)
    const unique = decisionTableGraph({ ...model, hitPolicy: 'UNIQUE' }, rows)
    expect(first.edges.some(e => e.source === 'table-id-r1-action')).toBe(false)
    expect(all.edges.find(e => e.source === 'table-id-r1-action').target).toBe('table-id-r2')
    expect(unique.conflict).toBe(true)
    expect(unique.evidence.nodes.get('table-id-r1-action')).toBe('skipped')
  })

  it('纯画布按保存的节点和连线 ID 还原，坐标变化不计入业务差异', () => {
    const model = { logicflow: { nodes: [
      { id: 'start', type: 'start-event', properties: { nodeName: '开始' } },
      { id: 'gate', type: 'exclusive-gateway', properties: { nodeName: '收入' } },
      { id: 'end', type: 'script-task', properties: { nodeName: '结束' } },
    ], edges: [
      { id: 'first', sourceNodeId: 'start', targetNodeId: 'gate' },
      { id: 'branch', sourceNodeId: 'gate', targetNodeId: 'end', properties: { conditionExpr: 'a > 0' } },
    ] } }
    const before = normalizeGraph(model)
    expect(treeRoot(before).children[0].conditionText).toBe('a > 0')
    const after = structuredClone(before)
    after.nodes[0].x = 900
    expect(compareGraph('TREE', before, after)).toHaveLength(0)
    after.edges[1].conditionExpression = 'a >= 0'
    expect(compareGraph('TREE', before, after)).toMatchObject([{ kind: 'edge', id: 'branch', status: 'modified' }])
    const evidence = treeEvidence(before, { children: [{ hit: true, status: 'hit' }] })
    expect(evidence.edges.get('branch')).toBe('hit')
    after.edges[1].target = 'gate'
    expect(treeRoot(after)).toBeNull()
  })

  it('实验条件、比例、空跑和投放规则分开显示', () => {
    const root = experimentTree(samples.EXPERIMENT.after, samples.EXPERIMENT.before, 'right')
    expect(root.children[0].children[1]).toMatchObject({ conditionText: '20%', change: '修改' })
    expect(root.children[0].children[1].label).toContain('#202')
    expect(root.children[1].conditionText).toContain('不影响生产结果')
  })

  it('矩阵保留零和布尔假，不把无执行证据的静态格标记为命中', () => {
    const wrapper = mount(MatrixPreview, { props: { modelType: 'CROSS', definitionModel: {
      ...samples.CROSS.after, cells: [[false, 0], [null, '']],
    } } })
    expect(wrapper.findAll('.trace-data-cell').map(v => v.text())).toEqual(['false', '0', 'null', '""'])
    expect(wrapper.find('.trace-cross-cell--hit').exists()).toBe(false)
    wrapper.unmount()
  })
})

describe('评分卡底部计算公式', () => {
  it('仅修改基础分时，只看差异仍有完整的左右公式', () => {
    const before = samples.SCORE.after
    const wrapper = mount(ResourceVersionPreview, { props: {
      resourceType: 'RULE', comparing: true,
      original: { modelType: 'SCORE', modelJson: before },
      snapshot: { modelType: 'SCORE', modelJson: { ...before, initialScore: 625 } },
    } })
    expect(wrapper.findAll('.score-formula .expression').map(v => v.get('strong').text()))
      .toEqual(['totalScore = 500', 'totalScore = 625'])
    wrapper.unmount()
  })

  it('多条件、组内多个维度和负分分别进入对应的首匹配算式', () => {
    const config = structuredClone(samples.SCORE_ADV.after)
    const [first, second] = config.dimensionGroups
    first.weight = 0
    first.dimensions.push(second.dimensions[0])
    config.dimensionGroups.pop()
    first.dimensions[0].rules[0].conditions.push(second.dimensions[0].rules[0].conditions[0])
    first.dimensions[1].rules[0].score = -10
    const wrapper = mount(ScorePreview, { props: { definitionModel: config, modelType: 'SCORE_ADV' } })
    const text = wrapper.get('.expression').text()
    expect(text).toContain('0 × (IF(')
    expect(text).toContain('且')
    expect(text).toContain('× 2 + IF(')
    expect(text).toContain('-10, 0) × 1')
    expect(wrapper.find('.substitution').exists()).toBe(false)
    wrapper.unmount()
  })
  it.each(['SCORE', 'SCORE_ADV'])('%s 避开输出初始化的 null 赋值，按各自权重代入命中项', type => {
    const { after, run } = samples[type]
    const initial = { type: 'OPERATOR', token: '=', children: [{ type: 'VARIABLE', token: 'totalScore' }, { type: 'VALUE', value: null }] }
    const wrapper = mount(Trace, { props: { modelType: type, definitionModel: after, traceInfo: JSON.stringify([initial, ...run.trace]),
      inputParams: JSON.stringify(run.input), outputResult: JSON.stringify(run.output) } })
    const text = wrapper.get('.expression').text()
    expect(text).toContain(type === 'SCORE_ADV' ? '5000, 40, IF(月收入 大于等于 3000, 20, 0)) × 2' : '逾期次数 大于 0, -20, 0) × 1')
    expect(wrapper.get('.substitution strong').text()).toBe(type === 'SCORE_ADV'
      ? '300 + (40 × 1 × 2) + (20 × 1 × 1) = 400' : '500 + (50 × 2) = 600')
    expect(wrapper.vm.effectiveScoreItems[0].score).toBe(after.initialScore)
    wrapper.unmount()
  })
  it('基础分和权重为零时保留零值，缺少追踪时不推算执行结果', () => {
    const model = { initialScore: 0, scoreItems: [{ condition: 'age > 18', score: -5, weight: 0 }] }
    const wrapper = mount(ScorePreview, { props: { definitionModel: model, modelType: 'SCORE', running: true } })
    expect(wrapper.get('.expression').text()).toContain('总分 = 0')
    expect(wrapper.get('.expression').text()).toContain('IF(age > 18, -5, 0) × 0')
    expect(wrapper.get('.substitution').text()).toContain('无法还原')
    expect(wrapper.get('.total').text()).toContain('未记录')
    wrapper.unmount()
  })
})
