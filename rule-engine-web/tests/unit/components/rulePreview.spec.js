import { mount } from '@test-utils'
import ScorePreview from '@/components/rule/preview/ScorePreview.vue'
import { scoreComparison } from '@/components/rule/preview/scoreFormula'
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
  it.each([['>=','≥'], ['<=','≤'], ['==','='], ['!=','≠'], ['>','>'], ['<','<']])('比较符 %s 只缩写操作符，不改字段名、字符串或原始条件', (operator, expected) => {
    const model = structuredClone(samples.SCORE.after)
    const row = model.scoreItems[0]
    row.condOperator = operator
    row.leftOperand.label = '大于等于测试'
    const wrapper = mount(ScorePreview, { props: { modelType: 'SCORE', definitionModel: model } })
    expect(wrapper.get('.expression code').text()).toBe('IF(大于等于测试 ' + expected + ' 5000, 50, 0) × 2')
    expect(row.condOperator).toBe(operator)
    expect(scoreComparison({ operator }, '', '不等于').threshold).toBe('不等于')
    wrapper.unmount()
  })
  it('区间保留闭区间，空值和布尔操作不额外拼接阈值', () => {
    expect(scoreComparison({ operator: 'between', condValue: '0,5000' }, '介于', '0,5000')).toEqual({ symbol: '∈', threshold: '[0, 5000]' })
    expect(scoreComparison({ operator: 'not_between', value: '0,5000' }, '不介于', '0,5000')).toEqual({ symbol: '∉', threshold: '[0, 5000]' })
    expect(scoreComparison({ operator: 'is_null' }, '为空', 1)).toEqual({ symbol: '= null', threshold: '' })
    expect(scoreComparison({ operator: 'is_false' }, '为假', 1)).toEqual({ symbol: '= false', threshold: '' })
  })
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
    expect(text).toContain('&&')
    expect(text).toContain('× 2 + IF(')
    expect(text).toContain('-10, 0) × 1')
    expect(wrapper.find('.substitution').exists()).toBe(false)
    expect(wrapper.find('.expression .formula-reading, .expression .term-value, .expression .formula-total').exists()).toBe(false)
    wrapper.unmount()
  })
  it.each(['SCORE', 'SCORE_ADV'])('%s 避开输出初始化的 null 赋值，按各自权重代入命中项', type => {
    const { after, run } = samples[type]
    const initial = { type: 'OPERATOR', token: '=', children: [{ type: 'VARIABLE', token: 'totalScore' }, { type: 'VALUE', value: null }] }
    const wrapper = mount(Trace, { props: { modelType: type, definitionModel: after, traceInfo: JSON.stringify([initial, ...run.trace]),
      inputParams: JSON.stringify(run.input), outputResult: JSON.stringify(run.output) } })
    const formula = wrapper.get('.score-formula .expression')
    const advanced = type === 'SCORE_ADV'
    expect(formula.get('strong').text()).toBe(advanced ? 'totalScore = 300' : 'totalScore = 500')
    expect(formula.findAll('.formula-reading').map(v => v.text())).toEqual(['5500', '0'])
    expect(formula.findAll('.chosen').map(v => v.text())).toEqual(advanced ? ['40', '20'] : ['50', '0'])
    expect(formula.findAll('.operand.is-hit .term-value').map(v => v.text())).toEqual(advanced ? ['80', '20'] : ['100'])
    expect(formula.findAll('.branch-hit').map(v => v.text())).toEqual(advanced
      ? ['月收入(5500) ≥ 5000, 40', '逾期次数(0) = 0, 20']
      : ['月收入(5500) ≥ 5000, 50'])
    expect(formula.findAll('.term-value').map(v => v.text())).toEqual(advanced ? ['80', '20'] : ['100', '0'])
    expect(formula.findAll('.operand code').map(v => v.text())).toEqual(advanced
      ? ['1 × (IF(月收入(5500) ≥ 5000, 40, IF(月收入 ≥ 3000, 20, 0)) × 2)', '1 × (IF(逾期次数(0) = 0, 20, 0) × 1)']
      : ['IF(月收入(5500) ≥ 5000, 50, 0) × 2', 'IF(逾期次数(0) > 0, -20, 0) × 1'])
    expect(formula.get('.formula-total').text()).toBe(advanced ? '= 400' : '= 600')
    expect(wrapper.find('.substitution').exists()).toBe(false)
    expect(wrapper.vm.effectiveScoreItems[0].score).toBe(after.initialScore)
    wrapper.unmount()
  })
  it('复杂评分卡在原公式内标记第二档命中，组内多个维度汇总后再核对总分', async () => {
    const model = structuredClone(samples.SCORE_ADV.after)
    const [first, second] = model.dimensionGroups
    first.dimensions.push(second.dimensions[0])
    model.dimensionGroups.pop()
    first.weight = 0.5
    const wrapper = mount(ScorePreview, { props: {
      definitionModel: model, modelType: 'SCORE_ADV', running: true, output: { totalScore: 330 },
      records: [
        { status: 'miss', inputValue: '4900' },
        { status: 'hit', inputValue: '4500', score: 20, subtotalDisplay: '320' },
        { status: 'hit', inputValue: '0', score: 10, subtotalDisplay: '330' },
      ],
    } })
    const formula = wrapper.get('.expression')
    expect(formula.findAll('.formula-reading').map(el => el.text())).toEqual(['4900', '4500', '0'])
    expect(formula.findAll('.chosen').map(el => el.text())).toEqual(['20', '20'])
    expect(formula.findAll('.operand.is-hit')).toHaveLength(1)
    expect(formula.findAll('.branch-hit').map(el => el.text())).toEqual(['月收入(4500) ≥ 3000, 20', '逾期次数(0) = 0, 20'])
    expect(formula.get('.term-value').text()).toBe('30')
    expect(formula.get('.formula-total').text()).toBe('= 330')
    await wrapper.setProps({ output: { totalScore: 332 } })
    expect(formula.find('.formula-total, .term-value').exists()).toBe(false)
    expect(formula.text()).toContain('无法还原')
    wrapper.unmount()
  })
  it('未命中和扣分在对应 IF 原位展示，不丢失最终零分', () => {
    const model = { ...samples.SCORE.after, initialScore: 20 }
    const wrapper = mount(ScorePreview, { props: {
      modelType: 'SCORE', definitionModel: model, running: true, output: { totalScore: 0 },
      records: [{ status: 'miss', inputValue: 0 }, { status: 'hit', score: -20, inputValue: 1, subtotalDisplay: '0' }],
    } })
    expect(wrapper.findAll('.expression .chosen').map(el => el.text())).toEqual(['0', '-20'])
    expect(wrapper.findAll('.operand.is-hit .branch-hit').map(el => el.text())).toEqual(['逾期次数(1) > 0, -20'])
    expect(wrapper.findAll('.expression .term-value').map(el => el.text())).toEqual(['0', '-20'])
    expect(wrapper.get('.expression .formula-total').text()).toBe('= 0')
    wrapper.unmount()
  })
  it('零权重命中仍高亮，缺少追踪时不推算执行结果或高亮', async () => {
    const model = { initialScore: 0, scoreItems: [{ condition: 'age > 18', score: -5, weight: 0 }] }
    const wrapper = mount(ScorePreview, { props: { definitionModel: model, modelType: 'SCORE', running: true } })
    expect(wrapper.get('.expression').text()).toContain('总分 = 0')
    expect(wrapper.get('.expression').text()).toContain('IF(age > 18, -5, 0) × 0')
    expect(wrapper.get('.expression .formula-warning').text()).toContain('无法还原')
    expect(wrapper.find('.formula-total, .term-value, .formula-reading').exists()).toBe(false)
    expect(wrapper.get('.total').text()).toContain('未记录')
    expect(wrapper.find('.operand.is-hit, .branch-hit').exists()).toBe(false)
    await wrapper.setProps({ records: [{ status: 'hit', score: 0, subtotalDisplay: '0' }] })
    expect(wrapper.get('.operand.is-hit .branch-hit').text()).toBe('age > 18, -5')
    expect(wrapper.get('.operand.is-hit .term-value').text()).toBe('0')
    wrapper.unmount()
  })
})
