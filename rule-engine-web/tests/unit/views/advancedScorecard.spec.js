import ConditionGroupEditor from '@/components/decision/ConditionGroupEditor.vue'
import AdvancedScorecard from '@/views/designer/AdvancedScorecard.vue'

describe('AdvancedScorecard', () => {
  test('维度可选子分赋值字段并参与引用收集', () => {
    const dimension = { varLabel: '信用维度', subScoreOperand: null }
    const operand = { kind: 'REFERENCE', refId: 8, refType: 'VARIABLE', code: 'creditSubScore', valueType: 'NUMBER' }
    const context = { model: { resultVar: { operand: null }, levelVar: null, dimensionGroups: [{ dimensions: [dimension] }] }, varPickerOptions: [] }

    AdvancedScorecard.methods.setSubScoreOperand.call(context, dimension, operand)
    const selected = AdvancedScorecard.methods.collectSelectedVarItems.call(context)

    expect(dimension.subScoreOperand).toEqual(operand)
    expect(selected).toContainEqual(expect.objectContaining({ _varId: 8, _refType: 'VARIABLE' }))
  })

  test('复杂评分卡枚举条件阈值反解析为枚举值并保留内容', () => {
    const condition = {
      leftOperand: { kind: 'REFERENCE', code: 'nature', valueType: 'ENUM', refId: 7, refType: 'VARIABLE' },
      rightOperand: { kind: 'LITERAL', value: '国有企业', valueType: 'STRING' },
      value: '国有企业',
    }
    const context = {
      model: { dimensionGroups: [{ dimensions: [{ rules: [{ conditions: [condition] }] }] }] },
      enumOptionsForOperand: () => [{ value: 'A', label: '国有企业' }],
    }

    AdvancedScorecard.methods.normalizeEnumConditions.call(context)

    expect(condition.rightOperand).toMatchObject({ value: 'A', valueType: 'ENUM', optionValue: 'A', optionLabel: '国有企业' })
    expect(condition.value).toBe('A')
  })

  test('将结果、维度、条件和等级结果统一转换为操作数', () => {
    const context = {
      model: {
        initialScore: 100,
        resultVar: { varCode: 'score', _varId: 1, _refType: 'VARIABLE' },
        dimensionGroups: [{
          weight: 1,
          dimensions: [{
            varCode: 'age', _varId: 2, _refType: 'VARIABLE', weight: 1,
            rules: [{ conditions: [{ varCode: 'age', _varId: 2, _refType: 'VARIABLE', operator: '>=', value: '18' }], score: 10 }]
          }]
        }],
        thresholds: [{ min: 0, max: 100, result: 'LOW' }]
      },
      $set(target, key, value) { target[key] = value }
    }

    AdvancedScorecard.methods.normalizeModel.call(context)

    const rule = context.model.dimensionGroups[0].dimensions[0].rules[0]
    expect(rule.conditionRoot).toMatchObject({ type: 'group', op: 'AND' })
    expect(rule.conditions).toBeUndefined()
    const condition = rule.conditionRoot.children[0]
    expect(context.model.resultVar.operand).toMatchObject({ kind: 'REFERENCE', refId: 1 })
    expect(context.model.dimensionGroups[0].dimensions[0].operand).toMatchObject({ kind: 'REFERENCE', refId: 2 })
    expect(condition.leftOperand).toMatchObject({ kind: 'REFERENCE', refId: 2 })
    expect(condition.rightOperand).toMatchObject({ kind: 'LITERAL', value: '18' })
    expect(context.model.thresholds[0].resultOperand).toMatchObject({ kind: 'LITERAL', value: 'LOW' })
  })

  test('测试参数不会把引用操作数当作条件样例值', () => {
    const context = {
      model: {
        dimensionGroups: [{ dimensions: [{
          varCode: 'age',
          rules: [{ conditions: [{
            varCode: 'age',
            value: 'income',
            rightOperand: { kind: 'REFERENCE', code: 'income', refId: 2, refType: 'VARIABLE' }
          }] }]
        }] }]
      },
      projectRefs: [{ refCode: 'age', refType: 'VARIABLE', varType: 'NUMBER', varObj: { varSource: 'INPUT' } }]
    }

    expect(AdvancedScorecard.methods.buildTestParamsTemplate.call(context)).toEqual({ age: 0, income: '' })
  })

  test('条件按模型输出来源展示状态操作符并移除无用右值', () => {
    const condition = {
      leftOperand: {
        kind: 'REFERENCE', code: 'risk.score', valueType: 'DOUBLE', refId: 21,
        refType: 'MODEL_OUTPUT', sourceType: 'model'
      },
      operator: 'source_output_missing',
      rightOperand: { kind: 'LITERAL', value: '0', valueType: 'NUMBER' }
    }
    expect(AdvancedScorecard.components.ConditionGroupEditor).toBe(ConditionGroupEditor)
    const context = { ...ConditionGroupEditor.methods, notifyChanged: vi.fn() }
    expect(context.operatorGroups(condition).map(group => group.label)).toEqual(['值判断', '来源状态'])
    context.onOpChange(condition)
    expect(condition.rightOperand).toBeNull()
    expect(context.operatorRequiresValue(condition)).toBe(false)
  })

  test('没有结果变量时阻止保存并提示配置', () => {
    const context = {
      model: { resultVar: { varCode: '', _varId: null, operand: null } },
      $message: { warning: vi.fn() }
    }

    expect(AdvancedScorecard.methods.validateResultVariable.call(context)).toBe(false)
    expect(context.$message.warning).toHaveBeenCalledWith('请先选择复杂评分卡的结果变量')
  })
})
