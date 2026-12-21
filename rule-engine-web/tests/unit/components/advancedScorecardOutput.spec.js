import { mount, shallowMount, flushPromises } from '@test-utils'
import { describe, expect, it } from 'vitest'
import AdvancedScorecard from '@/views/designer/AdvancedScorecard.vue'
import ScorePreview from '@/components/rule/preview/ScorePreview.vue'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'

const ref = (refId, code) => ({ kind: 'REFERENCE', refId, refType: 'VARIABLE', code, valueType: 'NUMBER' })
const target = ref('9007199254740993', 'AgePart')
const model = () => ({
  initialScore: 100,
  resultVar: { operand: ref(3, 'total') },
  dimensionGroups: [{ weight: 0.5, dimensions: [
    { subScoreOperand: { ...target }, weight: 1.5, rules: [{ score: 20, conditions: [{ leftOperand: ref(2, 'age'), operator: '>=', rightOperand: { kind: 'LITERAL', value: 18, valueType: 'NUMBER' } }] }] },
  ] }],
})

describe('复杂评分卡子分', () => {
  it('数值选择器在引用冲突时标明具体维度，更正后可清除提示', async () => {
    const wrapper = shallowMount({ ...AdvancedScorecard, methods: { ...AdvancedScorecard.methods, loadContent() {} } },
      { mocks: { $route: { params: {} }, $router: { back() {} } } })
    try {
      wrapper.vm.model = { ...model(), thresholds: [] }
      await flushPromises()
      const picker = wrapper.findComponent('[placeholder="选择子分赋值字段"]')
      expect(picker.props('writableOnly')).toBe(true)
      expect(picker.props('expectedType')).toBe('NUMBER')
      const dimension = wrapper.vm.model.dimensionGroups[0].dimensions[0]
      expect(wrapper.find('.subscore-error').exists()).toBe(false)
      for (const [id, text] of [[3, '总分'], [2, '输入']]) {
        picker.vm.$emit('input', ref(String(id), '过期名称'))
        await flushPromises()
        expect(wrapper.get('.subscore-error').text()).toContain(text)
      }
      picker.vm.$emit('input', target)
      await flushPromises()
      expect(wrapper.find('.subscore-error').exists()).toBe(false)
      expect(dimension.subScoreOperand.refId).toBe(target.refId)
      expect(wrapper.vm.buildTestParamsTemplate()).not.toHaveProperty('AgePart')
    } finally { wrapper.unmount() }
  })

  it('追踪展示实际返回的未加权分，零分与旧记录缺失分开处理', async () => {
    const wrapper = mount(ScorePreview, { props: { running: true, modelType: 'SCORE_ADV',
      definitionModel: model(), output: { total: 115, AgePart: 20 } } })
    try {
      expect(wrapper.get('.score-parts').text()).toContain('AgePart')
      expect(wrapper.get('.score-parts b').text()).toBe('20')
      await wrapper.setProps({ output: { total: 100, AgePart: 0 } })
      expect(wrapper.get('.score-parts b').text()).toBe('0')
      await wrapper.setProps({ output: { total: 100 } })
      expect(wrapper.get('.score-parts b').text()).toBe('未记录')
    } finally { wrapper.unmount() }
  })

  it('仅更换子分字段 ID 也属于配置变更', () => {
    const next = model()
    next.dimensionGroups[0].dimensions[0].subScoreOperand.refId = '9007199254740994'
    const diff = buildRuleVersionDiff({ modelType: 'SCORE_ADV', leftModelJson: model(), rightModelJson: next })
    const dim = diff.sections.find(s => s.key === 'dimensionGroups').lanes[0].children[0]
    expect(dim.fields.find(f => f.key === 'subScoreOperand')).toMatchObject({ status: 'modified' })
  })
})
