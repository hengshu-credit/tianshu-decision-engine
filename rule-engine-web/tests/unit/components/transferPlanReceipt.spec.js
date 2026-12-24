import { shallowMount } from '@test-utils'
import request from '@/api/request'
import { hasPermission } from '@/security/permissionState'
import TransferPlanReceipt from '@/components/transfer/TransferPlanReceipt.vue'

vi.mock('@/api/request', () => ({ default: vi.fn() }))
vi.mock('@/security/permissionState', () => ({ hasPermission: vi.fn() }))
const id = '9007199254740993'
const item = { resourceType: 'RULE', resourceCode: 'R', targetId: '9007199254740995', previousVersion: 1, businessVersion: 3, projectId: '71' }
const plan = state => ({ planStatus: 'APPLIED', production: { state, count: 1, items: [item] } })
let wrapper
beforeEach(async () => {
  request.mockReset().mockResolvedValueOnce({ data: plan('PENDING') })
  hasPermission.mockReset().mockReturnValue(true)
  wrapper = shallowMount({ ...TransferPlanReceipt, render: () => null }, { props: { id } })
  await wrapper.vm.$nextTick()
})
afterEach(() => wrapper.unmount())

test('生产操作按验证、切换、回滚顺序逐次确认，空说明或未确认不能发起请求', async () => {
  const vm = wrapper.vm
  expect(request).toHaveBeenCalledWith(expect.objectContaining({ url: '/rule/transfer/plans/' + id, method: 'get', transformResponse: expect.any(Array) }))
  expect(vm.nextAction.path).toBe('verify')
  await vm.confirmProduction()
  vm.openProduction()
  vm.comment = ' '
  await vm.confirmProduction()
  expect(request).toHaveBeenCalledTimes(1)
  for (const [path, state] of [['verify', 'VERIFIED'], ['activate', 'ACTIVE'], ['rollback', 'ROLLED_BACK']]) {
    expect(vm.nextAction.path).toBe(path)
    vm.openProduction()
    vm.comment = ' 核对 ' + path + ' '
    request.mockResolvedValueOnce({ data: plan(state) })
    await vm.confirmProduction()
    expect(request).toHaveBeenLastCalledWith(expect.objectContaining({
      url: '/rule/transfer/plans/' + id + '/' + path, method: 'post', data: { comment: '核对 ' + path },
    }))
    expect(vm.plan.production.state).toBe(state)
    expect(vm.confirming).toBeNull()
  }
  expect(vm.nextAction).toBeFalsy()
  expect(request).toHaveBeenCalledTimes(4)
})

test('授权缺失、执行未完成、无切换意向或查看其他回执时均不能切换', async () => {
  const vm = wrapper.vm
  vm.plan.planStatus = 'STAGED'
  expect(vm.nextAction).toBeFalsy()
  vm.plan = plan('VERIFIED')
  vm.plan.production.count = 0
  expect(vm.nextAction).toBeFalsy()
  vm.plan = plan('ACTIVE')
  hasPermission.mockReturnValue(false)
  expect(vm.nextAction).toBeFalsy()
  expect(hasPermission).toHaveBeenCalledWith({ projectId: '71', allOf: ['transfer:import', 'transfer:overwrite', 'approval:submit', 'approval:approve'] })
  hasPermission.mockReturnValue(true)
  vm.plan = plan('VERIFIED')
  vm.openProduction()
  vm.comment = '切换'
  let finish
  request.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  const pending = vm.confirmProduction()
  await vm.confirmProduction()
  expect(request).toHaveBeenCalledTimes(2)
  request.mockResolvedValueOnce({ data: plan('PENDING') })
  await wrapper.setProps({ id: '9007199254740992' })
  finish({ data: plan('ACTIVE') })
  await pending
  expect(vm.plan.production.state).toBe('PENDING')
})
