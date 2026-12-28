import { shallowMount } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { buildPythonEnvironment, createPythonEnvironmentPublication } from '@/api/pythonModel'
import { submitGovernanceRequest } from '@/api/governance'
import TransferPythonSetup from '@/components/transfer/TransferPythonSetup.vue'

vi.mock('@/api/pythonModel', () => ({
  buildPythonEnvironment: vi.fn(), createPythonEnvironmentPublication: vi.fn(), getPythonEnvironmentJob: vi.fn(),
}))
vi.mock('@/api/governance', () => ({ submitGovernanceRequest: vi.fn() }))

const published = { id: 'a'.repeat(64), name: '全局环境', projectId: null, exact: true, extraCount: 0 }
const definition = { name: '评分', projectId: '9007199254740993', pythonVersion: '3.12.8', profile: 'cpu',
  active: true, availableVersion: published.id, availableOwner: null, envDigest: 'b'.repeat(64), baseProfileDigest: 'c'.repeat(64),
  requirements: ['numpy>=1.24'], dependencies: ['numpy==1.26.4', 'helper==2'], runtimeEnabled: true, candidates: [published] }
const built = { ...definition, name: '评分专用', id: 'd'.repeat(64), envDigest: 'e'.repeat(64), dependencies: [...definition.dependencies].reverse() }
let view
function open(source = definition) {
  view = shallowMount(TransferPythonSetup, { props: {
    definition: source, modelValue: { id: '', name: built.name },
    'onUpdate:modelValue': value => view.setProps({ modelValue: value }),
  } })
  return view.vm
}
beforeEach(() => {
  vi.clearAllMocks()
  ElMessageBox.confirm.mockResolvedValue('confirm')
  createPythonEnvironmentPublication.mockResolvedValue({ data: { status: 'EDITING', id: '42', snapshotDigest: 'snapshot' } })
})
afterEach(() => view.unmount())

test('在项目内按新名和完整锁定清单构建，不继承全局推荐归属；核对锁定版本后才可送审', async () => {
  const vm = open()
  buildPythonEnvironment.mockResolvedValueOnce({ data: { state: 'READY', environment: built } })
  await vm.build()
  expect(buildPythonEnvironment).toHaveBeenCalledWith({ name: built.name, projectId: definition.projectId,
    profile: definition.profile, requirements: definition.requirements, pythonVersion: definition.pythonVersion,
    lockedDependencies: definition.dependencies })
  expect(view.props('modelValue')).toMatchObject({ id: built.id, pending: { id: built.id, projectId: definition.projectId } })
  expect(createPythonEnvironmentPublication).not.toHaveBeenCalled()
  await vm.publish()
  expect(createPythonEnvironmentPublication).toHaveBeenCalledWith(built.id, definition.projectId)
  expect(submitGovernanceRequest).toHaveBeenCalledWith('42', expect.any(String), 'snapshot')
  expect(view.props('modelValue').pending.approvalId).toBe('42')
})

test.each([
  { dependencies: undefined }, { dependencies: ['numpy==1.26.4'] }, { dependencies: [...built.dependencies, 'extra==1'] },
  { dependencies: ['numpy==1.26.4', 'helper==3'] }, { pythonVersion: '3.12.7' }, { profile: 'gpu' },
  { projectId: null, envDigest: definition.envDigest }, { baseProfileDigest: '0'.repeat(64), envDigest: definition.envDigest },
  { pythonVersion: '3.12.9', envDigest: definition.envDigest }, { dependencies: ['numpy==1.26.4'], envDigest: definition.envDigest },
])('缺少一致的构建证据时不允许发布：%o', async fields => {
  const vm = open()
  buildPythonEnvironment.mockResolvedValueOnce({ data: { state: 'READY', environment: { ...built, ...fields } } })
  await vm.build()
  expect(view.text()).toContain('当前结果不能用于迁移')
  await vm.publish()
  expect(createPythonEnvironmentPublication).not.toHaveBeenCalled()
  expect(view.props('modelValue').id).toBe('')
})

test('无锁定依赖的旧包不因两个空清单而忽略摘要差异', async () => {
  const vm = open({ ...definition, dependencies: [] })
  buildPythonEnvironment.mockResolvedValueOnce({ data: { state: 'READY', environment: { ...built, dependencies: [] } } })
  await vm.build()
  expect(view.text()).toContain('当前结果不能用于迁移')
  expect(view.props('modelValue').id).toBe('')
})
