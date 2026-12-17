import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, expect, test, vi } from 'vitest'
import PythonPackageVersion from '@/components/model/PythonPackageVersion.vue'
import PythonEnvironmentDependencies from '@/components/model/PythonEnvironmentDependencies.vue'
import PythonEnvironmentList from '@/views/model/PythonEnvironmentList.vue'
import { getPythonPackageVersions, changePythonDependency, getPythonEnvironmentJob, listPythonEnvironments } from '@/api/pythonModel'

vi.mock('@/api/pythonModel', () => ({
  getPythonPackageVersions: vi.fn(), listPythonEnvironments: vi.fn(), getPythonEnvironmentJob: vi.fn(), changePythonDependency: vi.fn(),
  getPythonEnvironment: vi.fn(), getPythonProfiles: vi.fn(), buildPythonEnvironment: vi.fn(),
  createPythonEnvironmentPublication: vi.fn(),
}))
const global = { renderStubDefaultSlot: false }
const environment = { id: 'version1', projectId: null, name: '标准库 CPU', requirements: ['Example_Pkg[extra]>=1'],
  dependencies: ['example-pkg==1.2', 'helper==3', 'tianshu-model==1.0.0'] }

afterEach(() => vi.clearAllMocks())

test('批量新增按原行号一次提交，保留版本约束和注释，跳过空清单并禁止重复提交', async () => {
  const view = shallowMount(PythonEnvironmentDependencies, { global, props: { environment, editable: true } })
  try {
    view.vm.requirements = '# 说明\n  '
    view.vm.submitAdd()
    expect(view.emitted('submit')).toBeUndefined()
    const lines = ['numpy>=2,<3', '', '# 数据处理', 'pandas==2.3.3']
    view.vm.requirements = lines.join('\r\n')
    view.vm.submitAdd()
    await view.setProps({ disabled: true })
    view.vm.submitAdd()
    expect(view.emitted('submit')).toEqual([[{ operation: 'ADD', requirements: lines }]])
  } finally { view.unmount() }
})

test('规范包名合并直接声明和锁定版本，区分间接包及平台 SDK，单包操作互不携带旧版本输入', () => {
  const view = shallowMount(PythonEnvironmentDependencies, { global, props: { environment, editable: true } })
  try {
    const [direct, indirect, sdk] = view.vm.rows
    expect(direct).toMatchObject({ name: 'example-pkg', direct: true, version: '1.2' })
    expect(indirect).toMatchObject({ name: 'helper', direct: false, sdk: false })
    expect(sdk.sdk).toBe(true)
    view.vm.start('UPGRADE', indirect)
    view.vm.version = '4.0'
    view.vm.submit()
    view.vm.start('REINSTALL', direct)
    view.vm.submit()
    view.vm.start('REMOVE', direct)
    view.vm.submit()
    expect(view.emitted('submit').map(([value]) => value)).toEqual([
      { operation: 'UPGRADE', packageName: 'helper', version: '4.0' },
      { operation: 'REINSTALL', packageName: 'example-pkg', version: '' },
      { operation: 'REMOVE', packageName: 'example-pkg', version: '' },
    ])
  } finally { view.unmount() }
})

test('项目筛选下修改全局版本按真实归属轮询，成功跟进新版本，失败保留原清单', async () => {
  listPythonEnvironments.mockResolvedValue({ data: [environment] })
  const view = shallowMount(PythonEnvironmentList, { global, props: { active: true, contextProjectId: '17' } })
  try {
    await flushPromises()
    const change = { operation: 'ADD', requirements: ['pandas'] }
    const pending = { jobId: 'j1', state: 'PENDING', dependencyChange: { ...change, sourceId: environment.id } }
    changePythonDependency.mockResolvedValue({ data: pending })
    await view.vm.openDetail(environment)
    await view.vm.submitDependency(change)
    expect(changePythonDependency).toHaveBeenCalledWith('version1', { ...change, projectId: null })
    getPythonEnvironmentJob.mockResolvedValueOnce({ data: { ...pending, state: 'FAILED', detail: '冲突' } })
    await view.vm.pollJob()
    expect(getPythonEnvironmentJob).toHaveBeenCalledWith('j1', null)
    expect(view.vm.detail.id).toBe('version1')
    await view.vm.submitDependency(change)
    getPythonEnvironmentJob.mockResolvedValueOnce({ data: {
      ...pending, state: 'READY', environment: { ...environment, id: 'version2' },
    } })
    await view.vm.pollJob()
    expect(view.vm.detail.id).toBe('version2')
    expect(listPythonEnvironments).toHaveBeenLastCalledWith('17', true)
  } finally { view.unmount() }
})

test('多行表单可选定或输入版本，生成同一批精确声明，空版本不加约束', () => {
  const view = shallowMount(PythonEnvironmentDependencies, { global, props: { environment, editable: true } })
  try {
    view.vm.mode = 'form'
    view.vm.entries = [{ name: ' numpy ', version: '2.2.6' }, { name: 'packaging', version: '' }]
    view.vm.submitAdd()
    expect(view.emitted('submit')).toEqual([[{ operation: 'ADD', requirements: ['numpy==2.2.6', 'packaging'] }]])
  } finally { view.unmount() }
})

test('版本下拉按包名隔离并复用同一个查询，忽略过期响应，保留受管源顺序', async () => {
  const view = shallowMount(PythonPackageVersion, { global, props: { projectId: 17, name: 'first' } })
  try {
    let finish
    getPythonPackageVersions.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
      .mockResolvedValueOnce({ data: ['3.10', '3.9', '2.0'] })
    const obsolete = vi.fn()
    const earlier = view.vm.suggest('', obsolete)
    await view.setProps({ name: 'next' })
    const display = vi.fn()
    await view.vm.suggest('', display)
    finish({ data: ['9.0'] })
    await earlier
    expect(obsolete).not.toHaveBeenCalled()
    expect(display).toHaveBeenCalledWith([{ value: '3.10' }, { value: '3.9' }, { value: '2.0' }])
    await view.vm.suggest('3.1', display)
    expect(display).toHaveBeenLastCalledWith([{ value: '3.10' }])
    expect(getPythonPackageVersions).toHaveBeenCalledTimes(2)
    expect(getPythonPackageVersions).toHaveBeenLastCalledWith(17, 'next', '')
  } finally { view.unmount() }
})
