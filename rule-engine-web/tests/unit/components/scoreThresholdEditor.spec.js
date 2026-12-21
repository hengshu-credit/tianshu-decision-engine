import { shallowMount, flushPromises } from '@test-utils'
import { toRaw } from 'vue'
import ScoreThresholdEditor from '@/components/decision/ScoreThresholdEditor.vue'
import Scorecard from '@/views/designer/Scorecard.vue'
import AdvancedScorecard from '@/views/designer/AdvancedScorecard.vue'
import { changeThreshold } from '@/utils/scorecardLevel'

const RangeInput = {
  name: 'RangeInput', props: ['modelValue', 'min'], emits: ['update:modelValue'],
  template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
}

function mountLevels(thresholds) {
  return shallowMount(ScoreThresholdEditor, {
    props: { thresholds, onChange: changeThreshold },
    stubs: { 'el-input-number': RangeInput },
  })
}

test('两侧分别记住数值、字段和开闭，经过无穷和空值判断后仍能回到原区间', () => {
  const original = { min: -12.5, max: 0, rangeBoundary: '(]', result: 'E' }
  const row = { ...original }
  const lower = { kind: 'REFERENCE', refId: '9007199254740993', refType: 'VARIABLE', code: 'lower', valueType: 'NUMBER' }
  const upper = { ...lower, refId: '8', code: 'upper', versionMode: 'FIXED', versionId: '19' }
  const wrapper = mountLevels([row])
  const editor = wrapper.vm
  try {
    editor.setMode(row, 'min', 'content')
    editor.setOperand(row, 'minOperand', lower)
    editor.setMode(row, 'max', 'content')
    editor.setOperand(row, 'maxOperand', upper)
    editor.setMode(row, 'max', 'infinite')
    expect(row.rangeBoundary).toBe('()')
    expect(JSON.stringify(row)).not.toContain('upper')
    editor.setOperator(row, 'is_null')
    expect(JSON.stringify(row)).not.toContain('lower')
    editor.setOperand(row, 'nullOperand', upper)
    editor.setOperator(row, 'not_null')
    editor.setOperand(row, 'nullOperand', lower)
    editor.setOperator(row, 'range')
    expect(row).toMatchObject({ minOperand: lower, maxInfinite: true, rangeBoundary: '()' })
    expect(row.nullOperand).toBeFalsy()
    editor.setMode(row, 'min', 'infinite')
    editor.setMode(row, 'max', 'content')
    expect(row).toMatchObject({ minInfinite: true, maxOperand: upper, rangeBoundary: '(]' })
    editor.setMode(row, 'min', 'content')
    expect(row.minOperand).toEqual(lower)
    editor.setOperator(row, 'is_null')
    expect(row.nullOperand).toEqual(upper)
    editor.setOperator(row, 'not_null')
    expect(row.nullOperand).toEqual(lower)
    editor.setOperator(row, 'range')
    editor.setMode(row, 'min', 'number')
    editor.setMode(row, 'max', 'number')
    expect(JSON.parse(JSON.stringify(row))).toEqual(original)
  } finally { wrapper.unmount() }
})

test('同一行使用最近一次输入，明确清空不恢复旧值，其他行和新载入的配置不共用记录', () => {
  const row = { min: 0, max: 60 }
  const another = { min: 60, max: 70 }
  const wrapper = mountLevels([row, another])
  const editor = wrapper.vm
  try {
    editor.setMode(row, 'max', 'content')
    editor.setOperand(row, 'maxOperand', { kind: 'LITERAL', value: '123.50', valueType: 'NUMBER' })
    editor.setMode(another, 'max', 'content')
    editor.setMode(row, 'max', 'number')
    expect(row.max).toBe(60)
    row.max = 63
    editor.setMode(row, 'max', 'content')
    expect(row.maxOperand.value).toBe('123.50')
    editor.setOperand(row, 'maxOperand', null)
    editor.setMode(row, 'max', 'number')
    expect(row.max).toBe(63)
    row.max = null
    editor.setMode(row, 'max', 'content')
    expect(row.maxOperand).toBeNull()
    editor.setMode(row, 'max', 'number')
    expect(row.max).toBeNull()
    editor.setMode(another, 'max', 'number')
    expect(another.max).toBe(70)
    const replacement = { maxMode: 'content', maxOperand: null }
    editor.setMode(replacement, 'max', 'number')
    expect(replacement.max).toBeNull()
  } finally { wrapper.unmount() }
})

test('旧区间两端交替切换后保持缺省边界，恢复单侧时不会撤销对侧调整', () => {
  const row = { min: 0, max: 60, result: 'E' }
  const before = JSON.stringify(row)
  const wrapper = mountLevels([row])
  const editor = wrapper.vm
  try {
    editor.setMode(row, 'min', 'infinite')
    editor.setMode(row, 'max', 'infinite')
    editor.setMode(row, 'min', 'number')
    editor.setMode(row, 'max', 'number')
    expect(JSON.stringify(row)).toBe(before)

    editor.setMode(row, 'min', 'infinite')
    editor.toggle(row, 'max')
    editor.setMode(row, 'min', 'number')
    expect(row.rangeBoundary).toBe('[]')
  } finally { wrapper.unmount() }
})

