import { mount } from '@test-utils'
import AdvancedScorecard from '@/views/designer/AdvancedScorecard.vue'
import ScorePreview from '@/components/rule/preview/ScorePreview.vue'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'

const ref = (refId,code) => ({ kind: 'REFERENCE', refType: 'VARIABLE', refId, code, label: code, valueType: 'NUMBER' })
const leaf = (id,code) => ({ type: 'leaf', leftOperand: ref(id,code), operator: '>', rightOperand: { kind: 'LITERAL', value: 5, valueType: 'NUMBER' } })
const tree = () => ({ type: 'group', op: 'AND', children: [leaf(1,'age'), { type: 'group', op: 'OR', children: [leaf(2,'income'), leaf(3,'limit')] }] })
const card = rule => ({ initialScore: 100, resultVar: { varCode: 'total', operand: ref(9,'total') }, thresholds: [],
  dimensionGroups: [{ dimensions: [{ varLabel: '信用', rules: [rule] }] }] })

test('新档位用条件树，已有树优先于旧条件，嵌套字段参与引用、试算及子分冲突校验', () => {
  const rule = { conditionRoot: tree(), conditions: [leaf(4,'obsolete')], score: 10 }
  const model = card(rule)
  const methods = AdvancedScorecard.methods
  const ctx = { model, projectRefs: [] }
  methods.normalizeModel.call(ctx)
  expect(rule.conditions).toBeUndefined()
  expect(rule.conditionRoot).toEqual(tree())
  expect(methods.collectSelectedVarItems.call(ctx).map(item => item._varId)).toEqual([9,1,2,3])
  expect(Object.keys(methods.buildTestParamsTemplate.call(ctx)).sort()).toEqual(['age','income','limit'])
  const dim = model.dimensionGroups[0].dimensions[0]
  dim.subScoreOperand = ref('3','oldLimit')
  expect(AdvancedScorecard.computed.subScoreErrors.call(ctx).get(dim)).toContain('输入')
  methods.addRule.call(ctx,0,0)
  expect(dim.rules[1].conditionRoot).toMatchObject({ type: 'group', op: 'AND', children: [{ type: 'leaf' }] })
  expect(JSON.parse(methods.serializeDesignerDraft.call(ctx)).dimensionGroups[0].dimensions[0].rules[0]).toEqual({ conditionRoot: tree(), score: 10 })
})

test('预览和计分公式保留嵌套或关系，版本对比识别关系变化', async () => {
  const model = card({ conditionRoot: tree(), score: 10 })
  const wrapper = mount(ScorePreview, { props: { modelType: 'SCORE_ADV', definitionModel: model, running: true,
    output: { total: 110 }, records: [{ status: 'hit', score: 10, subtotalDisplay: 110 }] } })
  try {
    expect(wrapper.get('.evaluation').text()).toMatch(/age.*且.*\(.*income.*或.*limit.*\)/)
    expect(wrapper.get('.score-formula').text()).toMatch(/income.*或.*limit/)
    const other = structuredClone(model)
    other.dimensionGroups[0].dimensions[0].rules[0].conditionRoot.children[1].op = 'AND'
    const diff = buildRuleVersionDiff({ modelType: 'SCORE_ADV', leftModelJson: model, rightModelJson: other })
    expect(diff.summary.modified).toBeGreaterThan(0)
  } finally { wrapper.unmount() }
})
