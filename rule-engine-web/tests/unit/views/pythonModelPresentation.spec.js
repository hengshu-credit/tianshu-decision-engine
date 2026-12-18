import { shallowMount, flushPromises } from '@vue/test-utils'
import { afterEach, expect, test, vi } from 'vitest'
import { getPythonEnvironment, getPythonRuntimeStatus, savePythonModelFiles } from '@/api/pythonModel'
import { modelTypeLabel } from '@/views/model/modelType'
import { loadPythonRows, pythonRuntimeLabel } from '@/views/model/pythonRuntime'
import { pythonValidationLabel } from '@/utils/pythonModel'
import PythonConfigDialog from '@/components/model/PythonConfigDialog.vue'

vi.mock('@/api/pythonModel', () => ({
  getPythonEnvironment: vi.fn(), getPythonRuntimeStatus: vi.fn(), savePythonModelFiles: vi.fn(),
}))

const model = { id: '9007199254740993', projectId: 1, modelType: 'ML', modelFormat: 'PYTHON_PACKAGE',
  modelConfig: '{"environmentVersionId":"env-12"}', status: 1, publishedVersion: 3 }

afterEach(() => vi.resetAllMocks())

test('Python 历史分类、同项目共享环境及每个模型独立的实际运行状态', async () => {
  getPythonEnvironment.mockResolvedValueOnce({ data: { name: '风控环境', pythonVersion: '3.12' } })
    .mockRejectedValueOnce(new Error('目录不可用'))
  getPythonRuntimeStatus.mockResolvedValueOnce({ data: { enabled: true, nodes: [{ ready: true }, { ready: false }] } })
    .mockRejectedValueOnce(new Error('不可用'))
  const rows = loadPythonRows([model, { ...model, id: 2 }, { ...model, id: 3, projectId: 9, publishedVersion: null },
    { ...model, id: 4, status: 0 }, { ...model, id: 5, modelFormat: 'ONNX' }], () => true)
  expect(modelTypeLabel('ML', model.modelFormat)).toBe('Python 模型')
  expect(modelTypeLabel('ML', 'ONNX')).toBe('通用模型')
  await flushPromises()
  expect(getPythonEnvironment.mock.calls).toEqual([['env-12', 1], ['env-12', 9]])
  expect(getPythonRuntimeStatus.mock.calls).toEqual([[model.id], [2]])
  expect(rows[model.id].environment.label).toBe('风控环境')
  expect(rows[model.id].environment.title).toContain('3.12')
  expect(rows[model.id].status.label).toBe('部分就绪 1/2')
  expect(rows[2].environment.label).toBe('风控环境')
  expect(rows[2].status.label).toBe('状态获取失败')
  expect(rows[3].environment.label).toContain('env-12')
  expect(rows[3].status.label).toBe('未发布')
  expect(rows[4].status.label).toBe('已停用')
  expect(rows[5]).toBeUndefined()
})

test('不把缺少报告、运行服务关闭或零就绪节点误报为就绪', () => {
  expect(pythonRuntimeLabel(model, { enabled: false }).label).toBe('服务未启用')
  expect(pythonRuntimeLabel(model, { enabled: true, nodes: [] }).label).toBe('暂无节点报告')
  expect(pythonRuntimeLabel(model, { nodes: [{ ready: false }] }).label).toBe('未就绪 0/1')
  expect(pythonRuntimeLabel(model, { nodes: [{ ready: true }] }).label).toBe('已就绪 1/1')
})

test('输入输出按各自契约区分必填与 null，字段名称保留原始大小写和路径字符', () => {
  const config = {
    inputSchema: { required: ['A/b', 'age'], properties: {
      'A/b': { anyOf: [{ type: 'integer' }, { type: 'null' }] }, age: { type: 'integer' },
      alias: { $ref: '#/$defs/code' }, comment: {}, exact: { enum: ['ok'] },
    }, $defs: { code: { type: 'string' } } },
    outputSchema: { properties: { 'A/b': { type: ['string', 'null'] } } },
  }
  expect(pythonValidationLabel(config, 'INPUT', 'A/b')).toBe('必填 · 可传 null')
  expect(pythonValidationLabel(config, 'INPUT', 'age')).toBe('必填 · 不可传 null')
  expect(pythonValidationLabel(config, 'INPUT', 'alias')).toBe('可省略 · 不可传 null')
  expect(pythonValidationLabel(config, 'INPUT', 'comment')).toBe('可省略 · 可传 null')
  expect(pythonValidationLabel(config, 'INPUT', 'exact')).toBe('可省略 · 不可传 null')
  expect(pythonValidationLabel(config, 'OUTPUT', 'A/b')).toBe('可省略 · 可传 null')
  expect(pythonValidationLabel(config, 'OUTPUT', 'a/b')).toBe('查看契约')
})

test('从字段行编辑校验只修改所选字段，保留对象子字段、名称与草稿摘要', async () => {
  const field = { type: 'object', properties: { user_ID: { type: 'integer' } }, required: ['user_ID'] }
  const inputSchema = { type: 'object', properties: { other: { type: 'string' }, hsPayload: { ...field, title: '请求' } }, required: ['other'] }
  const dialog = shallowMount(PythonConfigDialog, { global: { renderStubDefaultSlot: false }, props: {
    mode: 'input', fieldName: 'hsPayload', visible: true, writable: true, draft: { id: 7, snapshotDigest: 'revision' },
    model: { ...model, modelConfig: JSON.stringify({ inputSchema }) },
  } })
  try {
    dialog.vm.setRequired(true)
    dialog.vm.setNullable(true)
    expect(dialog.vm.nullable).toBe(true)
    dialog.vm.setNullable(false)
    expect(dialog.vm.property).toEqual(inputSchema.properties.hsPayload)
    dialog.vm.setNullable(true)
    savePythonModelFiles.mockResolvedValueOnce({ data: { id: 7 } })
    await dialog.vm.save()
    const [id, draft, body] = savePythonModelFiles.mock.calls[0]
    expect([id, draft]).toEqual([model.id, 7])
    expect(JSON.parse(body)).toEqual({ changes: [], expectedSnapshotDigest: 'revision',
      inputSchema: { type: 'object', required: ['other', 'hsPayload'], properties: {
        other: { type: 'string' }, hsPayload: { title: '请求', anyOf: [field, { type: 'null' }] },
      } } })
    expect(dialog.emitted('saved')).toEqual([[{ id: 7 }]])
  } finally { dialog.unmount() }
})
