import { flushPromises, shallowMount } from '@vue/test-utils'
import { describe, expect, test, vi } from 'vitest'
import * as pythonApi from '@/api/pythonModel'
import PythonModelFiles from '@/components/model/PythonModelFiles.vue'
import { setCurrentUser, clearCurrentUser } from '@/security/permissionState'

vi.mock('@/api/pythonModel', () => ({
  readPythonModelFile: vi.fn(), downloadPythonModelFile: vi.fn(), savePythonModelFiles: vi.fn(), stagePythonModelFile: vi.fn(),
}))
const files = [
  { path: 'risk/score.py', size: 32, sha256: 'old-code' },
  { path: 'weights.model', size: 100000000, sha256: 'old-weights' },
]
const config = { files, fileTreeDigest: 'tree-a', entrypoint: { kind: 'FUNCTION', inputMode: 'PAYLOAD', target: 'risk.score:evaluate' } }

function workspace(extra = {}) {
  return shallowMount(PythonModelFiles, {
    props: { modelId: '42', config, draft: { id: '95', snapshotDigest: 'revision-a' }, version: 2, editable: true, ...extra },
    global: { renderStubDefaultSlot: false, stubs: { 'el-tree': { template: '<div />' } },
      mocks: { $message: { error: vi.fn(), success: vi.fn() }, $confirm: vi.fn() } },
  })
}
test('大体积二进制只显示元信息，读取单个文本绑定正确的草稿和旧文件摘要', async () => {
  pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'old' } })
  const view = workspace()
  try {
    await view.vm.selectFile(files[1].path)
    expect(pythonApi.readPythonModelFile).not.toHaveBeenCalled()
    await view.vm.selectFile(files[0].path)
    expect(pythonApi.readPythonModelFile).toHaveBeenCalledWith('42', '95', 2, 'risk/score.py')
    view.vm.editText('new')
    await view.vm.selectFile(files[1].path)
    await view.vm.selectFile(files[0].path)
    expect(view.vm.buffer).toBe('new')
    pythonApi.savePythonModelFiles.mockResolvedValue({ data: { id: '95', snapshotDigest: 'revision-b' } })
    await view.vm.save()
    expect(pythonApi.savePythonModelFiles).toHaveBeenCalledWith('42', '95', expect.objectContaining({
      expectedSnapshotDigest: 'revision-a', expectedFileTreeDigest: 'tree-a',
      changes: [{ op: 'REPLACE_TEXT', path: 'risk/score.py', text: 'new', expectedOldSha256: 'old-code' }],
    }))
    expect(view.emitted('saved')[0][0]).toMatchObject({ id: '95', snapshotDigest: 'revision-b' })
  } finally { view.unmount(); vi.clearAllMocks() }
})
describe('草稿编辑与历史文件', () => {
  test('源码可查看但项目禁止模型下载时，点击及事件路径均不能读取原文件', async () => {
    setCurrentUser({ permissions: ['model:python-code','role:manage','account:manage','model:view','model:download'],
      projectPermissionOverrides: { 7: { 'model:download': 'DENY' } } })
    const view = workspace({ projectId: '7' })
    try {
      await view.vm.selectFile(files[1].path)
      expect(view.find('[data-action="download-python-file"]').exists()).toBe(false)
      await view.vm.download()
      expect(pythonApi.downloadPythonModelFile).not.toHaveBeenCalled()
      await view.setProps({ projectId: '8' })
      expect(view.vm.canDownload).toBe(true)
      expect(view.find('[data-action="download-python-file"]').exists()).toBe(true)
    } finally { view.unmount(); clearCurrentUser(); vi.clearAllMocks() }
  })
  test('并发失败保留本地缓冲，重试不自动改用新基线', async () => {
    pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'old' } })
    pythonApi.savePythonModelFiles.mockRejectedValue(new Error('草稿内容发生变化'))
    const view = workspace()
    try {
      await view.vm.selectFile(files[0].path)
      view.vm.editText('work in progress')
      await view.setProps({ draft: { id: '95', snapshotDigest: 'revision-b' } })
      await view.vm.save()
      expect(pythonApi.savePythonModelFiles.mock.calls[0][2].expectedSnapshotDigest).toBe('revision-a')
      expect(view.vm.buffer).toBe('work in progress')
      expect(view.emitted('saved')).toBeUndefined()
    } finally { view.unmount(); vi.clearAllMocks() }
  })
  test('读取历史固定版本时不允许暂存任何改动', async () => {
    pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'frozen' } })
    const view = workspace({ draft: null, editable: false, version: 1 })
    try {
      await view.vm.selectFile(files[0].path)
      await flushPromises()
      view.vm.editText('altered')
      await view.vm.save()
      expect(view.vm.buffer).toBe('frozen')
      expect(pythonApi.readPythonModelFile).toHaveBeenCalledWith('42', null, 1, 'risk/score.py')
      expect(pythonApi.savePythonModelFiles).not.toHaveBeenCalled()
    } finally { view.unmount(); vi.clearAllMocks() }
  })
})
