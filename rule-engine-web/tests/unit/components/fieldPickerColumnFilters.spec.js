import { mount } from '@vue/test-utils'
import FieldPickerPanel from '@/components/common/FieldPickerPanel.vue'

const variable = (id, name, code, extra = {}) => ({
  _varId: id, _refType: 'VARIABLE', varLabel: name, varCode: code, varType: 'NUMBER', ...extra,
})
const open = (wrapper, key) => wrapper.get(`[data-column-key="${key}"] .fp-filter-trigger`).trigger('click')
const input = wrapper => wrapper.get('.fp-filter-menu input')
const choices = wrapper => wrapper.findAll('.fp-filter-choice').map(choice => choice.text())
const codes = wrapper => wrapper.vm.rows.map(row => row.node.code)
function panel(props) {
  return mount(FieldPickerPanel, { attachTo: document.body, props: { visible: true, ...props } })
}

describe('内容选择器表头筛选', () => {
  test('未渲染的页也提供候选，输入包含匹配与选择精确值可以组合和分别清除', async () => {
    const many = Array.from({ length: 100 }, (_, index) => variable(index + 1, '其他字段' + index, 'other' + index))
    const wrapper = panel({ items: [...many,
      variable(201, 'Score', 'riskA'), variable(202, 'Scorecard', 'riskB'), variable(203, 'Score', 'scoreC'),
    ], initialPageSize: 25 })
    try {
      wrapper.vm.setPage(3)
      await open(wrapper, 'name')
      expect(choices(wrapper)).toHaveLength(50)
      await input(wrapper).setValue('sCoRe')
      expect(choices(wrapper)).toEqual(['Score', 'Scorecard'])
      await input(wrapper).trigger('keydown', { key: 'Enter' })
      expect(wrapper.vm.page).toBe(1)
      expect(codes(wrapper)).toEqual(['riskA', 'riskB', 'scoreC'])
      await open(wrapper, 'name')
      await wrapper.findAll('.fp-filter-choice')[0].trigger('click')
      expect(codes(wrapper)).toEqual(['riskA', 'scoreC'])
      await open(wrapper, 'code')
      expect(choices(wrapper)).toEqual(['riskA', 'scoreC'])
      await input(wrapper).setValue('RISK')
      await wrapper.get('.fp-filter-actions button').trigger('click')
      expect(codes(wrapper)).toEqual(['riskA'])
      await open(wrapper, 'name')
      await wrapper.findAll('.fp-filter-actions button')[1].trigger('click')
      expect(codes(wrapper)).toEqual(['riskA', 'riskB'])
      await wrapper.get('.fp-search button').trigger('click')
      expect(wrapper.vm.rows).toHaveLength(103)
      expect(wrapper.findAll('.fp-row').length).toBeLessThan(25)
    } finally { wrapper.unmount() }
  })

  test('折叠子字段按可见列值、类型、分类与全局搜索筛选，仅带回命中节点的路径', async () => {
    const object = { _refType: 'DATA_OBJECT', _ref: { category: 'object', objectId: 91, objectCode: 'report', objectLabel: '报告' } }
    const items = [
      variable(1, '得分', 'report.score', { ...object, pickerColumns: { type: '输出值', version: '预览版' } }),
      variable(2, '备注', 'report.memo', { ...object, varType: 'STRING' }),
      variable(3, '其他得分', 'score'),
    ]
    const wrapper = panel({ items, category: 'object', expectedType: 'NUMBER', query: '得分', columnLabels: { type: '分类' } })
    try {
      await open(wrapper, 'type')
      expect(input(wrapper).attributes('aria-label')).toBe('搜索分类候选值')
      expect(choices(wrapper)).toEqual(['输出值'])
      await wrapper.get('.fp-filter-choice').trigger('click')
      expect(codes(wrapper)).toEqual(['report', 'report.score'])
      expect(wrapper.vm.expanded.size).toBe(0)
      await open(wrapper, 'version')
      expect(choices(wrapper)).toEqual(['预览版'])
      await wrapper.get('.fp-filter-choice').trigger('click')
      expect(wrapper.findAll('.fp-row').at(-1).get('.fp-cell--version').text()).toBe('预览版')
      await wrapper.setProps({ category: 'recent', recentKeys: ['VARIABLE:3'] })
      expect(wrapper.get('.fp-empty').text()).toContain('没有符合筛选条件的内容')
      await wrapper.get('.fp-search button').trigger('click')
      expect(codes(wrapper)).toEqual(['score'])
    } finally { wrapper.unmount() }
  })

  test('菜单隔离输入法、Escape、外部点击与表头调宽，关闭面板清理筛选状态', async () => {
    const wrapper = panel({ items: [variable(1, '金额', 'amount')] })
    try {
      await open(wrapper, 'code')
      await input(wrapper).setValue('no_match')
      await input(wrapper).trigger('keydown', { key: 'Enter', isComposing: true })
      expect(wrapper.find('.fp-filter-menu').exists()).toBe(true)
      await input(wrapper).trigger('keydown', { key: 'Escape' })
      expect(wrapper.find('.fp-filter-menu').exists()).toBe(false)
      expect(document.activeElement).toBe(wrapper.get('[data-column-key="code"] button').element)
      await open(wrapper, 'type')
      document.body.dispatchEvent(new Event('pointerdown', { bubbles: true }))
      await wrapper.vm.$nextTick()
      expect(wrapper.find('.fp-filter-menu').exists()).toBe(false)
      await wrapper.get('[data-column-key="type"] [role="separator"]').trigger('pointerdown')
      expect(wrapper.find('.fp-filter-menu').exists()).toBe(false)
      wrapper.vm.stopMotion()
      await open(wrapper, 'name')
      await input(wrapper).setValue('不匹配')
      await input(wrapper).trigger('keydown', { key: 'Enter' })
      expect(wrapper.vm.rows).toHaveLength(0)
      await open(wrapper, 'name')
      await wrapper.setProps({ visible: false })
      expect(wrapper.find('.fp-filter-menu').exists()).toBe(false)
      await wrapper.setProps({ visible: true })
      expect(codes(wrapper)).toEqual(['amount'])
    } finally { wrapper.unmount() }
  })
})
