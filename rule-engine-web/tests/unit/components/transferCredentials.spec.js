import { shallowMount } from '@test-utils'
import TransferImportReview from '@/components/transfer/TransferImportReview.vue'

const row = { member: 'A', key: 'SFTP:12', rowId: 'A|SFTP:12', resourceType: 'SFTP',
  resourceCode: 'FILES', resourceName: '文件服务', credentialFields: ['password', 'privateKey'],
  credentialMissing: ['SFTP 密码或私钥'] }

let wrapper
beforeEach(() => { wrapper = shallowMount({ ...TransferImportReview, render: () => null }) })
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
