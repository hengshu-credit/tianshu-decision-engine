import { h } from 'vue'
import { shallowMount } from '@test-utils'
import TransferImportReview from '@/components/transfer/TransferImportReview.vue'

const row = { member: 'A', key: 'SFTP:12', rowId: 'A|SFTP:12', resourceType: 'SFTP',
  resourceCode: 'FILES', resourceName: '文件服务', credentialFields: ['password', 'privateKey'],
  credentialMissing: ['SFTP 密码或私钥'] }

let wrapper
beforeEach(() => { wrapper = shallowMount({ ...TransferImportReview, render: () => h('div', { ref: 'credentials' }) }) })
afterEach(() => wrapper.unmount())

test('缺少凭据的资源不能被批量发布，配置仅绑定同一成员下的选中行', () => {
  const vm = wrapper.vm
  const second = { ...row, member: 'B', rowId: 'B|SFTP:12' }
  vm.open([row, second])
  vm.setDelivery(row, 'PUBLISH')
  expect(vm.choices[row.rowId].delivery).toBe('DRAFT')
  vm.bindCredentials({ [row.rowId]: 'encrypted-choice' })
  vm.setDelivery(row, 'PUBLISH')
  vm.setDelivery(second, 'SUBMIT')
  expect(vm.choices[second.rowId].delivery).toBe('DRAFT')
  expect(vm.choices[row.rowId].delivery).toBe('PUBLISH')
  vm.bindCredentials({})
  expect(vm.choices[row.rowId].delivery).toBe('DRAFT')
  expect(vm.choices[row.rowId].protectedEnvironment).toBeUndefined()
})

test('选择发布遇到缺口时保持意图且不提交混合草稿，补齐后一次性提交', async () => {
  const vm = wrapper.vm
  const other = { ...row, key: 'DATABASE:9', rowId: 'A|DATABASE:9', resourceType: 'DATABASE',
    resourceCode: 'DB', credentialMissing: [] }
  const open = vi.fn()
  vm.$refs.credentials.open = open
  vm.open([row, other])
  vm.setDelivery(row, 'PUBLISH')
  vm.setDelivery(other, 'PUBLISH')
  expect(vm.deliveryFor(row)).toBe('PUBLISH')
  expect(vm.impact).toMatchObject({ incomplete: 1, publish: 2 })
  vm.submit()
  expect(wrapper.emitted('submit')).toBeUndefined()
  expect(vm.issues[0]).toMatchObject({ rowId: row.rowId, field: 'credentials' })
  expect(open.mock.calls[0][0].map(r => r.rowId)).toEqual([row.rowId])
  vm.bindCredentials({ [row.rowId]: 'sealed' }, { [row.rowId]: ['password'] }, true)
  await vm.$nextTick()
  expect(wrapper.emitted('submit')).toHaveLength(1)
  expect(wrapper.emitted('submit')[0][0]).toMatchObject([
    { key: 'SFTP:12', delivery: 'PUBLISH', protectedEnvironment: 'sealed' },
    { key: 'DATABASE:9', delivery: 'PUBLISH' },
  ])
})

test('修正某一行时保留其他成员的凭据，明确改选草稿才取消发布', () => {
  const vm = wrapper.vm
  const second = { ...row, member: 'B', rowId: 'B|SFTP:12' }
  vm.open([row, second])
  vm.bindCredentials({ [row.rowId]: 'a', [second.rowId]: 'b' })
  vm.credentialEditing = [row]
  vm.bindCredentials({ [row.rowId]: 'corrected' })
  expect(vm.choices[second.rowId].protectedEnvironment).toBe('b')
  vm.bindCredentials({})
  vm.setDelivery(row, 'PUBLISH')
  vm.setDelivery(row, 'DRAFT')
  vm.submit()
  expect(wrapper.emitted('submit')[0][0][0].delivery).toBe('DRAFT')
})

test('只有草稿时无需伪造生产快照，相同草稿复用，换目标后清除凭据', () => {
  const vm = wrapper.vm
  const draft = { ...row, draftOnlyTarget: true, reusedDraft: true, targetId: '15' }
  vm.open([draft])
  expect(vm.comparison(draft)).toBe('复用草稿')
  expect(vm.actions(draft).map(item => item[0])).toEqual(['NEW_VERSION', 'CREATE'])
  vm.submit()
  expect(wrapper.emitted('submit')[0][0][0]).toMatchObject({ targetId: '15', delivery: 'DRAFT', expectedTargetSnapshot: null })
  vm.bindCredentials({ [row.rowId]: 'encrypted-choice' })
  vm.changeAction(draft, 'CREATE')
  expect(vm.choices[row.rowId].protectedEnvironment).toBeUndefined()
  expect(vm.choices[row.rowId].targetId).toBeNull()
})
