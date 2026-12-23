import { shallowMount } from '@test-utils'
import DetailVersionSelect from '@/components/common/DetailVersionSelect.vue'
import { getResourceVersions } from '@/api/resourceVersions'
import { getVersionById, listPublishedVersions } from '@/api/definition'
import { savedDetailVersion } from '@/utils/detailVersionDraft'

vi.mock('@/api/resourceVersions', () => ({ getResourceVersions: vi.fn() }))
const id = '9007199254740995'
const owner = { resourceType: 'MODEL', resourceId: '7' }

test('从版本编辑时拒绝误用工作区或其他版本的草稿，后续保存也不能换申请', () => {
  const selected = { group: 'VERSION', row: { id }, snapshot: { id: 7 } }
  const result = { id: '21', resourceId: 7, sourceVersionId: id, status: 'EDITING', snapshotDigest: 'a' }
  for (const changed of [{ sourceVersionId: null }, { sourceVersionId: '10' }, { resourceId: 8 }, { status: 'PENDING' }]) {
    expect(() => savedDetailVersion(selected, { ...result, ...changed })).toThrow('不匹配')
  }
  const draft = savedDetailVersion(selected, result)
  expect(draft).toMatchObject({ value: 'DRAFT:21', editable: true, row: { snapshotDigest: 'a' } })
  expect(() => savedDetailVersion(draft, { ...result, id: '31' })).toThrow('不匹配')
  expect(savedDetailVersion(draft, { ...result, snapshotDigest: 'b' }).row.snapshotDigest).toBe('b')
})

test('同一资源仅开放本人编辑中的申请，其他申请不获得编辑权限', async () => {
  const wrapper = shallowMount(DetailVersionSelect, { props: owner })
  const draft = { status: 'EDITING', action: 'RESTORE', snapshotDigest: 'abc', applicant: 'me' }
  getResourceVersions.mockResolvedValueOnce({ data: { actor: 'me', drafts: [
    { ...draft, id: 12 }, { ...draft, id: 13, applicant: 'other' }, { ...draft, id: 14, status: 'PENDING' },
  ] } })
  await wrapper.vm.load(true)
  expect(wrapper.vm.options.slice(1).map(item => item.editable)).toEqual([true, false, false])
  wrapper.unmount()
})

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