test('继承上一档的内容边界被手动清空后，切换类型不再带回原字段', () => {
  const row = { minOperand: { kind: 'REFERENCE', refType: 'VARIABLE', refId: 4, code: 'scoreLimit', valueType: 'NUMBER' }, max: 80 }
  const wrapper = mountLevels([row])
  const editor = wrapper.vm
  try {
    editor.setMode(row, 'min', 'number')
    row.min = 60
    editor.setMode(row, 'min', 'content')
    editor.setOperand(row, 'minOperand', null)
    expect(editor.mode(row, 'min')).toBe('content')
    editor.setMode(row, 'min', 'number')
    expect(row.min).toBe(60)
    editor.setMode(row, 'min', 'content')
    expect(row.minOperand).toBeNull()
  } finally { wrapper.unmount() }
})

test('区间输入保持原对象并上报范围变化，删除准确指向所选行', async () => {
  const thresholds = [{ min: 0, max: 50, result: 'A' }, { min: 50, max: 100, result: 'B' }]
  const wrapper = shallowMount(ScoreThresholdEditor, {
    props: { thresholds }, stubs: { 'el-input-number': RangeInput },
  })
  try {
    const inputs = wrapper.findAllComponents(RangeInput)
    expect(inputs.map(input => input.props('min'))).toEqual([-Infinity, 0, -Infinity, 50])
    await inputs[0].find('input').setValue('-25')
    expect(wrapper.emitted('change-min')[0][1]).toBe(-25)
    await inputs[2].find('input').setValue('60')
    expect(toRaw(wrapper.emitted('change-min')[1][0])).toBe(thresholds[1])
    expect(wrapper.emitted('change-min')[1][1]).toBe(60)
    expect(thresholds[1].min).toBe(50)
    await wrapper.get('[aria-label="删除等级 2"]').trigger('click')
    expect(wrapper.emitted('remove')).toEqual([[1]])
    expect(thresholds).toHaveLength(2)
  } finally { wrapper.unmount() }
})

test('空区间显示调用方空态，新增区间后恢复原有序号及等级结果', async () => {
  const wrapper = shallowMount(ScoreThresholdEditor, {
    props: { thresholds: [] }, slots: { empty: '<p>尚未配置等级</p>' },
  })
  try {
    expect(wrapper.text()).toContain('尚未配置等级')
    await wrapper.setProps({ thresholds: [{ min: 0, max: 20, result: '' }, { min: 20, max: 40, result: 'B' }] })
    expect(wrapper.text()).not.toContain('尚未配置等级')
    expect(wrapper.findAll('.thresh-badge').map(row => row.text())).toEqual(['等级 1', 'B'])
  } finally { wrapper.unmount() }
})

test.each([
  [Scorecard, '低风险', 0, 'STRING'],
  [AdvancedScorecard, '"低风险"', '0', ''],
])('$name 通过公共区间组件编辑后保留本模型的值转换、ID及删除语义', async (component, textResult, zeroResult, expectedType) => {
  const wrapper = shallowMount({ ...component, methods: { ...component.methods, loadContent() {} } }, {
    mocks: { $route: { params: {} }, $router: { back() {} } },
    stubs: { ScoreThresholdEditor: false, 'el-input-number': RangeInput },
  })
  try {
    await flushPromises()
    wrapper.vm.addThreshold()
    wrapper.vm.addThreshold()
    await flushPromises()
    const editor = wrapper.getComponent(ScoreThresholdEditor)
    const threshold = wrapper.vm.model.thresholds[0]
    const rangeInputs = editor.findAllComponents(RangeInput)
    await rangeInputs[0].find('input').setValue('5')
    expect(rangeInputs[1].props('min')).toBe(5)
    await rangeInputs[0].find('input').setValue('0')
    await rangeInputs[1].find('input').setValue('45')
    expect(wrapper.vm.model.thresholds[0]).toBe(threshold)
    expect(JSON.parse(wrapper.vm.serializeDesignerDraft()).thresholds[0]).toMatchObject({ min: 0, max: 45 })
    const picker = editor.findAllComponents('operand-picker-stub')[0]
    expect(picker.props('expectedType')).toBe(expectedType)
    picker.vm.$emit('input', { kind: 'LITERAL', value: '低风险', valueType: 'STRING' })
    await flushPromises()
    expect(JSON.parse(wrapper.vm.serializeDesignerDraft()).thresholds[0].result).toBe(textResult)
    picker.vm.$emit('input', { kind: 'LITERAL', value: 0, valueType: 'NUMBER' })
    await flushPromises()
    expect(JSON.parse(wrapper.vm.serializeDesignerDraft()).thresholds[0].result).toBe(zeroResult)
    const reference = { kind: 'REFERENCE', refId: '9007199254740993', refType: 'VARIABLE', code: 'Raw_Grade', valueType: 'STRING' }
    picker.vm.$emit('input', reference)
    await flushPromises()
    expect(JSON.parse(wrapper.vm.serializeDesignerDraft()).thresholds[0].resultOperand).toEqual(reference)
    picker.vm.$emit('input', null)
    await flushPromises()
    expect(JSON.parse(wrapper.vm.serializeDesignerDraft()).thresholds[0]).toMatchObject({ resultOperand: null, result: '' })
    const kept = wrapper.vm.model.thresholds[1]
    await editor.get('[aria-label="删除等级 1"]').trigger('click')
    expect(wrapper.vm.model.thresholds).toHaveLength(1)
    expect(wrapper.vm.model.thresholds[0]).toBe(kept)
    await editor.get('[aria-label="删除等级 1"]').trigger('click')
    expect(editor.text()).toContain('暂未配置等级')
  } finally { wrapper.unmount() }
})
