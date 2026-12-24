import { shallowMount } from '@test-utils'
import SourceVersionFields from '@/components/common/SourceVersionFields.vue'
import ResourceVersionSelect from '@/components/common/ResourceVersionSelect.vue'
import { sourceSelections, validationIds, validationSelections, packValidations } from '@/utils/sourceVersions'

test('多选名单分别跟随业务版本，切回最新版清掉锚点', async () => {
  const wrapper = shallowMount(SourceVersionFields, { props: { type: 'LIST_LIBRARY', ids: [1, 2] } })
  try {
    const choices = wrapper.findAllComponents(ResourceVersionSelect)
    expect(choices).toHaveLength(2)
    choices[1].vm.$emit('change', { versionMode: 'FIXED', versionId: '9007199254740995', version: 1 })
    const rows = wrapper.emitted('update:modelValue')[0][0]
    expect(rows).toEqual([{ refType: 'LIST_LIBRARY', refId: 2, versionMode: 'FIXED', versionId: '9007199254740995', displayVersion: 1, versionSource: 'BUSINESS_VERSION' }])
    expect(sourceSelections(rows, 'LIST_LIBRARY', [1])).toEqual([])
    await wrapper.setProps({ modelValue: rows })
    choices[1].vm.$emit('change', { versionMode: 'LATEST', versionId: null })
    expect(wrapper.emitted('update:modelValue')[1][0]).toEqual([])
  } finally { wrapper.unmount() }
})

test('字段校验保留旧 ID 数组，指定业务版本随字段绑定存取', () => {
  const entry = { refType: 'FIELD_VALIDATION', refId: 5, versionSource: 'BUSINESS_VERSION', versionMode: 'FIXED', versionId: '87' }
  const packed = JSON.stringify(packValidations([4, 5], [entry]))
  expect(validationIds(packed)).toEqual([4, 5])
  expect(validationSelections(packed)).toEqual([entry])
  expect(packValidations([4], [entry])).toEqual([4])
})

test('内置 SFTP 由执行项目选择，不挂接外部数据源版本', () => {
  const wrapper = shallowMount(SourceVersionFields, { props: { type: 'SFTP', ids: ['ENGINE'] } })
  try { expect(wrapper.findComponent(ResourceVersionSelect).exists()).toBe(false) } finally { wrapper.unmount() }
})
