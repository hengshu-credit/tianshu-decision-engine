import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, expect, test, vi } from 'vitest'
import { ElMessageBox } from 'element-plus'
import { deleteResource, submitGovernanceRequest } from '@/api/governance'
import PythonDownloadSources from '@/components/model/PythonDownloadSources.vue'
import PythonPackageVersion from '@/components/model/PythonPackageVersion.vue'
import PythonEnvironmentDependencies from '@/components/model/PythonEnvironmentDependencies.vue'
import PythonEnvironmentList from '@/views/model/PythonEnvironmentList.vue'
import {
  getPythonPackageVersions, changePythonDependency, getPythonEnvironmentJob, listPythonEnvironments,
  getPythonDownloadSources, savePythonDownloadSources,
} from '@/api/pythonModel'

vi.mock('@/api/governance', () => ({ deleteResource: vi.fn(), submitGovernanceRequest: vi.fn() }))
vi.mock('@/api/pythonModel', () => ({
  getPythonDownloadSources: vi.fn(), savePythonDownloadSources: vi.fn(),
  getPythonPackageVersions: vi.fn(), listPythonEnvironments: vi.fn(), getPythonEnvironmentJob: vi.fn(), changePythonDependency: vi.fn(),
  getPythonEnvironment: vi.fn(), getPythonProfiles: vi.fn(), buildPythonEnvironment: vi.fn(),
  createPythonEnvironmentPublication: vi.fn(),
}))
const global = { renderStubDefaultSlot: false }
const environment = { id: 'version1', projectId: null, name: '标准库 CPU', requirements: ['Example_Pkg[extra]>=1'],
  dependencies: ['example-pkg==1.2', 'helper==3', 'tianshu-model==1.0.0'] }

afterEach(() => vi.clearAllMocks())

test('删除按治理 ID 确认单个版本，取消不修改，保留同名版本并清除已删除的构建结果', async () => {
  const built = { ...environment, state: 'BUILT', resourceId: '9007199254740993' }
  const other = { ...built, state: 'ACTIVE', id: 'version2', resourceId: '2' }
  listPythonEnvironments.mockResolvedValue({ data: [built, other] })
  const view = shallowMount(PythonEnvironmentList, { global, props: { active: true, contextProjectId: '17' } })
  try {
    await flushPromises()
    const vm = view.vm
    expect(vm.canDelete(built)).toBe(true)
    expect(vm.canDelete(other)).toBe(false)
    expect(vm.canDelete({ ...built, state: 'PENDING' })).toBe(false)
    vm.job = { state: 'READY', environment: built }
    ElMessageBox.confirm.mockRejectedValueOnce('cancel')
    await vm.removeEnvironment(built)
    expect(deleteResource).not.toHaveBeenCalled()
    expect(vm.pageItems).toHaveLength(2)
    deleteResource.mockResolvedValueOnce({ data: { deleted: true } })
    listPythonEnvironments.mockResolvedValue({ data: [other] })
    await vm.removeEnvironment(built)
    expect(deleteResource).toHaveBeenCalledWith('PYTHON_ENVIRONMENT', '9007199254740993')
    expect(vm.job).toBeNull()
    expect(vm.pageItems).toEqual([other])
    expect(submitGovernanceRequest).not.toHaveBeenCalled()
  } finally { view.unmount() }
})

test('退役版本走删除审批，拒绝删除时保留原行并展示原因', async () => {
  const retired = { ...environment, state: 'RETIRED', resourceId: '34' }
  listPythonEnvironments.mockResolvedValue({ data: [retired] })
  const view = shallowMount(PythonEnvironmentList, { global, props: { active: true } })
  try {
    await flushPromises()
    deleteResource.mockRejectedValueOnce(new Error('环境仍被模型版本引用'))
    await view.vm.removeEnvironment(retired)
    expect(view.vm.error).toContain('模型版本引用')
    expect(view.vm.pageItems).toEqual([retired])
    deleteResource.mockResolvedValueOnce({ data: { deleted: false, approvalRequestId: '25' } })
    listPythonEnvironments.mockResolvedValue({ data: [{ ...retired, state: 'PENDING' }] })
    await view.vm.removeEnvironment(retired)
    expect(submitGovernanceRequest).toHaveBeenCalledWith('25', expect.stringContaining('删除'))
    expect(view.vm.pageItems[0].state).toBe('PENDING')
  } finally { view.unmount() }
})

