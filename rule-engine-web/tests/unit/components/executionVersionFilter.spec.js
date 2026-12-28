import { shallowMount } from '@test-utils'
import ExecutionVersionFilter from '@/components/common/ExecutionVersionFilter.vue'
import * as definitions from '@/api/definition'

afterEach(() => vi.restoreAllMocks())

test('日志筛选按业务版本去重，覆盖修订不冒充新版本', async () => {
  vi.spyOn(definitions, 'listVersions').mockResolvedValue({ data: [
    { id: 13, businessVersion: 1, version: 3 }, { id: 12, businessVersion: 2, version: 2 }, { id: 11, businessVersion: 1, version: 1 },
  ] })
  const view = shallowMount(ExecutionVersionFilter, { props: { modelValue: { ruleId: '7', versionMode: 'LATEST' } } })
  await view.vm.load(true)
  expect(view.vm.versions.map(row => row.version)).toEqual([2, 1])
  expect(view.vm.selected).toBe('LATEST')
  view.vm.selectVersion('1')
  expect(view.emitted('update:modelValue').at(-1)[0]).toEqual({ ruleId: '7', versionMode: 'FIXED', ruleVersion: 1 })
  view.unmount()
})

test('切换规则清除原版本选择，避免同号版本归属串用', () => {
  const view = shallowMount(ExecutionVersionFilter, { props: { modelValue: { ruleId: '7', versionMode: 'FIXED', ruleVersion: 1 } } })
  view.vm.selectRule('8')
  expect(view.emitted('update:modelValue').at(-1)[0]).toEqual({ ruleId: '8', versionMode: 'ALL', ruleVersion: null })
  view.unmount()
})

test('点击规则行、指定另一规则版本和清空时同步编码、名称及修订，保留其余筛选', async () => {
  const filters = { ruleId: 101, ruleCode: 'age_rule', ruleName: '年龄规则', ruleVersion: 3, versionMode: 'FIXED', revisionId: 8, billingCode: 'engine' }
  const other = { id: '9007199254740993', ruleCode: 'amount_rule', ruleName: '金额规则' }
  const view = shallowMount(ExecutionVersionFilter, { props: { modelValue: filters } })
  vi.spyOn(definitions, 'listVersions').mockResolvedValue({ data: [] })
  view.vm.rules = [other]
  const selection = () => view.emitted('update:modelValue').at(-1)[0]
  view.vm.selectRule(other.id)
  expect(selection()).toEqual({ ruleId: other.id, ruleCode: 'amount_rule', ruleName: '金额规则', versionMode: 'ALL',
    ruleVersion: null, revisionId: null, billingCode: 'engine' })
  view.vm.selectRuleVersion({ id: other.id, ruleCode: other.ruleCode }, 'LATEST')
  expect(selection()).toMatchObject({ ruleId: other.id, ruleCode: 'amount_rule', ruleName: '', versionMode: 'LATEST', ruleVersion: null, revisionId: null })
  view.vm.selectRuleVersion(other, '5')
  expect(selection()).toMatchObject({ ruleId: other.id, ruleCode: 'amount_rule', ruleName: '金额规则', versionMode: 'FIXED', ruleVersion: 5 })
  await view.setProps({ modelValue: selection() })
  view.vm.clearSelection()
  expect(selection()).toEqual({ ruleId: null, ruleCode: '', ruleName: '', versionMode: 'ALL', ruleVersion: null, revisionId: null, billingCode: 'engine' })
  expect(filters.ruleId).toBe(101)
  view.unmount()
})

test('版本菜单以关键词匹配名称或编码，旧响应不替换新列表', async () => {
  let finish
  const list = vi.spyOn(definitions, 'listDefinitions')
    .mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({ data: { records: [{ id: 102, ruleCode: 'amount_rule' }] } })
  const view = shallowMount(ExecutionVersionFilter, { props: { modelValue: {} } })
  const pending = view.vm.loadRules('age')
  await view.vm.loadRules('amount')
  finish({ data: { records: [{ id: 101, ruleCode: 'age_rule' }] } })
  await pending
  expect(list).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 50, keyword: 'amount' })
  expect(view.vm.rules).toEqual([{ id: 102, ruleCode: 'amount_rule' }])
  view.unmount()
})
