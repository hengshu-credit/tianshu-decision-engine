import { flushPromises, shallowMount } from '@vue/test-utils'
import { afterEach, expect, test, vi } from 'vitest'
import PythonTestInput from '@/components/model/PythonTestInput.vue'
import CodeInput from '@/components/common/CodeInput.vue'
import PythonUploadFields from '@/components/model/PythonUploadFields.vue'
import PythonEnvironmentList from '@/views/model/PythonEnvironmentList.vue'
import { getPythonEnvironment, listPythonEnvironments, inspectPythonPackage } from '@/api/pythonModel'
import { createPythonConfigForm } from '@/utils/pythonModel'

vi.mock('@/api/pythonModel', () => ({
  listPythonEnvironments: vi.fn(), getPythonEnvironment: vi.fn(), inspectPythonPackage: vi.fn(),
  buildPythonEnvironment: vi.fn(), createPythonEnvironmentPublication: vi.fn(), getPythonEnvironmentJob: vi.fn(), getPythonProfiles: vi.fn(),
}))
const global = { renderStubDefaultSlot: false }
afterEach(() => vi.clearAllMocks())

test('结构化测试字段只用代码编辑器接收 JSON，错误草稿不覆盖最近的合法输入', async () => {
  const view = shallowMount(PythonTestInput, { global, props: { schema: {
    properties: { name: { type: 'string' }, data: { type: 'array' }, info: { type: 'object' } },
  }, value: '{"name":"A","data":[],"info":{}}' } })
  try {
    const editors = view.findAllComponents(CodeInput)
    expect(editors.map(editor => editor.props('label'))).toEqual(['data 测试值', 'info 测试值'])
    editors[0].vm.$emit('update:modelValue', '[9007199254740993]')
    editors[1].vm.$emit('update:modelValue', '{')
    expect(view.emitted('invalid').at(-1)[0]).toMatch(/info/)
    expect(view.emitted('update:value')).toHaveLength(1)
    editors[1].vm.$emit('update:modelValue', '{"Raw_Name":false}')
    expect(view.emitted('update:value').at(-1)[0].replaceAll(/\s/g, ''))
      .toBe('{"name":"A","data":[9007199254740993],"info":{"Raw_Name":false}}')
  } finally { view.unmount() }
})

test('表单从原始请求保留未登记字段，显式 null、遗漏及长整数互不混淆', async () => {
  const view = shallowMount(PythonTestInput, { global, props: { schema: { type: 'object',
    properties: { count: { type: ['integer','null'] }, comment: { type: 'string' } } }, value: '{"count":3,"other":9007199254740995}' } })
  try {
    view.vm.choose('count','null')
    expect(view.emitted('update:value').at(-1)[0].replaceAll(/\s/g,'')).toBe('{"count":null,"other":9007199254740995}')
    view.vm.choose('count','omit')
    expect(view.emitted('update:value').at(-1)[0].replaceAll(/\s/g,'')).toBe('{"other":9007199254740995}')
    view.vm.choose('comment','string')
    expect(view.emitted('update:value').at(-1)[0]).toContain('"comment": ""')
    view.vm.choose('count','integer'); view.vm.change('count','2.5')
    expect(view.emitted('invalid').at(-1)[0]).toMatch(/count/)
    view.vm.change('count','9007199254740997')
    expect(view.emitted('update:value').at(-1)[0]).toContain('"count": 9007199254740997')
  } finally { view.unmount() }
})

test('环境选择只接受当前项目或全局，较慢项目响应不能污染当前选择', async () => {
  let first
  listPythonEnvironments.mockImplementationOnce(() => new Promise(resolve => { first = resolve }))
    .mockResolvedValueOnce({ data: [{ id: 'approved', projectId: null }, { id: 'b', projectId: '2' }, { id: 'foreign', projectId: '3' }] })
  const view = shallowMount(PythonUploadFields, { global, props: { projectId: '1', form: { ...createPythonConfigForm(), environmentVersionId: 'old' } } })
  try {
    await view.setProps({ projectId: '2' }); await flushPromises()
    first({ data: [{ id: 'stale', projectId: '1' }] }); await flushPromises()
    expect(view.vm.choices.map(row => row.id)).toEqual(['approved','b'])
    expect(view.emitted('update:form').at(-1)[0].environmentVersionId).toBe('')
    expect(listPythonEnvironments).toHaveBeenLastCalledWith('2')
  } finally { view.unmount() }
})

test('静态识别多个入口仅展示候选，业务用户选定才写入工厂方法', async () => {
  listPythonEnvironments.mockResolvedValue({ data: [] })
  inspectPythonPackage.mockResolvedValue({ data: { candidates: [
    { kind: 'FUNCTION', target: 'risk:f', inputMode: 'PARAMETERS' },
    { kind: 'FACTORY', target: 'risk:Scorer', method: 'evaluate', inputMode: 'PAYLOAD' },
  ] } })
  const view = shallowMount(PythonUploadFields, { global, props: { projectId: '7', sftpPath: 'imports/score.py', form: createPythonConfigForm() } })
  try {
    await view.vm.inspect()
    const body = inspectPythonPackage.mock.calls[0][0]
    expect(body.get('sftpPath')).toBe('imports/score.py')
    expect(body.get('projectId')).toBe('7')
    expect(view.emitted('update:form')).toBeUndefined()
    view.vm.selectCandidate(1)
    expect(view.emitted('update:form')[0][0]).toMatchObject({ kind: 'FACTORY', target: 'risk:Scorer', method: 'evaluate', inputMode: 'PAYLOAD' })
  } finally { view.unmount() }
})

test('环境管理的候选目录与模型绑定目录使用不同查询，查看环境按项目和不透明版本 ID 读取', async () => {
  listPythonEnvironments.mockResolvedValue({ data: [] })
  getPythonEnvironment.mockResolvedValue({ data: { id: 'ffe098' } })
  const view = shallowMount(PythonEnvironmentList, { global, props: { active: true, contextProjectId: '17' } })
  try {
    await flushPromises()
    expect(listPythonEnvironments).toHaveBeenCalledWith('17', true)
    await view.vm.showEnvironment('ffe098', '18')
    expect(getPythonEnvironment).toHaveBeenCalledWith('ffe098', '18')
  } finally { view.unmount() }
})
