import { shallowMount } from '@test-utils'
import DetailVersionSelect from '@/components/common/DetailVersionSelect.vue'
import { getResourceVersions } from '@/api/resourceVersions'
import { getVersionById, listPublishedVersions } from '@/api/definition'

vi.mock('@/api/resourceVersions', () => ({ getResourceVersions: vi.fn() }))
const id = '9007199254740995'
const owner = { resourceType: 'MODEL', resourceId: '7' }

test('同号修订只按快照主键读取，保留大整数，不重复当前草稿', async () => {
  const wrapper = shallowMount(DetailVersionSelect, { props: { ...owner, draftId: '9' } })
  getResourceVersions.mockResolvedValueOnce({ data: {
    history: [
      { id, versionNo: 1, revisionNo: 2, snapshotJson: '{"id":7,"inputFields":[{"varId":9007199254740993}]}' },
      { id: '4', versionNo: 1, revisionNo: 1, snapshotJson: '{"id":7}' },
    ], drafts: [{ id: 9, status: 'EDITING' }],
  } })
  await wrapper.vm.load(true)
  expect(wrapper.vm.options.map(item => item.value)).toEqual(['WORKSPACE', 'VERSION:' + id, 'VERSION:4'])
  await wrapper.vm.choose('VERSION:' + id)
  expect(wrapper.emitted('change')[0][0].snapshot.inputFields[0].varId).toBe('9007199254740993')
  wrapper.unmount()
})

test('跨资源或缺失的快照保留原选择，不应提示放弃编辑', async () => {
  const error = vi.fn(), confirm = vi.fn()
  const wrapper = shallowMount(DetailVersionSelect, { props: { ...owner, dirty: true },
    global: { mocks: { $message: { error }, $confirm: confirm } } })
  getResourceVersions.mockResolvedValueOnce({ data: {
    history: [{ id: '2', snapshotJson: '{"id":8}' }, { id: '3', snapshotJson: null }],
  } })
  await wrapper.vm.load(true)
  await wrapper.vm.choose('VERSION:2')
  await wrapper.vm.choose('VERSION:3')
  expect(error).toHaveBeenCalledTimes(2)
  expect(confirm).not.toHaveBeenCalled()
  expect(wrapper.emitted('change')).toBeUndefined()
  wrapper.unmount()
})

test('规则切换读取确切的生产快照，资源变更后丢弃迟到响应', async () => {
  const wrapper = shallowMount(DetailVersionSelect, { props: { resourceType: 'RULE', resourceId: '7' } })
  listPublishedVersions.mockResolvedValueOnce({ data: [{ id, version: 2 }] })
  let finish
  getVersionById.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  await wrapper.vm.load(true)
  const pending = wrapper.vm.choose('VERSION:' + id)
  expect(getVersionById).toHaveBeenCalledWith('7', id, true)
  await wrapper.setProps({ resourceId: '8' })
  finish({ data: { id, definitionId: '7', modelJson: '{}' } })
  await pending
  expect(wrapper.emitted('change')).toBeUndefined()
  expect(wrapper.vm.options.map(item => item.value)).toEqual(['WORKSPACE'])
  wrapper.unmount()
})
