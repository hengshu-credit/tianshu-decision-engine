import { shallowMount } from '@test-utils'

const GroupActionForm = (await vi.importActual('@/views/experiment/GroupActionForm.vue')).default

describe('GroupActionForm', () => {
  test('未发布规则仅在已绑定分组回显，其他分组不能选择，也不按旧编码猜测当前规则', () => {
    const rules = [
      { id: 12, ruleCode: 'CREDIT', disabled: true },
      { id: 13, ruleCode: 'OTHER', disabled: true },
      { id: 14, ruleCode: 'LIVE', disabled: false },
    ]
    const wrapper = shallowMount(GroupActionForm, { props: { row: { ruleId: 12 }, rulesForProject: rules } })
    expect(wrapper.vm.boundRule.id).toBe(12)
    expect(wrapper.vm.groupRules.map(rule => rule.id)).toEqual([12, 14])
    wrapper.unmount()
    const stale = shallowMount(GroupActionForm, { props: { row: { ruleId: 99, ruleCode: 'CREDIT' }, rulesForProject: rules } })
    expect(stale.vm.boundRule).toBeUndefined()
    expect(stale.vm.groupRules.map(rule => rule.id)).toEqual([14])
    expect(stale.findComponent({ name: 'RuleCallVersionSelect' }).exists()).toBe(false)
    stale.unmount()
  })
  test('选择指定版本并在更换规则时清除旧绑定', () => {
    const row = { ruleId: 8, ruleCode: 'score_card' }
    const wrapper = shallowMount(GroupActionForm, { props: { row } })
    wrapper.vm.onVersionSelect({ versionMode: 'FIXED', versionBindingId: '40' })
    expect(row.versionBindingId).toBe('40')
    wrapper.vm.onRuleSelect({ id: 8, ruleCode: 'renamed' })
    expect(row.versionBindingId).toBe('40')
    wrapper.vm.onRuleSelect({ id: 9, ruleCode: 'another' })
    expect(row.versionMode).toBe('LATEST'); expect(row.versionBindingId).toBeNull(); wrapper.unmount()
  })
  test('选择规则时同时写入稳定 ID 和编码快照', () => {
    const row = { ruleId: null, ruleCode: '' }
    const wrapper = shallowMount(GroupActionForm, {
      props: { row, rulesForProject: [] },
      stubs: {
        'el-row': true,
        'el-col': true,
        'el-select': true,
        'el-option': true,
        'el-input': true,
        'el-input-number': true,
        'el-switch': true,
        'el-button': true,
        'rule-execution-selector': true
      }
    })

    wrapper.vm.onRuleSelect({ id: 8, ruleCode: 'score_card' })

    expect(row.ruleId).toBe(8)
    expect(row.ruleCode).toBe('score_card')
  })

  test('清空选择时同时清空 ID 和编码快照', () => {
    const row = { ruleId: 8, ruleCode: 'score_card' }
    const wrapper = shallowMount(GroupActionForm, {
      props: { row, rulesForProject: [] },
      stubs: ['el-row', 'el-col', 'el-select', 'el-option', 'el-input', 'el-input-number', 'el-switch', 'el-button', 'rule-execution-selector']
    })

    wrapper.vm.onRuleSelect(null)

    expect(row.ruleId).toBeNull()
    expect(row.ruleCode).toBe('')
  })
})
