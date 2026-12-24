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
    global: { renderStubDefaultSlot: false, stubs: { 'el-tree': { template: '<div />' },
      'el-descriptions': { template: '<div><slot /></div>' }, 'el-descriptions-item': { template: '<div><slot /></div>' } },
      mocks: { $router: { resolve: vi.fn(() => ({ href: '#/model/42?pythonFile=risk/score.py' })) },
        $message: { error: vi.fn(), success: vi.fn() }, $confirm: vi.fn() } },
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
  test('小型未知扩展名按需尝试 UTF-8 预览，超限文件即使主动触发也不读取', async () => {
    const custom = { path: 'rules.custom', size: 17, sha256: 'custom' }
    const large = { path: 'large.custom', size: 512 * 1024 + 1, sha256: 'large' }
    const view = workspace({ config: { ...config, files: [custom, large] } })
    try {
      pythonApi.readPythonModelFile.mockResolvedValue({ data: { ...custom, text: 'threshold = 12' } })
      await view.vm.selectFile(large.path, null, true)
      await view.vm.selectFile(custom.path)
      expect(pythonApi.readPythonModelFile).not.toHaveBeenCalled()
      await view.get('[aria-label="按文本预览"]').trigger('click')
      await flushPromises()
      expect(view.vm.buffer).toBe('threshold = 12')
      expect(view.vm.language).toBe('plaintext')
      expect(pythonApi.readPythonModelFile).toHaveBeenCalledTimes(1)
    } finally { view.unmount(); vi.clearAllMocks() }
  })
  test('新页面按草稿或固定修订定位已保存文件，地址不含本地代码', async () => {
    const view = workspace()
    const open = vi.spyOn(window, 'open').mockImplementation(() => null)
    try {
      pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'old' } })
      await view.vm.selectFile(files[0].path)
      view.vm.editText('private edit')
      view.vm.openFilePage()
      expect(view.vm.$router.resolve).toHaveBeenCalledWith({
        name: 'ModelDetail', params: { id: '42' }, query: { pythonSource: 'DRAFT:95', pythonFile: files[0].path },
      })
      expect(open).toHaveBeenCalledWith('#/model/42?pythonFile=risk/score.py', '_blank', 'noopener,noreferrer')
      expect(view.vm.buffer).toBe('private edit')
      await view.setProps({ draft: null, version: 3, editable: false, editorKey: 'VERSION:11' })
      expect(view.vm.pageSource).toBe('VERSION:11')
      expect(view.vm.canWrite).toBe(false)
    } finally { open.mockRestore(); view.unmount(); vi.clearAllMocks() }
  })
  test('快速切回同一文件复用本页正在进行的读取，两页各自加载并保留不同修改', async () => {
    let finishRead
    const payload = { data: { path: files[0].path, sha256: 'old-code', text: 'old' } }
    pythonApi.readPythonModelFile.mockReturnValueOnce(new Promise(resolve => { finishRead = resolve })).mockResolvedValue(payload)
    const a = workspace(), b = workspace()
    try {
      const first = a.vm.selectFile(files[0].path)
      await a.vm.selectFile(files[1].path)
      const last = a.vm.selectFile(files[0].path)
      await b.vm.selectFile(files[0].path)
      b.vm.editText('second')
      finishRead(payload)
      await Promise.all([first, last])
      expect(pythonApi.readPythonModelFile).toHaveBeenCalledTimes(2)
      expect(a.vm.buffer).toBe('old')
      a.vm.editText('first')
      expect(a.vm.buffer).toBe('first')
      expect(b.vm.buffer).toBe('second')
    } finally { a.unmount(); b.unmount(); vi.clearAllMocks() }
  })
  test('其他页面修改同一文件时拒绝覆盖，仍保留本页缓冲', async () => {
    const readLatest = vi.fn().mockResolvedValue({ draft: { id: '95', snapshotDigest: 'new' },
      config: { fileTreeDigest: 'tree-b', files: [{ ...files[0], sha256: 'other' }] } })
    const view = workspace({ readLatest })
    try {
      pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'old' } })
      await view.vm.selectFile(files[0].path)
      view.vm.editText('mine')
      view.vm.externalChange = true
      expect(await view.vm.save()).toBe(false)
      expect(readLatest).toHaveBeenCalledWith('95')
      expect(pythonApi.savePythonModelFiles).not.toHaveBeenCalled()
      expect(view.vm.buffer).toBe('mine')
      expect(view.vm.error).toContain('risk/score.py')
    } finally { view.unmount(); vi.clearAllMocks() }
  })
  test('不同文件的并发修改必须由用户确认后按最新摘要保存', async () => {
    const readLatest = vi.fn().mockResolvedValue({ draft: { id: '95', snapshotDigest: 'new' },
      config: { fileTreeDigest: 'tree-b', files: [files[0], { ...files[1], sha256: 'changed' }] } })
    const view = workspace({ readLatest })
    try {
      pythonApi.readPythonModelFile.mockResolvedValue({ data: { path: files[0].path, sha256: 'old-code', text: 'old' } })
      await view.vm.selectFile(files[0].path)
      view.vm.editText('mine')
      view.vm.externalChange = true
      view.vm.$confirm.mockRejectedValueOnce('cancel').mockResolvedValueOnce('confirm')
      expect(await view.vm.save()).toBe(false)
      expect(view.vm.buffer).toBe('mine')
      expect(pythonApi.savePythonModelFiles).not.toHaveBeenCalled()
      pythonApi.savePythonModelFiles.mockResolvedValue({ data: { id: '95', snapshotDigest: 'merged' } })
      expect(await view.vm.save()).toBe(true)
      expect(pythonApi.savePythonModelFiles).toHaveBeenCalledWith('42', '95', expect.objectContaining({
        expectedSnapshotDigest: 'new', expectedFileTreeDigest: 'tree-b',
        changes: [{ op: 'REPLACE_TEXT', path: 'risk/score.py', text: 'mine', expectedOldSha256: 'old-code' }],
      }))
    } finally { view.unmount(); vi.clearAllMocks() }
  })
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