test('编辑器和表单共用依赖行，修改版本、删除和新增后保留注释、空行及环境标记', () => {
  const view = shallowMount(PythonEnvironmentDependencies, { global, props: { environment, editable: true } })
  try {
    const vm = view.vm
    const original = ['# 项目依赖', 'pandas == 2.1.4  # 表格', '', 'numpy>=1.26,<2', 'httpx[socks] ; python_version >= "3.10"']
    vm.requirements = original.join('\r\n')
    vm.mode = 'form'
    expect(vm.formRows.map(row => [row.name, row.version])).toEqual([
      ['pandas', '2.1.4'], ['numpy', '>=1.26,<2'], ['httpx[socks]', ''],
    ])
    expect(vm.requirements).toBe(original.join('\n'))
    vm.formRows[0].version = '2.2.6'
    vm.removeEntry(vm.formRows[1])
    vm.formRows[1].version = '>=0.27,<1'
    vm.entries.push({ ...vm.newEntry(), name: 'packaging', version: '25.0' })
    vm.mode = 'code'
    const updated = ['# 项目依赖', 'pandas==2.2.6  # 表格', '', 'httpx[socks]>=0.27,<1 ; python_version >= "3.10"', 'packaging==25.0']
    expect(vm.requirements).toBe(updated.join('\n'))
    vm.submitAdd()
    vm.mode = 'form'
    vm.submitAdd()
    expect(view.emitted('submit')).toEqual(Array.from({ length: 2 }, () => [{ operation: 'ADD', requirements: updated }]))
  } finally { view.unmount() }
})

test('清空编辑器或删掉最后一行后不再提交旧数据，无法拆分的声明保持原文', () => {
  const view = shallowMount(PythonEnvironmentDependencies, { global, props: { environment, editable: true } })
  try {
    const vm = view.vm
    vm.requirements = 'pandas\n--index-url invalid'
    vm.mode = 'form'
    expect(vm.formRows[1]).toMatchObject({ kind: 'literal', raw: '--index-url invalid' })
    vm.requirements = ''
    expect(vm.formRows).toHaveLength(1)
    vm.formRows[0].name = 'pandas'
    expect(vm.requirements).toBe('pandas')
    vm.removeEntry(vm.formRows[0])
    vm.mode = 'code'
    expect(vm.requirements).toBe('')
    vm.submitAdd()
    expect(view.emitted('submit')).toBeUndefined()
  } finally { view.unmount() }
})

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

test('下载源按环境版本与所属项目保存，切换或恢复默认不能沿用原信任主机', async () => {
  const defaults = { url: '', trustedHost: '', custom: [], presets: [], defaultUrl: 'https://pypi.org/simple' }
  getPythonDownloadSources.mockResolvedValueOnce({ data: defaults })
  savePythonDownloadSources.mockImplementation(async (id, owner, settings) => ({ data: { ...defaults, ...settings } }))
  const view = shallowMount(PythonDownloadSources, { global, props: { environment } })
  try {
    await flushPromises()
    expect(getPythonDownloadSources).toHaveBeenCalledWith(environment.id, null)
    view.vm.add()
    const url = 'https://packages.example.org/simple'
    view.vm.custom[0].name = '镜像'
    view.vm.editUrl(view.vm.custom[0], url)
    view.vm.select(url)
    view.vm.trustedHost = 'packages.example.org'
    await view.vm.save()
    expect(savePythonDownloadSources).toHaveBeenLastCalledWith(environment.id, null, {
      url, trustedHost: 'packages.example.org', custom: [{ name: '镜像', url }],
    })
    view.vm.select('')
    expect(view.vm.trustedHost).toBe('')
    view.vm.remove(0)
    await view.vm.save()
    expect(savePythonDownloadSources).toHaveBeenLastCalledWith(environment.id, null, { url: '', trustedHost: '', custom: [] })
    expect(view.emitted('saved')).toHaveLength(2)
  } finally { view.unmount() }
})

test('版本下拉按包名隔离并复用同一个查询，忽略过期响应，保留受管源顺序', async () => {
  const view = shallowMount(PythonPackageVersion, { global, props: { projectId: 17, name: 'first', sourceId: 'version1' } })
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
    expect(getPythonPackageVersions).toHaveBeenLastCalledWith(17, 'next', '', 'version1')
  } finally { view.unmount() }
})
