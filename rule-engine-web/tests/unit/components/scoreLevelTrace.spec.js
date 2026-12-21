import { mount } from '@test-utils'
import { describe, expect, it } from 'vitest'
import TraceReport from '@/views/test/trace/TraceReport.vue'
import ScorePreview from '@/components/rule/preview/ScorePreview.vue'
import { scoreLevelTrace, nextThreshold, thresholdCondition } from '@/utils/scorecardLevel'
import { buildRuleVersionDiff } from '@/utils/ruleVersionDiff'
import Scorecard from '@/views/designer/Scorecard.vue'
import AdvancedScorecard from '@/views/designer/AdvancedScorecard.vue'

const cutoff = { kind: 'REFERENCE', valueType: 'NUMBER', code: 'cutoff', refType: 'VARIABLE', refId: '9007199254740993' }
const model = {
  initialScore: -5, resultVar: { varCode: 'score' }, levelVar: { varCode: 'grade' },
  scoreItems: [], dimensionGroups: [],
  thresholds: [
    { operator: 'is_null', nullOperand: cutoff, result: '空' },
    { minInfinite: true, maxOperand: cutoff, rangeBoundary: '(]', result: '低' },
    { minOperand: cutoff, maxInfinite: true, rangeBoundary: '()', result: '高' },
  ],
}
const branch = (predicate, next) => ({ type: 'IF', children: [predicate, {}, next] })
const statements = [
  { type: 'OPERATOR', token: '=', value: '未知' },
  branch({ value: false, children: [{ value: -5 }] },
    branch({ value: true, children: [{ token: '=', children: [{ token: '_scoreBound1_max' }], value: -5 }] },
      branch({ evaluated: false }))),
]

describe('等级配置、版本对比和追踪', () => {
  it('继承上界时保留精确 ID、互补开闭且不共享对象', () => {
    const next = nextThreshold(model.thresholds.slice(0, 2))
    expect(next.minOperand).toEqual(cutoff)
    expect(next.minOperand).not.toBe(cutoff)
    expect(next.rangeBoundary).toBe('()')
    expect(thresholdCondition({ min: -9, max: -5 })).toBe('[-9, -5)')
  })
  it.each([Scorecard, AdvancedScorecard])('$name 收集边界输入及精确引用', component => {
    const ctx = { model, projectRefs: [] }
    expect(component.methods.collectSelectedVarItems.call(ctx)).toContainEqual(expect.objectContaining({ _varId: cutoff.refId, _refType: 'VARIABLE' }))
    expect(component.methods.buildTestParamsTemplate.call(ctx)).toHaveProperty('cutoff')
  })
  it.each(['SCORE', 'SCORE_ADV'])('%s 批量执行追踪中等级是判定节点且展示未分档次数', async modelType => {
    const band = { kind: 'band', name: '低 · (-∞, cutoff]', site: 'level-1', hit: 1, miss: 2, evaluated: 3, calls: 3 }
    const wrapper = mount(TraceReport, { props: { model: modelType, node: {
      kind: 'gate', site: 'levels', noHitCalls: 2, children: [band],
    } } })
    try {
      expect(wrapper.text()).toContain('未命中任何等级 2 次')
      expect(wrapper.text()).toContain('低 · (-∞, cutoff]')
      await wrapper.setProps({ node: band })
      expect(wrapper.text()).toContain('等级判定')
      expect(wrapper.text()).not.toContain('平均贡献')
    } finally { wrapper.unmount() }
  })

  it.each(['SCORE', 'SCORE_ADV'])('%s 动态端点与跳过状态使用本次证据', modelType => {
    const levelTrace = scoreLevelTrace(model, statements)
    expect(levelTrace.map(item => item.status)).toEqual(['miss', 'hit', 'skipped'])
    expect(scoreLevelTrace(model, []).map(item => item.status)).toEqual(['missing', 'missing', 'missing'])
    const wrapper = mount(ScorePreview, { props: { modelType, definitionModel: model, running: true,
      output: { score: -5, grade: '低' }, levelTrace } })
    try {
      const levels = wrapper.get('.level-summary')
      expect(levels.text()).toContain('cutoff为空')
      expect(levels.get('.hit').text()).toContain('(-∞, cutoff]')
      expect(levels.get('.hit').text()).toContain('上界 -5')
      expect(levels.get('.skipped').text()).toContain('(cutoff, +∞)')
      expect(levels.text()).toContain('grade · 低')
    } finally { wrapper.unmount() }
    const right = structuredClone(model)
    right.thresholds[1].rangeBoundary = '()'
    right.thresholds[2].minOperand = { ...cutoff, refId: '99' }
    const result = buildRuleVersionDiff({ modelType, leftModelJson: model, rightModelJson: right })
    const rows = result.sections.find(section => section.key === 'thresholds').lanes
    expect(rows.map(row => row.status)).toEqual(['unchanged', 'modified', 'modified'])
  })
})
