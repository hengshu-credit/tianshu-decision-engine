import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, expect, test, vi } from 'vitest'
import { reactive } from 'vue'
import { clearCurrentUser, setCurrentUser } from '@/security/permissionState'
import { listPythonEnvironmentModels, listPythonEnvironments, createEnvironmentMigrationDrafts } from '@/api/pythonModel'
import PythonEnvironmentModels from '@/components/model/PythonEnvironmentModels.vue'

vi.mock('@/api/pythonModel', () => ({
  listPythonEnvironmentModels: vi.fn(), listPythonEnvironments: vi.fn(), createEnvironmentMigrationDrafts: vi.fn(),
}))
const source = 'a'.repeat(64), target = 'b'.repeat(64), projectTarget = 'c'.repeat(64)
const first = { modelId: '9007199254740993', modelCode: 'synthetic_one', modelName: '样例一', scope: 'PROJECT', projectId: '7', current: true, version: 3, executionDigest: 'd'.repeat(64) }
const second = { ...first, modelId: '9007199254740995', modelCode: 'synthetic_two', modelName: '样例二', executionDigest: 'e'.repeat(64) }
const historical = { ...first, current: false, version: 2, executionDigest: 'f'.repeat(64) }
const permissions = ['model:view','model:edit','model:replace','model:python-code','account:manage','role:manage']
async function open(rows = [first, second, historical], props = {}) {
  listPythonEnvironmentModels.mockResolvedValue({ data: { records: rows, total: rows.length, current: 1, size: 20 } })
  listPythonEnvironments.mockImplementation(async project => ({ data: [
    { id: source, name: '源环境', projectId: null, state: 'ACTIVE' },
    { id: target, name: '全局目标', projectId: null, state: 'ACTIVE' },
    { id: 'inactive', projectId: null, state: 'BUILT' },
    ...(project ? [{ id: projectTarget, projectId: project, state: 'ACTIVE' }] : []),
  ] }))
  const view = shallowMount(PythonEnvironmentModels, {
    props: { sourceId: source, pageSize: 20, ...props }, global: { renderStubDefaultSlot: false },
  })
  await flushPromises()
  return view
}
afterEach(() => { clearCurrentUser(); vi.resetAllMocks() })

test('迁移只用授权的现行快照并绑定其稳定 ID 与原执行摘要，按回执展示独立结果', async () => {
  setCurrentUser({ permissions })
  const view = await open()
  try {
    expect(view.vm.selectable(historical)).toBe(false)
    view.vm.changeSelection([first, second, historical])
    await flushPromises()
    expect(listPythonEnvironments).toHaveBeenLastCalledWith('7')
    expect(view.vm.availableTargets.map(row => row.id)).toEqual([target,projectTarget])
    view.vm.targetId = projectTarget
    createEnvironmentMigrationDrafts.mockResolvedValue({ data: { items: [
      { modelId: second.modelId, executionDigest: second.executionDigest, status: 'CONFLICT', message: '模型已有编辑草稿' },
      { modelId: first.modelId, executionDigest: first.executionDigest, status: 'CREATED', draftId: '9007199254740999' },
    ] } })
    await view.vm.migrate()
    expect(createEnvironmentMigrationDrafts).toHaveBeenCalledWith(source, { targetEnvironmentVersionId: projectTarget,
      models: [{ modelId: first.modelId, version: 3, executionDigest: first.executionDigest }, { modelId: second.modelId, version: 3, executionDigest: second.executionDigest }] })
    expect(view.vm.results.map(row => [row.modelId, row.status, row.draftId])).toEqual([
      [first.modelId,'CREATED','9007199254740999'], [second.modelId,'CONFLICT',undefined],
    ])
    expect(view.vm.results[1].message).toBe('模型已有编辑草稿')
  } finally { view.unmount() }
})

test('按项目拒绝替换权限的模型不可选，跨项目选择仅能使用全局目标', async () => {
  setCurrentUser({ permissions, projectPermissionOverrides: { 9: { 'model:replace': 'DENY' } } })
  const other = { ...second, projectId: '8' }
  const denied = { ...first, modelId: '98', projectId: '9' }
  const view = await open([first,other,denied])
  try {
    expect(view.vm.selectable(denied)).toBe(false)
    view.vm.changeSelection([first])
    await flushPromises()
    view.vm.targetId = projectTarget
    view.vm.changeSelection([first,other,denied])
    await flushPromises()
    expect(view.vm.targetId).toBe('')
    expect(view.vm.availableTargets.map(row => row.id)).toEqual([target])
    await view.vm.migrate()
    expect(createEnvironmentMigrationDrafts).not.toHaveBeenCalled()
  } finally { view.unmount() }
})

test('返回的执行摘要不匹配及缺失回执不显示已创建草稿', async () => {
  setCurrentUser({ permissions })
  const view = await open()
  try {
    view.vm.changeSelection([first,second]); await flushPromises(); view.vm.targetId = target
    createEnvironmentMigrationDrafts.mockResolvedValue({ data: { items: [{ modelId: first.modelId, executionDigest: historical.executionDigest,
      status: 'CREATED', draftId: '12' }] } })
    await view.vm.migrate()
    expect(view.vm.results.map(row => row.status)).toEqual(['UNKNOWN','UNKNOWN'])
    expect(view.vm.results.every(row => row.draftId == null)).toBe(true)
  } finally { view.unmount() }
})

test('批量请求进行时阻止重复生成，关闭后返回相同环境仍能查看回执', async () => {
  setCurrentUser({ permissions })
  const batch = reactive({ running: false, rows: [], error: '' })
  const props = { getBatch: () => batch }
  const firstView = await open([first], props)
  let resolve
  createEnvironmentMigrationDrafts.mockImplementation(() => new Promise(done => { resolve = done }))
  firstView.vm.changeSelection([first]); await flushPromises(); firstView.vm.targetId = target
  const pending = firstView.vm.migrate()
  await firstView.vm.migrate()
  expect(createEnvironmentMigrationDrafts).toHaveBeenCalledTimes(1)
  firstView.unmount()
  const reopened = await open([first], props)
  try {
    expect(reopened.vm.migrating).toBe(true)
    resolve({ data: { items: [{ modelId: first.modelId, executionDigest: first.executionDigest, status: 'CREATED', draftId: '93' }] } })
    await pending
    expect(reopened.vm.migrating).toBe(false)
    expect(reopened.vm.results[0].draftId).toBe('93')
  } finally { reopened.unmount() }
})

test('每批最多五十个模型，不能悄悄截断选择', async () => {
  setCurrentUser({ permissions })
  const rows = Array.from({ length: 51 }, (_, index) => ({ ...first, modelId: String(index + 1) }))
  const view = await open(rows)
  try {
    view.vm.changeSelection(rows); await flushPromises(); view.vm.targetId = target
    expect(view.vm.canSubmit).toBe(false)
    await view.vm.migrate()
    expect(createEnvironmentMigrationDrafts).not.toHaveBeenCalled()
    view.vm.changeSelection(rows.slice(0,50)); await flushPromises()
    expect(view.vm.canSubmit).toBe(true)
  } finally { view.unmount() }
})
