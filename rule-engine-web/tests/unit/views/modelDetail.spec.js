// tests/unit/views/modelDetail.spec.js
import { mount } from '@test-utils'
import { nextTick } from 'vue'
import { flushPromises } from '@vue/test-utils'

// 使用真实 Element Plus（setup.js 的 element-ui mock 没有挂载到 Vue.prototype）
// Mock API 模块（覆盖 setup.js 的基础 vi.fn()，测试文件负责配置返回值）
vi.mock('@/api/model', () => ({
  getModel: vi.fn(),
  updateModelInputField: vi.fn(),
  updateModelOutputField: vi.fn(),
  executeModel: vi.fn(),
  getModelVersionTestContext: vi.fn(),
  getModelDraftTestContext: vi.fn(),
  executeModelDraft: vi.fn(),
  saveModelDraftTestParams: vi.fn(),
  getTestParams: vi.fn(),
  saveTestParams: vi.fn(),
  listAllModelsByProject: vi.fn(),
  listVersions: vi.fn(),
  compareVersions: vi.fn(),
  rollbackVersion: vi.fn(),
  analyzeModelImpact: vi.fn(),
  publishModel: vi.fn(),
  unpublishModel: vi.fn(),
  deleteModel: vi.fn(),
  replaceModel: vi.fn()
}))

vi.mock('@/api/variable', () => ({
  listVariablesByProject: vi.fn(),
  listVariables: vi.fn(),
  getVariableOptions: vi.fn()
}))

vi.mock('@/api/dataObject', () => ({
  getVariableTree: vi.fn(),
  getDataObjectFieldOptions: vi.fn()
}))

vi.mock('@/api/function', () => ({
  listAllFunctionsByProject: vi.fn()
}))

vi.mock('@/api/fieldPickerVersion', () => ({ getFieldVersion: vi.fn(), listFieldVersions: vi.fn(), getFieldVersionFields: vi.fn() }))

import { getFieldVersion } from '@/api/fieldPickerVersion'
import * as modelApi from '@/api/model'
import * as variableApi from '@/api/variable'
import * as dataObjectApi from '@/api/dataObject'
import * as functionApi from '@/api/function'
import * as definitionApi from '@/api/definition'
import * as governanceApi from '@/api/governance'
import * as versionApi from '@/api/resourceVersions'
import ModelDetail from '@/views/model/ModelDetail.vue'

test('从审批返回模型详情刷新生效配置，但保留尚未保存的字段编辑', () => {
  const ctx = { detailActivated: true, loading: false, testVisible: false, model: { inputFields: [], outputFields: [] }, load: vi.fn() }
  ModelDetail.activated?.call(ctx)
  expect(ctx.load).toHaveBeenCalledOnce()
  ctx.model.inputFields = [{ _editing: true }]
  ModelDetail.activated?.call(ctx)
  expect(ctx.load).toHaveBeenCalledOnce()
})

afterEach(() => { vi.clearAllMocks() })

// ─── Mock 数据 ───────────────────────────────────────────
function mockModel(id = 1) {
  return {
    id,
    modelName: '风险评分模型',
    modelCode: 'risk_score_model',
    modelType: 'XGBOOST',
    modelFormat: 'PMML',
    scope: 'PROJECT',
    projectId: 1,
    projectName: '项目A',
    description: '用于评估客户风险的评分模型',
    modelFileName: 'risk_score.pmml',
    modelFileSize: 102400,
    currentVersion: 1,
    publishedVersion: 1,
    preloadOnStartup: 1,
    executionTimeoutMs: 90000,
    inputFields: [
      { id: 1, fieldName: 'age', fieldLabel: '年龄', fieldType: 'INTEGER', varId: 10, scriptName: 'age' },
      { id: 2, fieldName: 'income', fieldLabel: '收入', fieldType: 'DOUBLE', varId: null, scriptName: '' }
    ],
    outputFields: [
      { id: 100, fieldName: 'score', fieldLabel: '评分', fieldType: 'DOUBLE', varId: 20, scriptName: 'score', transformOperand: null },
      { id: 101, fieldName: 'level', fieldLabel: '等级', fieldType: 'STRING', varId: null, scriptName: '', transformOperand: null }
    ]
  }
}

function mockVars() {
  return [
    { id: 10, varCode: 'age', varLabel: '年龄', varType: 'STRING', varSource: 'INPUT', scriptName: 'age' },
    { id: 20, varCode: 'score', varLabel: '评分', varType: 'NUMBER', varSource: 'OUTPUT', scriptName: 'score' },
    { id: 30, varCode: 'balance', varLabel: '余额', varType: 'NUMBER', varSource: 'INPUT', scriptName: 'balance' }
  ]
}

function mockConsts() {
  return [
    { id: 100, varCode: 'MAX_AGE', varLabel: '最大年龄', varType: 'NUMBER', varSource: 'CONSTANT', scriptName: 'MAX_AGE' }
  ]
}

function mockObjectTree() {
  return [
    {
      object: { objectCode: 'TaxRequest', objectLabel: '税务请求', scriptName: 'TaxRequest' },
      variables: [
        { id: 200, varCode: 'amount', varLabel: '金额', varType: 'NUMBER', varSource: 'OBJECT', scriptName: 'amount' }
      ]
    }
  ]
}

function mockTestContext(model = mockModel(), schema) {
  return {
    modelId: model.id, version: model.currentVersion, currentVersion: model.currentVersion,
    modelDigest: `file-${model.currentVersion}`,
    configurationDigest: `configuration-${model.currentVersion}`,
    model,
    schema: schema || {
      inputs: model.inputFields.map(field => ({ ...field, scriptName: field.fieldName, valueType: field.fieldType })),
      outputs: [], sampleParams: {}, diagnostics: []
    }
  }
}

// ─── 测试用例 ─────────────────────────────────────────────


async function mountAndWait(modelData = mockModel(), query = {}) {
  modelApi.getModel.mockResolvedValue({ data: modelData })
  modelApi.getModelVersionTestContext.mockReset().mockResolvedValue({ data: mockTestContext(modelData) })
  modelApi.listVersions.mockResolvedValue({ data: [{ version: modelData.currentVersion }] })
  variableApi.listVariablesByProject.mockResolvedValue({ data: mockVars() })
  variableApi.listVariables.mockResolvedValue({ data: { records: mockConsts() } })
  dataObjectApi.getVariableTree.mockResolvedValue(mockObjectTree())
  modelApi.listAllModelsByProject.mockResolvedValue({ data: [] })
  functionApi.listAllFunctionsByProject.mockResolvedValue({ data: [] })

  const wrapper = mount(ModelDetail, {
    props: { id: '1' },
    mocks: {
      $route: { params: { id: 1 }, query },
      $router: { push: vi.fn(), replace: vi.fn() },
      $message: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
      $confirm: vi.fn().mockResolvedValue(true)
    },
    stubs: {
      'el-descriptions': true, 'el-descriptions-item': true,
      'el-button': true, 'el-button-group': true,
      'el-select': true, 'el-option': true,
      'el-input': true, 'el-input-number': true,
      'el-form': true, 'el-form-item': true,
      'el-tag': true, 'el-tooltip': true,
      'el-divider': true, 'el-alert': true,
      'el-table': true, 'el-table-column': true,
      'el-tabs': true, 'el-tab-pane': true, 'el-tree': true,
      'el-dialog': true, 'el-card': true,
      'el-date-picker': true, 'el-loading': true,
      'monaco-editor': true
    }
  })

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

describe('ModelDetail — 当前工作区送审', () => {
  let wrapper
  const draft = { id: '73', action: 'CREATE', resourceId: 1, status: 'EDITING', snapshotDigest: 'shown' }

  beforeEach(async () => {
    const saved = { ...draft, draftSnapshotJson: JSON.stringify(mockModel()) }
    vi.spyOn(governanceApi, 'getWorkspaceDraft').mockResolvedValue({ data: saved })
    vi.spyOn(governanceApi, 'submitGovernanceRequest').mockResolvedValue({ data: {} })
    modelApi.publishModel.mockResolvedValue({ data: saved })
    wrapper = await mountAndWait()
  })
  afterEach(() => { wrapper.unmount(); vi.restoreAllMocks() })

  test('未保存的字段保留在页面，不提交旧快照，取消修改后可正常送审', async () => {
    const vm = wrapper.vm
    const field = vm.model.outputFields[0]
    vm.editOutputField(field)
    field.recordResult = true
    await vm.publishModelDraft()
    expect(vm.$message.warning).toHaveBeenCalledWith('请先保存当前版本的修改再发布')
    expect(modelApi.publishModel).not.toHaveBeenCalled()
    expect(governanceApi.submitGovernanceRequest).not.toHaveBeenCalled()
    expect(vm.model.outputFields[0].recordResult).toBe(true)
    expect(vm.configurationHasUnsavedChanges).toBe(true)
    vm.cancelEditOutput(field)
    await vm.publishModelDraft()
    expect(modelApi.publishModel).toHaveBeenCalledWith(1, '提交模型发布审批', { id: '73', action: 'CREATE', snapshotDigest: 'shown' })
    expect(governanceApi.submitGovernanceRequest).toHaveBeenCalledWith('73', '提交模型发布审批', 'shown', undefined)
  })

  test('读取发布申请期间本页内容变化时不得继续提交', async () => {
    const vm = wrapper.vm
    const pending = vm.publishModelDraft()
    vm.model.outputFields[0].recordResult = true
    await pending
    expect(modelApi.publishModel).toHaveBeenCalledTimes(1)
    expect(governanceApi.submitGovernanceRequest).not.toHaveBeenCalled()
    expect(vm.model.outputFields[0].recordResult).toBe(true)
    expect(vm.configurationHasUnsavedChanges).toBe(true)
  })

  test('外数接口版本读取时阻止发布，结束并取消字段编辑后不留下未保存标记', async () => {
    const vm = wrapper.vm
    const field = vm.model.inputFields[0]
    vm.editInputField(field)
    field._apiVersionLoading = true
    await vm.publishModelDraft()
    expect(modelApi.publishModel).not.toHaveBeenCalled()
    expect(vm.configurationHasUnsavedChanges).toBe(false)
    field._apiVersionLoading = false
    vm.cancelEditInput(field)
    expect(vm.configurationHasUnsavedChanges).toBe(false)
    expect(governanceApi.submitGovernanceRequest).not.toHaveBeenCalled()
  })
})

describe('ModelDetail — 指定版本测试', () => {
  let wrapper
  const context = version => ({
    modelId: 1,
    version,
    currentVersion: 2,
    modelDigest: `file-${version}`,
    configurationDigest: `configuration-${version}`,
    model: { ...mockModel(), currentVersion: version },
    schema: {
      inputs: [{ refId: String(100 + version), refType: 'VARIABLE', scriptName: `inputV${version}`, label: `版本${version}输入`, valueType: 'INTEGER' }],
      outputs: [],
      sampleParams: { [`inputV${version}`]: version * 10 },
      sampleParamsJson: JSON.stringify({ [`inputV${version}`]: version * 10 }),
      diagnostics: []
    }
  })

  beforeEach(async () => {
    wrapper = await mountAndWait({ ...mockModel(), currentVersion: 2 })
    modelApi.listVersions.mockResolvedValue({ data: [{ version: 2 }, { version: 1 }] })
    modelApi.getModelVersionTestContext.mockImplementation((id, version) => Promise.resolve({ data: context(version) }))
    definitionApi.getRuleTestSchema.mockResolvedValue({ data: { inputs: [], sampleParams: {} } })
    modelApi.getTestParams.mockResolvedValue({ data: null })
  })
  afterEach(() => wrapper?.unmount())

  test('模型详情仍在加载时不能打开测试或发出无版本请求，完成后可正常测试', async () => {
    let complete
    modelApi.getModel.mockReturnValueOnce(new Promise(resolve => { complete = resolve }))
    const loading = wrapper.vm.load()
    await nextTick()
    expect(wrapper.vm.loading).toBe(true)
    expect(wrapper.get('[data-testid="model-open-test"]').attributes('disabled')).toBe('true')
    await wrapper.vm.openTestDialog()
    expect(modelApi.getModelVersionTestContext).not.toHaveBeenCalled()
    expect(wrapper.vm.testVisible).toBe(false)
    complete({ data: { ...mockModel(), currentVersion: 2 } })
    await loading
    await nextTick()
    expect(wrapper.get('[data-testid="model-open-test"]').attributes('disabled')).toBe('false')
    await wrapper.vm.openTestDialog()
    expect(modelApi.getModelVersionTestContext).toHaveBeenCalledWith(1, 2)
    expect(wrapper.vm.testReady).toBe(true)
  })

  test('指定旧版本后字段与样例只来自该版本完整快照', async () => {
    modelApi.getModel.mockClear()
    await wrapper.vm.openTestDialog(1)

    expect(modelApi.getModelVersionTestContext).toHaveBeenCalledWith(1, 1)
    expect(wrapper.vm.testReady).toBe(true)
    expect(wrapper.vm.testFields.map(field => field.fieldName)).toEqual(['inputV1'])
    expect(JSON.parse(wrapper.vm.testJsonStr)).toEqual({ inputV1: 10 })
    expect(modelApi.getModel).not.toHaveBeenCalled()
    expect(definitionApi.getRuleTestSchema).not.toHaveBeenCalled()
  })

  test('旧版本快照缺失时明确阻断，不能退回当前模型字段继续执行', async () => {
    modelApi.getModelVersionTestContext.mockRejectedValue(new Error('该历史版本缺少完整执行快照，不能执行'))
    await wrapper.vm.openTestDialog(1)

    expect(wrapper.vm.testReady).toBe(false)
    expect(wrapper.vm.testLoadStatus).toBe('ERROR')
    expect(wrapper.vm.testLoadError).toContain('完整执行快照')
    expect(modelApi.executeModel).not.toHaveBeenCalled()
  })

  test('现行版本标注及保存资格以context读取结果为准，不依赖详情页旧缓存', async () => {
    modelApi.getModelVersionTestContext.mockImplementation((id, version) => Promise.resolve({ data: { ...context(version), currentVersion: 3 } }))
    await wrapper.vm.openTestDialog(2)
    expect(wrapper.vm.model.currentVersion).toBe(2)
    expect(wrapper.vm.isHistoricalModelTest).toBe(true)
    await wrapper.vm.openTestDialog(3)
    expect(wrapper.vm.isHistoricalModelTest).toBe(false)
  })

  test('版本归因外壳正确但模型元信息归属错误也必须拒绝', async () => {
    const invalid = context(1)
    invalid.model.id = 2
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: invalid })
    await wrapper.vm.openTestDialog(1)
    expect(wrapper.vm.testReady).toBe(false)
    expect(wrapper.vm.testLoadError).toContain('选定版本不一致')
  })

  test('模型版本的大ID元字段与精确业务样例不互相转型，表单测试保留原始数值', async () => {
    const selected = context(1)
    selected.schema = {
      inputs: [{ refId: '9007199254740993', refType: 'VARIABLE', scriptName: 'customerId', label: '客户编号', valueType: 'INTEGER' }],
      outputs: [], sampleParams: { customerId: 9007199254740992 },
      sampleParamsJson: '{"customerId":9007199254740993,"rate":0.1234567890123456789,"__proto__":{"keep":true}}'
    }
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: selected })
    modelApi.executeModel.mockResolvedValue({ data: {
      success: true, outputs: {}, version: 1, modelDigest: 'file-1', configurationDigest: 'configuration-1'
    } })
    await wrapper.vm.openTestDialog(1)
    expect(wrapper.vm.testFields[0].varId).toBe('9007199254740993')
    expect(wrapper.vm.testJsonStr).toContain('9007199254740993')
    await wrapper.vm.doTest()
    const sent = modelApi.executeModel.mock.calls.at(-1)[1]
    expect(typeof sent).toBe('string')
    expect(sent).toContain('"customerId":9007199254740993')
    expect(sent).toContain('"rate":0.1234567890123456789')
    expect(sent).toContain('"__proto__":{"keep":true}')
  })

  test('实际执行请求携带已载入的版本，不随页面当前版本变化', async () => {
    await wrapper.vm.openTestDialog(1)
    wrapper.vm.testMode = 'json'
    wrapper.vm.testJsonStr = '{"inputV1":25}'
    modelApi.executeModel.mockResolvedValue({ data: {
      success: true, outputs: { score: 5 }, version: 1,
      modelDigest: 'file-1', configurationDigest: 'configuration-1'
    } })

    await wrapper.vm.doTest()

    expect(modelApi.executeModel).toHaveBeenCalledWith(1, '{"inputV1":25}', 95000, 1)
  })

  test('返回归因与选定版本不符时不能展示成功结果', async () => {
    await wrapper.vm.openTestDialog(1)
    modelApi.executeModel.mockResolvedValue({ data: {
      success: true, outputs: { score: 99 }, version: 2,
      modelDigest: 'file-2', configurationDigest: 'configuration-2'
    } })
    await wrapper.vm.doTest()
    expect(wrapper.vm.testResult.success).toBe(false)
    expect(wrapper.vm.testResult.error).toContain('选定模型版本不一致')
    expect(wrapper.vm.testResult.outputs).toBeUndefined()
  })

  test('查看旧版本不能把样例保存进当前配置', async () => {
    await wrapper.vm.openTestDialog(1)
    await wrapper.vm.handleSaveParams()
    expect(modelApi.saveTestParams).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.error).toHaveBeenCalledWith('历史版本的测试参数不能覆盖当前模型配置')
  })
})

describe('ModelDetail — 发布前草稿测试', () => {
  let wrapper
  const draftId = '9007199254740993'
  const draft = { id: draftId, resourceId: 1, action: 'CREATE', status: 'EDITING', applicant: 'tester' }
  const identity = { modelId: '1', draftId, executionSource: 'DRAFT', modelDigest: 'new-file', configurationDigest: 'draft-config', snapshotDigest: 'draft-snapshot' }
  const context = { ...identity, model: { ...mockModel(), currentVersion: undefined },
    schema: { inputs: [{ scriptName: 'draftInput', label: '草稿输入', valueType: 'INTEGER' }], outputs: [], sampleParamsJson: '{"draftInput":19}' } }
  beforeEach(() => {
    vi.spyOn(governanceApi, 'getWorkspaceDraft').mockResolvedValue({ data: draft })
    vi.spyOn(versionApi, 'getResourceVersions').mockResolvedValue({ data: { drafts: [draft], actor: 'tester' } })
    modelApi.getModelDraftTestContext.mockResolvedValue({ data: context })
    modelApi.executeModelDraft.mockResolvedValue({ data: { ...identity, success: true, outputs: { score: 45 } } })
  })
  afterEach(() => { wrapper?.unmount(); vi.restoreAllMocks() })

  test.each([{}, { testDraft: draftId }])('未发布上传从详情按钮或上传跳转载入同一草稿 %o', async query => {
    wrapper = await mountAndWait({ ...mockModel(), currentVersion: 0, publishedVersion: null }, query)
    if (!query.testDraft) await wrapper.get('[data-testid="model-open-test"]').trigger('click')
    await flushPromises()
    expect(wrapper.vm.testDraftIds).toEqual([draftId])
    expect(wrapper.vm.testReady).toBe(true)
    expect(wrapper.vm.testParams).toEqual({ draftInput: 19 })
    expect(wrapper.vm.isHistoricalModelTest).toBe(false)
    await wrapper.vm.doTest()
    expect(modelApi.executeModelDraft).toHaveBeenCalledWith(1, draftId, 'draft-config', '{"draftInput":19}', 95000)
    expect(wrapper.vm.testResult.output).toEqual({ score: 45 })
    expect(modelApi.getModelVersionTestContext).not.toHaveBeenCalled()
    expect(modelApi.executeModel).not.toHaveBeenCalled()
  })

  test('可从现行版本选择本人并行草稿，不列出其他申请人或待审批申请', async () => {
    governanceApi.getWorkspaceDraft.mockResolvedValue({ data: null })
    versionApi.getResourceVersions.mockResolvedValue({ data: { actor: 'tester', drafts: [
      { ...draft, action: 'RESTORE' }, { ...draft, id: '3', applicant: 'another' }, { ...draft, id: '4', status: 'PENDING' }
    ] } })
    wrapper = await mountAndWait()
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testVersion).toBe(1)
    expect(wrapper.vm.testDraftIds).toEqual([draftId])
    await wrapper.vm.openTestDialog('d:' + draftId)
    expect(modelApi.getModelDraftTestContext).toHaveBeenCalledWith(1, draftId)
    expect(wrapper.vm.testVersionContext).toEqual(context)
  })

  test('其他草稿的快照和执行结果都不能作为所选草稿的成功凭据', async () => {
    wrapper = await mountAndWait()
    modelApi.getModelDraftTestContext.mockResolvedValueOnce({ data: { ...context, draftId: '9007199254740992' } })
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testReady).toBe(false)
    expect(modelApi.getModelVersionTestContext).not.toHaveBeenCalled()
    await wrapper.vm.openTestDialog()
    modelApi.executeModelDraft.mockResolvedValueOnce({ data: { ...identity, snapshotDigest: 'changed', success: true, outputs: { score: 99 } } })
    await wrapper.vm.doTest()
    expect(wrapper.vm.testResult.success).toBe(false)
    expect(wrapper.vm.testResult.output).toBeUndefined()
  })

  test('仅保存到已载入的草稿，保存成功后更新摘要再执行', async () => {
    wrapper = await mountAndWait()
    await wrapper.vm.openTestDialog()
    wrapper.vm.testParams.draftInput = '37'
    modelApi.saveModelDraftTestParams.mockResolvedValue({ data: draft })
    modelApi.getModelDraftTestContext.mockResolvedValueOnce({ data: { ...context, configurationDigest: 'reloaded', snapshotDigest: 'new-snapshot' } })
    await wrapper.vm.handleSaveParams()
    expect(modelApi.saveModelDraftTestParams).toHaveBeenCalledWith(1, draftId, 'draft-snapshot', '{"draftInput":37}')
    expect(modelApi.saveTestParams).not.toHaveBeenCalled()
    expect(wrapper.vm.testVersionContext.snapshotDigest).toBe('new-snapshot')
    await wrapper.vm.doTest()
    expect(modelApi.executeModelDraft.mock.calls.at(-1)[2]).toBe('reloaded')
  })
})

describe('ModelDetail — 初始化与数据加载', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })

  test('Python 固定版本按原模型测试上下文发送且匹配结果归因', async () => {
    const model = { ...mockModel(), modelFormat: 'PYTHON_PACKAGE' }
    const context = mockTestContext(model)
    wrapper.vm.model = model
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: context })
    modelApi.executeModel.mockResolvedValue({ data: {
      success: true, outputs: { score: 21 }, version: context.version,
      modelDigest: context.modelDigest, configurationDigest: context.configurationDigest,
    } })
    await wrapper.vm.openTestDialog(context.version)
    expect(wrapper.vm.supportsOnlineExecution).toBe(true)
    wrapper.vm.testMode = 'json'
    wrapper.vm.testJsonStr = '{"score":null,"id":9007199254740993}'
    await wrapper.vm.doTest()
    expect(modelApi.executeModel).toHaveBeenCalledWith(1, '{"score":null,"id":9007199254740993}', 95000, context.version)
    expect(wrapper.vm.testResult.output).toEqual({ score: 21 })
  })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('mounted 后调用 getModel', () => {
    expect(modelApi.getModel).toHaveBeenCalledWith(1)
  })

  test('model 数据正确赋值', () => {
    expect(wrapper.vm.model).toBeDefined()
    expect(wrapper.vm.model.modelName).toBe('风险评分模型')
    expect(wrapper.vm.model.modelCode).toBe('risk_score_model')
  })

  test('ONNX 模型详情展示保存的 CUDA 执行配置', async () => {
    const wrapper = await mountAndWait({
      ...mockModel(),
      modelType: 'NEURAL_NET',
      modelFormat: 'ONNX',
      modelConfig: JSON.stringify({
        onnxTaskType: 'ARCFACE_RECOGNITION',
        executionProvider: 'CUDA',
        cudaDeviceId: 1,
        cudaGpuMemLimitMb: 8192,
        cudaArenaExtendStrategy: 'kSameAsRequested',
        cudaCudnnConvAlgoSearch: 'HEURISTIC',
        cudaDoCopyInDefaultStream: true
      })
    })

    expect(wrapper.vm.onnxExecutionProvider).toBe('CUDA')
    expect(wrapper.vm.onnxGpuSummary).toContain('GPU 1')
    expect(wrapper.vm.onnxGpuSummary).toContain('8192 MB')
    expect(wrapper.vm.onnxGpuSummary).toContain('HEURISTIC')
    wrapper.unmount()
  })

  test('modelTypeLabel 返回正确的标签', () => {
    expect(wrapper.vm.modelTypeLabel('XGBOOST')).toBe('XGBoost')
    expect(wrapper.vm.modelTypeLabel('LR')).toBe('LR（逻辑回归）')
    expect(wrapper.vm.modelTypeLabel('RANDOM_FOREST')).toBe('RandomForest')
    expect(wrapper.vm.modelTypeLabel('NEURAL_NET')).toBe('NeuralNet（神经网络）')
    expect(wrapper.vm.modelTypeLabel('UNKNOWN')).toBe('UNKNOWN')
    expect(wrapper.vm.modelTypeLabel(null)).toBe('—')
  })

  test('formatFileSize 正确格式化文件大小', () => {
    expect(wrapper.vm.formatFileSize(0)).toBe('-')
    expect(wrapper.vm.formatFileSize(500)).toBe('500 B')
    expect(wrapper.vm.formatFileSize(1024)).toBe('1.0 KB')
    expect(wrapper.vm.formatFileSize(1024 * 1024)).toBe('1.00 MB')
    expect(wrapper.vm.formatFileSize(null)).toBe('-')
    expect(wrapper.vm.formatFileSize(undefined)).toBe('-')
  })

  test('loading 初始值为 false（加载完成后）', () => {
    expect(wrapper.vm.loading).toBe(false)
  })

  test('testVisible 初始值为 false', () => {
    expect(wrapper.vm.testVisible).toBe(false)
  })

  test('ONNX 详情解析任务类型和真实节点元数据并允许在线执行', async () => {
    const onnxModel = {
      ...mockModel(),
      modelFormat: 'ONNX',
      modelConfig: JSON.stringify({
        onnxTaskType: 'ARCFACE_RECOGNITION',
        nodeMetadata: { inputs: { 'input.1': { shape: [-1, 3, 112, 112] } }, outputs: { 683: { shape: [1, 512] } } }
      })
    }
    const localWrapper = await mountAndWait(onnxModel)
    expect(localWrapper.vm.supportsOnlineExecution).toBe(true)
    expect(localWrapper.vm.onnxTaskLabel).toContain('ArcFace')
    expect(localWrapper.vm.onnxNodeSummary).toBe('1 入 / 1 出')
    localWrapper.unmount()
  })

  test('非 PMML 和 ONNX 格式不显示为可在线执行', () => {
    wrapper.vm.model = { ...mockModel(), modelFormat: 'PICKLE' }
    expect(wrapper.vm.supportsOnlineExecution).toBe(false)
  })
})

describe('ModelDetail — 变量关联加载', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('loadVarsByProject 调用正确的 API', async () => {
    variableApi.listVariablesByProject.mockResolvedValueOnce({ data: mockVars() })
    variableApi.listVariables.mockResolvedValueOnce({ data: { records: mockConsts() } })
    dataObjectApi.getVariableTree.mockResolvedValueOnce(mockObjectTree())

    await wrapper.vm.loadVarsByProject(1)
    await nextTick()

    expect(variableApi.listVariablesByProject).toHaveBeenCalledWith(1)
    expect(variableApi.listVariables).toHaveBeenCalled()
    expect(dataObjectApi.getVariableTree).toHaveBeenCalledWith(1)
  })

  test('buildVarOptions 正确构建 varMap 和 varPickerGroups', async () => {
    const vars = mockVars()
    const consts = mockConsts()
    const tree = mockObjectTree()

    wrapper.vm.buildVarOptions([...vars, ...consts], tree)

    expect(wrapper.vm.varMap).toBeDefined()
    expect(Object.keys(wrapper.vm.varMap).length).toBeGreaterThan(0)
    expect(wrapper.vm.varMap['VARIABLE:10']).toBeDefined()
    expect(wrapper.vm.varMap['VARIABLE:10'].varCode).toBe('age')
    expect(wrapper.vm.varMap[10]).toBeUndefined()

    // varPickerGroups 四类结构
    expect(wrapper.vm.varPickerGroups.length).toBe(4)
    expect(wrapper.vm.varPickerGroups[0].label).toBe('普通变量')
    expect(wrapper.vm.varPickerGroups[1].label).toBe('常量')
    expect(wrapper.vm.varPickerGroups[2].label).toBe('数据对象字段')
    expect(wrapper.vm.varPickerGroups[3].label).toBe('模型')
  })

  test('buildVarOptions 中常量正确分组', async () => {
    const consts = mockConsts()
    wrapper.vm.buildVarOptions(consts, [])

    const constGroup = wrapper.vm.varPickerGroups.find(g => g.label === '常量')
    expect(constGroup.options.length).toBe(1)
    expect(constGroup.options[0].sourceType).toBe('constant')
    expect(constGroup.options[0].varCode).toBe('MAX_AGE')
  })

  test('buildVarOptions 中数据对象字段正确分组', async () => {
    const tree = mockObjectTree()
    wrapper.vm.buildVarOptions([], tree)

    const objGroup = wrapper.vm.varPickerGroups.find(g => g.label === '数据对象字段')
    expect(objGroup.options.length).toBe(1)
    expect(objGroup.options[0].sourceType).toBe('dataObject')
    expect(objGroup.options[0].varCode).toBe('TaxRequest.amount')
    expect(objGroup.options[0].varLabel).toBe('税务请求/金额 TaxRequest.amount')
  })

  test('数据对象关联展示变量名称和完整脚本路径', () => {
    wrapper.vm.buildVarOptions([], mockObjectTree())
    const row = { varId: 200, refType: 'DATA_OBJECT', scriptName: 'TaxRequest.amount' }

    expect(wrapper.vm.bindingDisplay(row)).toMatchObject({
      label: '税务请求/金额',
      code: 'TaxRequest.amount',
      source: '对象字段'
    })
  })

  test('buildVarOptions 按引用 ID 同步已保存 operand 的最新数据对象显示名', () => {
    wrapper.vm.model.inputFields = [{
      sourceOperand: {
        kind: 'REFERENCE',
        refId: 200,
        refType: 'DATA_OBJECT',
        code: 'TaxRequest.amount',
        label: '金额'
      }
    }]
    wrapper.vm.model.outputFields = [{
      transformOperand: {
        kind: 'FUNCTION',
        functionId: 31,
        functionCode: 'numAdd',
        args: [{
          kind: 'REFERENCE',
          refId: 200,
          refType: 'DATA_OBJECT',
          code: 'TaxRequest.amount',
          label: '金额'
        }]
      }
    }]

    wrapper.vm.buildVarOptions([], mockObjectTree())

    expect(wrapper.vm.model.inputFields[0].sourceOperand.label).toBe('税务请求/金额')
    expect(wrapper.vm.model.outputFields[0].transformOperand.args[0].label).toBe('税务请求/金额')
  })

  test('buildVarOptions 中 id 去重', () => {
    const duplicateVars = [
      { id: 10, varCode: 'age1', varLabel: '年龄', varType: 'STRING', varSource: 'INPUT', scriptName: 'age1' },
      { id: 10, varCode: 'age2', varLabel: '年龄2', varType: 'STRING', varSource: 'INPUT', scriptName: 'age2' }
    ]
    wrapper.vm.buildVarOptions(duplicateVars, [])
    const varGroup = wrapper.vm.varPickerGroups.find(g => g.label === '普通变量')
    expect(varGroup.options.filter(o => o.id === 10).length).toBe(1)
  })

  test('loadGlobalVars 加载全局变量', async () => {
    variableApi.listVariables.mockResolvedValueOnce({ data: { records: mockVars() } })
    variableApi.listVariables.mockResolvedValueOnce({ data: { records: mockConsts() } })
    dataObjectApi.getVariableTree.mockResolvedValueOnce(mockObjectTree())

    await wrapper.vm.loadGlobalVars()
    await nextTick()

    expect(variableApi.listVariables).toHaveBeenCalled()
    expect(dataObjectApi.getVariableTree).toHaveBeenCalledWith(0)
  })

  test('外数版本按输入变量的接口 ID 保存，切换来源、取消和重新选择最新版不会残留旧锚点', () => {
    wrapper.vm.buildVarOptions([{ id: 10, varCode: 'apiInput', varType: 'MAP', varSource: 'API', sourceConfig: '{"apiConfigId":17}' }], [])
    const operand = { kind: 'REFERENCE', refId: 10, refType: 'VARIABLE', code: 'apiInput' }
    const row = { sourceOperand: operand, varId: 10, refType: 'VARIABLE' }
    const selection = { versionMode: 'FIXED', versionOwnerId: '17', versionId: '9007199254740995', versionSource: 'BUSINESS_VERSION', displayVersion: 2 }
    const vm = wrapper.vm
    vm.editInputField(row)
    expect(vm.inputApiId(row)).toBe(17)
    expect(vm.inputApiVersionLabel(row)).toBe('最新版')
    vm.selectInputApiVersion(row, { ...selection, versionOwnerId: '18' })
    vm.selectInputApiVersion(row, { ...selection, versionSource: 'SNAPSHOT' })
    expect(row.sourceOperand.externalApiVersion).toBeUndefined()
    vm.selectInputApiVersion(row, selection)
    expect(vm.inputApiSelection(row)).toEqual({ ...selection, refType: 'EXTERNAL_API', refId: 17 })
    expect(vm.inputApiVersionLabel(row)).toBe('指定业务版本 v2')
    vm.cancelEditInput(row)
    expect(row.sourceOperand).toEqual(operand)
    vm.editInputField(row)
    vm.selectInputApiVersion(row, selection)
    vm.selectInputApiVersion(row, { versionMode: 'LATEST', versionOwnerId: '17' })
    expect(row.sourceOperand.externalApiVersion).toEqual({ refType: 'EXTERNAL_API', refId: 17, versionMode: 'LATEST' })
    vm.onFieldOperandSelect(row, 'sourceOperand', { ...operand, refId: 11 })
    expect(row.sourceOperand.externalApiVersion).toBeUndefined()
  })

  test('指定变量版本时使用该版本的外数接口，独立选择接口版本', async () => {
    const vm = wrapper.vm
    vm.buildVarOptions([{ id: 10, varCode: 'apiInput', varType: 'MAP', varSource: 'API', sourceConfig: '{"apiConfigId":17}' }], [])
    const fixed = { kind: 'REFERENCE', refId: 10, refType: 'VARIABLE', versionMode: 'FIXED', versionSource: 'BUSINESS_VERSION', versionId: '42' }
    getFieldVersion.mockResolvedValueOnce({ data: { ...fixed, varSource: 'API', externalApiId: '18' } })
    const row = { _editing: true }
    vm.onFieldOperandSelect(row, 'sourceOperand', fixed)
    await flushPromises()
    expect(vm.inputApiId(row)).toBe('18')
    vm.selectInputApiVersion(row, { versionMode: 'FIXED', versionOwnerId: '18', versionId: '59', versionSource: 'BUSINESS_VERSION', displayVersion: 3 })
    expect(row.sourceOperand.versionId).toBe('42')
    expect(row.sourceOperand.externalApiVersion.versionId).toBe('59')
    vm.onFieldOperandSelect(row, 'sourceOperand', { ...fixed, versionMode: 'LATEST', versionId: null })
    expect(vm.inputApiId(row)).toBe(17)
    expect(row.sourceOperand.externalApiVersion).toBeUndefined()
  })

  test('统一操作数清除字段关联时回到模型字段名', () => {
    const row = { fieldName: 'age_input', varId: 10, fieldLabel: '年龄', scriptName: 'age' }
    wrapper.vm.onFieldOperandSelect(row, 'sourceOperand', null)
    expect(row.varId).toBeNull()
    expect(row.refType).toBe('')
    expect(row.scriptName).toBe('age_input')
  })

  test('变量目录缺少当前模型时仍提供当前模型原始输出', () => {
    wrapper.vm.buildVarOptions(mockVars(), [], [])
    const modelGroup = wrapper.vm.varPickerGroups.find(g => g.label === '模型')
    expect(modelGroup.options).toEqual(expect.arrayContaining([
      expect.objectContaining({ id: 100, refType: 'MODEL_OUTPUT', varCode: 'risk_score_model.score' })
    ]))
  })

  test('统一引用操作数同步 ID、类型、编码和标签', () => {
    const row = { fieldName: 'age_input', varId: null, fieldLabel: '', scriptName: '' }
    wrapper.vm.onFieldOperandSelect(row, 'sourceOperand', { kind: 'REFERENCE', refId: 10, refType: 'VARIABLE', code: 'age', label: '年龄' })
    expect(row.varId).toBe(10)
    expect(row.refType).toBe('VARIABLE')
    expect(row.fieldLabel).toBe('年龄')
    expect(row.scriptName).toBe('age')
  })

  test('手输阈值作为模型输入时不覆盖模型字段名', () => {
    const row = { fieldName: 'threshold', varId: null, fieldLabel: '', scriptName: '' }
    wrapper.vm.onFieldOperandSelect(row, 'sourceOperand', { kind: 'LITERAL', value: '600', valueType: 'NUMBER' })
    expect(row.scriptName).toBe('threshold')
    expect(row.varId).toBeNull()
  })

  test('默认值操作数同步标量默认值', () => {
    const row = { fieldName: 'threshold', defaultValue: '' }
    wrapper.vm.onFieldOperandSelect(row, 'defaultOperand', { kind: 'LITERAL', value: '600', valueType: 'NUMBER' })
    expect(row.defaultValue).toBe('600')
  })

  test('bindingDisplay 同时展示变量名称、编码、类型和来源', () => {
    wrapper.vm.buildVarOptions(mockVars(), [])
    const row = { varId: 10, refType: 'VARIABLE', fieldType: 'INTEGER', scriptName: 'age' }

    expect(wrapper.vm.bindingDisplay(row)).toEqual({
      label: '年龄',
      code: 'age',
      type: '字符串',
      source: '变量'
    })
  })
})

describe('ModelDetail — 输入字段编辑', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('输入字段只展示默认值并提供空值回退提示', () => {
    const labels = wrapper.findAllComponents({ name: 'ElTableColumn' }).map(item => item.props('label'))
    expect(labels).toContain('默认值')
    expect(labels).not.toContain('缺失值')
    const hint = wrapper.findAll('el-tooltip-stub').find(item => (
      item.attributes('content') === '来源为空或未取到值时使用默认值；未配置则按空值传入模型。'
    ))
    expect(hint).toBeDefined()
  })

  test('editInputField 设置行的 _editing 标志', () => {
    const field = wrapper.vm.model.inputFields[0]
    wrapper.vm.editInputField(field)
    expect(field._editing).toBe(true)
  })

  test('editInputField 同时设置 _origin 原始数据', () => {
    const field = wrapper.vm.model.inputFields[0]
    wrapper.vm.editInputField(field)
    expect(field._origin).toBeDefined()
    expect(field._origin.varId).toBe(10)
    expect(field._origin.scriptName).toBe('age')
  })

  test('editInputField 取消其他行的编辑状态', () => {
    const field0 = wrapper.vm.model.inputFields[0]
    const field1 = wrapper.vm.model.inputFields[1]
    field1._editing = true
    wrapper.vm.editInputField(field0)
    expect(field1._editing).toBe(false)
  })

  test('已配置的默认值可以恢复为未配置状态', () => {
    const field = wrapper.vm.model.inputFields[0]
    field.defaultOperand = {
      kind: 'LITERAL',
      value: '18',
      valueType: 'NUMBER'
    }
    field.defaultValue = '18'

    expect(wrapper.vm.clearDefaultOperand).toBeTypeOf('function')
    wrapper.vm.clearDefaultOperand(field)

    expect(field.defaultOperand).toBeNull()
    expect(field.defaultValue).toBe('')
  })

  test('cancelEditInput 恢复原始数据并取消编辑', () => {
    const field = wrapper.vm.model.inputFields[0]
    field._editing = true
    field._origin = { varId: 10, fieldLabel: '年龄', scriptName: 'age' }
    field.varId = 20
    field.scriptName = 'changed'
    wrapper.vm.cancelEditInput(field)
    expect(field.varId).toBe(10)
    expect(field.scriptName).toBe('age')
    expect(field._editing).toBe(false)
  })

  test('inputRowClassName 返回 editing-row 当 _editing 为 true', () => {
    const row = { _editing: true }
    expect(wrapper.vm.inputRowClassName({ row })).toBe('editing-row')
  })

  test('inputRowClassName 返回空字符串 当 _editing 为 false', () => {
    const row = { _editing: false }
    expect(wrapper.vm.inputRowClassName({ row })).toBe('')
  })
})

describe('ModelDetail — 输出字段编辑', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('editOutputField 设置行的 _editing 标志', () => {
    const field = wrapper.vm.model.outputFields[0]
    wrapper.vm.editOutputField(field)
    expect(field._editing).toBe(true)
  })

  test('editOutputField 同时设置 _origin 原始数据', () => {
    const field = wrapper.vm.model.outputFields[0]
    wrapper.vm.editOutputField(field)
    expect(field._origin).toBeDefined()
    expect(field._origin.varId).toBe(20)
    expect(field._origin.transformOperand).toBeNull()
  })

  test('取消记录结果修改后不再触发切换版本的未保存提醒', () => {
    const field = wrapper.vm.model.outputFields[0]
    const original = field.recordResult
    wrapper.vm.editOutputField(field)
    field.recordResult = !original
    expect(wrapper.vm.configurationHasUnsavedChanges).toBe(true)
    wrapper.vm.cancelEditOutput(field)
    expect(field.recordResult).toBe(original)
    expect(wrapper.vm.configurationHasUnsavedChanges).toBe(false)
  })

  test('cancelEditOutput 恢复原始数据并取消编辑', () => {
    const field = wrapper.vm.model.outputFields[0]
    field._editing = true
    const original = { kind: 'FUNCTION', functionId: 7, functionCode: 'roundScore', args: [] }
    field._origin = { varId: 20, fieldLabel: '评分', scriptName: 'score', transformOperand: original }
    field.transformOperand = null
    wrapper.vm.cancelEditOutput(field)
    expect(field.transformOperand).toEqual(original)
    expect(field._editing).toBe(false)
  })

  test('转换函数的全部参数由用户逐项选择并展示完整公式', () => {
    wrapper.vm.projectFunctions = [{
      id: 7,
      funcCode: 'scoreByProbability',
      funcName: '概率转评分',
      returnType: 'NUMBER',
      paramsJson: '[{"name":"probability","type":"NUMBER"},{"name":"base","type":"NUMBER"}]'
    }]
    const field = wrapper.vm.model.outputFields[0]
    wrapper.vm.onTransformFunctionSelect(field, 7)
    expect(field.transformOperand).toMatchObject({
      kind: 'FUNCTION',
      functionId: 7,
      functionCode: 'scoreByProbability'
    })
    expect(field.transformOperand.args).toEqual([null, null])

    wrapper.vm.onTransformArgSelect(field, 0, {
      kind: 'REFERENCE', refId: 100, refType: 'MODEL_OUTPUT',
      code: 'risk_score_model.score', value: 'risk_score_model.score', label: '评分', valueType: 'DOUBLE'
    })
    wrapper.vm.onTransformArgSelect(field, 1, { kind: 'LITERAL', value: '600', valueType: 'NUMBER' })

    expect(wrapper.vm.transformFunctionParams(field).map(item => item.name)).toEqual(['probability', 'base'])
    expect(wrapper.vm.transformExpression(field.transformOperand)).toMatchObject({
      functionId: 7, functionCode: 'scoreByProbability', label: '概率转评分',
      args: [{ refId: 100, refType: 'MODEL_OUTPUT', code: 'risk_score_model.score' }, { value: '600' }]
    })
  })

  test('重开和重新选择升级后的 PDO 都保留旧五参的位置，新建使用七参', () => {
    const names = ['current_bad_rate', 'base_score', 'base_odds', 'bad_rate', 'rate', 'pdo', 'direction']
    const fn = { id: 86, funcCode: 'scoreByBadRatePdo', supportsLegacyPdo: true,
      paramsJson: JSON.stringify(names.map(name => ({ name, type: name === 'direction' ? 'STRING' : 'NUMBER' }))) }
    wrapper.vm.projectFunctions = [fn]
    const field = wrapper.vm.model.outputFields[0]
    const values = [0.2, 600, 2, 20, 'ASC']
    const legacyNames = ['bad_rate', 'base_score', 'base_odds', 'pdo', 'direction']
    field.transformOperand = { kind: 'FUNCTION', functionId: 86, args: values.map(value => ({ kind: 'LITERAL', value })) }
    wrapper.vm.editOutputField(field)
    expect(wrapper.vm.transformFunctionParams(field).map(p => p.name)).toEqual(legacyNames)
    wrapper.vm.onTransformResourceSelect(field, fn)
    expect(field.transformOperand.args.map(arg => arg.value)).toEqual(values)
    expect(field.transformOperand.parameterCount).toBe(5)
    wrapper.vm.onTransformResourceSelect(field, { ...fn, versionMode: 'FIXED', versionId: '7' })
    expect(wrapper.vm.transformFunctionParams(field).map(p => p.name)).toEqual(legacyNames)
    wrapper.vm.onTransformResourceSelect(field, null)
    wrapper.vm.onTransformResourceSelect(field, fn)
    expect(field.transformOperand.args).toHaveLength(7)
    expect(wrapper.vm.transformFunctionParams(field).map(p => p.name)).toEqual(names)
  })

  test('转换预览只按函数 ID 补展示信息，固定版本保留原快照', () => {
    wrapper.vm.projectFunctions = [
      { id: 9, funcCode: 'oldScore', funcName: '另一函数' },
      { id: 7, funcCode: 'newScore', funcName: '新评分函数', returnType: 'NUMBER' }
    ]
    const saved = { kind: 'FUNCTION', functionId: '7', functionCode: 'oldScore', args: [] }
    expect(wrapper.vm.transformExpression(saved)).toMatchObject({
      functionId: '7', functionCode: 'newScore', label: '新评分函数', valueType: 'NUMBER'
    })
    expect(saved).not.toHaveProperty('label')
    expect(saved.functionCode).toBe('oldScore')
    const fixed = { ...saved, versionMode: 'FIXED', versionId: '73', label: '旧评分函数' }
    expect(wrapper.vm.transformExpression(fixed)).toEqual(fixed)
    const missing = { ...saved, functionId: 99 }
    expect(wrapper.vm.transformExpression(missing)).toEqual(missing)
  })

  test('outputRowClassName 返回 editing-row 当 _editing 为 true', () => {
    const row = { _editing: true }
    expect(wrapper.vm.outputRowClassName({ row })).toBe('editing-row')
  })
})

describe('ModelDetail — 字段保存功能', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('saveInputField 调用 updateModelInputField 并更新状态', async () => {
    const field = wrapper.vm.model.inputFields[0]
    field._editing = true
    modelApi.updateModelInputField.mockResolvedValue({ data: true })

    await wrapper.vm.saveInputField(field)
    await nextTick()

    expect(modelApi.updateModelInputField).toHaveBeenCalled()
    expect(modelApi.updateModelInputField.mock.calls[0][1]).not.toHaveProperty('missingValue')
    expect(field._editing).toBe(false)
    expect(field._saving).toBe(false)
  })

  test('saveInputField 失败时显示错误消息', async () => {
    const field = wrapper.vm.model.inputFields[0]
    field._editing = true
    modelApi.updateModelInputField.mockRejectedValue(new Error('保存失败'))

    await wrapper.vm.saveInputField(field)
    await nextTick()

    expect(field._saving).toBe(false)
    expect(field._editing).toBe(true)
  })

  test('saveOutputField 调用 updateModelOutputField 并更新状态', async () => {
    const field = wrapper.vm.model.outputFields[0]
    field._editing = true
    field.transformOperand = { kind: 'FUNCTION', functionId: 7, functionCode: 'roundScore', args: [] }
    modelApi.updateModelOutputField.mockResolvedValue({ data: true })

    await wrapper.vm.saveOutputField(field)
    await nextTick()

    expect(modelApi.updateModelOutputField).toHaveBeenCalled()
    expect(modelApi.updateModelOutputField.mock.calls[0][1]).toMatchObject({
      transformOperand: JSON.stringify(field.transformOperand)
    })
    expect(modelApi.updateModelOutputField.mock.calls[0][1]).not.toHaveProperty('transformType')
    expect(field._editing).toBe(false)
  })

  test('请求层已提示输出字段保存失败时不重复报错', async () => {
    const field = wrapper.vm.model.outputFields[0]
    const error = new Error('该审批申请由其他用户创建')
    error.requestErrorNotified = true
    field._editing = true
    modelApi.updateModelOutputField.mockRejectedValue(error)

    await wrapper.vm.saveOutputField(field)

    expect(wrapper.vm.$message.error).not.toHaveBeenCalled()
    expect(field._editing).toBe(true)
    expect(field._saving).toBe(false)
  })
})

describe('ModelDetail — 模型测试弹窗', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('表单张量参数提交为 JSON 数组并保留大整数，拒绝错误容器类型', () => {
    wrapper.vm.testFields = [{ fieldName: 'features', fieldType: 'LIST' }, { fieldName: 'meta', fieldType: 'OBJECT' }]
    wrapper.vm.testInputBaseJson = '{}'
    wrapper.vm.testParams = { features: '[[9007199254740993, 2]]', meta: '{"label":"A"}' }
    expect(wrapper.vm.buildJsonStr()).toContain('9007199254740993')
    expect(wrapper.vm.buildJsonStr()).not.toContain('"[[9007199254740993')
    expect(wrapper.vm.buildModelTestParams().meta).toEqual({ label: 'A' })
    expect(wrapper.vm.testStructuredText([[1, 2]])).toBe('[[1,2]]')
    wrapper.vm.testParams.features = '{}'
    expect(() => wrapper.vm.buildModelTestParams()).toThrow('必须是 JSON 数组')
    wrapper.vm.testParams.features = '[[1,2]]'
    wrapper.vm.testParams.meta = '[]'
    expect(() => wrapper.vm.buildModelTestParams()).toThrow('必须是 JSON 对象')
    wrapper.vm.testParams.features = '[invalid'
    expect(() => wrapper.vm.buildModelTestParams()).toThrow()
  })

  test('固定用例按实际表单输入保存，切换模式不能用旧值覆盖未完成的 JSON', () => {
    wrapper.vm.testFields = [{ fieldName: 'features', fieldType: 'LIST' }]
    wrapper.vm.testResult = { success: true }
    const previous = wrapper.vm.testExecutionRequestId
    wrapper.vm.applyModelCase('{"features":[1],"other":9007199254740993}')
    expect(wrapper.vm.testResult).toBeNull()
    expect(wrapper.vm.testExecutionRequestId).toBeGreaterThan(previous)
    expect(wrapper.vm.testParamSourceLabel).toBe('固定测试用例')
    wrapper.vm.switchToManualMode()
    wrapper.vm.testParams.features = '[[2,3]]'
    expect(wrapper.vm.modelCaseInput.replaceAll(/\s/g, '')).toBe('{"features":[[2,3]],"other":9007199254740993}')
    wrapper.vm.testParams.features = '{'
    expect(wrapper.vm.modelCaseInput).toBe('')
    wrapper.vm.switchToJsonMode()
    expect(wrapper.vm.testMode).toBe('manual')
    expect(wrapper.vm.testParams.features).toBe('{')
    expect(wrapper.vm.$message.warning).toHaveBeenCalledWith(wrapper.vm.jsonError)
    wrapper.vm.testParams.features = '[4]'
    wrapper.vm.switchToJsonMode()
    expect(wrapper.vm.testMode).toBe('json')
    expect(wrapper.vm.modelCaseInput).toContain('9007199254740993')
    wrapper.vm.testJsonStr = '{"features":['
    wrapper.vm.switchToManualMode()
    expect(wrapper.vm.testMode).toBe('json')
    expect(wrapper.vm.testJsonStr).toBe('{"features":[')
  })

  test('通用 ONNX 测试显示所选版本的真实节点类型与维度', async () => {
    const model = { ...mockModel(), modelFormat: 'ONNX', modelConfig: JSON.stringify({
      onnxTaskType: 'GENERIC', nodeMetadata: { inputs: {
        'Feature.Input': { type: 'FLOAT', shape: [-1, 2] },
        scalar: { type: 'DOUBLE', shape: [] },
      } },
    }) }
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: mockTestContext(model) })
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.genericOnnxInputs).toEqual([
      { name: 'Feature.Input', type: 'FLOAT', shape: '[动态, 2]' },
      { name: 'scalar', type: 'DOUBLE', shape: '标量' },
    ])
    expect(wrapper.vm.testReady).toBe(true)
  })

  test('openTestDialog 打开弹窗并载入同版本冻结字段', async () => {
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: mockTestContext(mockModel(), {
      inputs: [{ refId: 200, refType: 'DATA_OBJECT', scriptName: 'TaxRequest.amount', label: '税务请求/金额', valueType: 'NUMBER' }],
      outputs: [], sampleParams: { TaxRequest: { amount: 100 } }
    }) })
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testVisible).toBe(true)
    expect(wrapper.vm.testReady).toBe(true)
    expect(wrapper.vm.testResult).toBeNull()
    expect(wrapper.vm.testMode).toBe('manual')
    expect(wrapper.vm.testLoadStatus).toBe('READY')
    expect(wrapper.vm.testParamSource).toBe('SCHEMA_SAMPLE')
    expect(modelApi.getModelVersionTestContext).toHaveBeenCalledWith(1, 1)
    expect(JSON.parse(wrapper.vm.testJsonStr)).toEqual({ TaxRequest: { amount: 100 } })
  })

  test('版本 Schema 加载失败时阻断，不混入当前模型字段', async () => {
    modelApi.getModelVersionTestContext.mockRejectedValue(new Error('版本 Schema 服务暂不可用'))
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testReady).toBe(false)
    expect(wrapper.vm.testLoadStatus).toBe('ERROR')
    expect(wrapper.vm.testFields).toEqual([])
    expect(wrapper.vm.testLoadError).toContain('版本 Schema 服务暂不可用')
  })

  test('模型版本配置样例按持久化来源标记为上传样例', async () => {
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: mockTestContext({
      ...mockModel(),
      modelConfig: JSON.stringify({ testParams: '{"age":35}', testParamsSource: 'UPLOAD_SAMPLE' })
    }, { inputs: [{ refId: 10, refType: 'VARIABLE', scriptName: 'age', label: '年龄', valueType: 'INTEGER' }], outputs: [], sampleParams: { age: 28 } }) })
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testLoadStatus).toBe('READY')
    expect(wrapper.vm.testParamSource).toBe('UPLOAD_SAMPLE')
    expect(wrapper.vm.testParams.age).toBe(35)
    expect(modelApi.getTestParams).not.toHaveBeenCalled()
  })

  test('版本配置样例损坏时只回退同一冻结 Schema 并说明来源', async () => {
    modelApi.getModelVersionTestContext.mockResolvedValue({ data: mockTestContext({
      ...mockModel(), modelConfig: '{invalid json'
    }, { inputs: [{ refId: 10, refType: 'VARIABLE', scriptName: 'age', label: '年龄', valueType: 'INTEGER' }], outputs: [], sampleParams: { age: 28 } }) })
    await wrapper.vm.openTestDialog()
    expect(wrapper.vm.testLoadStatus).toBe('DEGRADED')
    expect(wrapper.vm.testParamSource).toBe('SCHEMA_SAMPLE')
    expect(wrapper.vm.testParams.age).toBe(28)
    expect(wrapper.vm.testLoadWarnings.join(' ')).toContain('模型配置样例')
  })

  test('切换版本后迟到的旧版本配置不能覆盖当前选择', async () => {
    let resolveOldVersion
    const old = mockTestContext(mockModel(), { inputs: [{ scriptName: 'oldValue', valueType: 'NUMBER' }], outputs: [], sampleParams: { oldValue: 1 } })
    const latest = mockTestContext({ ...mockModel(), currentVersion: 2 }, { inputs: [{ scriptName: 'currentValue', valueType: 'NUMBER' }], outputs: [], sampleParams: { currentValue: 2 } })
    modelApi.getModelVersionTestContext
      .mockReturnValueOnce(new Promise(resolve => { resolveOldVersion = resolve }))
      .mockResolvedValueOnce({ data: latest })
    const oldOpen = wrapper.vm.openTestDialog(1)
    await wrapper.vm.openTestDialog(2)
    resolveOldVersion({ data: old })
    await oldOpen
    expect(wrapper.vm.testVersion).toBe(2)
    expect(wrapper.vm.testVersionContext.version).toBe(2)
    expect(wrapper.vm.testFields.map(field => field.fieldName)).toEqual(['currentValue'])
    expect(wrapper.vm.testParams).toEqual({ currentValue: 2 })
  })

  test('switchToJsonMode 切换到 JSON 模式', () => {
    wrapper.vm.testMode = 'manual'
    wrapper.vm.syncParamsToJson = vi.fn()
    wrapper.vm.switchToJsonMode()
    expect(wrapper.vm.testMode).toBe('json')
  })

  test('switchToManualMode 切换到表单模式', () => {
    wrapper.vm.testMode = 'json'
    wrapper.vm.syncJsonToParams = vi.fn()
    wrapper.vm.switchToManualMode()
    expect(wrapper.vm.testMode).toBe('manual')
  })

  test('switchToJsonMode 相同模式不重复切换', () => {
    wrapper.vm.testMode = 'json'
    const syncFn = vi.fn()
    wrapper.vm.syncParamsToJson = syncFn
    wrapper.vm.switchToJsonMode()
    expect(syncFn).not.toHaveBeenCalled()
  })

  test('switchToManualMode 相同模式不重复切换', () => {
    wrapper.vm.testMode = 'manual'
    const syncFn = vi.fn()
    wrapper.vm.syncJsonToParams = syncFn
    wrapper.vm.switchToManualMode()
    expect(syncFn).not.toHaveBeenCalled()
  })

  test('syncParamsToJson 将 testParams 同步到 JSON', () => {
    wrapper.vm.testFields = [
      { fieldName: 'age', fieldType: 'INTEGER' },
      { fieldName: 'income', fieldType: 'DOUBLE' }
    ]
    wrapper.vm.testParams = { age: 30, income: 5000.5 }
    wrapper.vm.syncParamsToJson()
    const parsed = JSON.parse(wrapper.vm.testJsonStr)
    expect(parsed.age).toBe(30)
    expect(parsed.income).toBe(5000.5)
  })

  test('syncParamsToJson 保留空字符串和 null 的区别', () => {
    wrapper.vm.testFields = [{ fieldName: 'name', fieldType: 'STRING' }, { fieldName: 'missing', fieldType: 'STRING' }]
    wrapper.vm.testParams = { name: '', missing: null }
    wrapper.vm.syncParamsToJson()
    const parsed = JSON.parse(wrapper.vm.testJsonStr)
    expect(parsed.name).toBe('')
    expect(parsed.missing).toBeNull()
  })

  test('onJsonInput 检测 JSON 格式错误', () => {
    wrapper.vm.testJsonStr = 'not a json'
    wrapper.vm.onJsonInput()
    expect(wrapper.vm.jsonError).toContain('JSON 格式错误')
  })

  test('onJsonInput 有效 JSON 清除错误', () => {
    wrapper.vm.testJsonStr = '{"age": 30}'
    wrapper.vm.jsonError = 'previous error'
    wrapper.vm.onJsonInput()
    expect(wrapper.vm.jsonError).toBe('')
  })

  test('handleClearParams 重置所有参数', () => {
    wrapper.vm.testFields = [
      { fieldName: 'age', fieldType: 'INTEGER' },
      { fieldName: 'active', fieldType: 'BOOLEAN' },
      { fieldName: 'name', fieldType: 'STRING' }
    ]
    wrapper.vm.testParams = { age: 30, active: true, name: 'test' }
    wrapper.vm.testResult = { success: true }
    wrapper.vm.handleClearParams()
    expect(wrapper.vm.testParams.age).toBe(0)
    expect(wrapper.vm.testParams.active).toBe(false)
    expect(wrapper.vm.testParams.name).toBe('')
    expect(wrapper.vm.testResult).toBeNull()
  })

  test('关闭弹窗会使正在加载的配置失效', async () => {
    let resolveModel
    modelApi.getModelVersionTestContext.mockReturnValueOnce(new Promise(resolve => { resolveModel = resolve }))

    const opening = wrapper.vm.openTestDialog()
    wrapper.vm.closeTestDialog()
    resolveModel({ data: mockTestContext() })
    await opening

    expect(wrapper.vm.testVisible).toBe(false)
    expect(wrapper.vm.testReady).toBe(false)
    expect(wrapper.vm.testFields).toEqual([])
  })

  test('formatResult 格式化对象输出', () => {
    const outputs = { score: 85.5, level: 'A' }
    const result = wrapper.vm.formatResult(outputs)
    expect(result).toContain('score')
    expect(result).toContain('85.5')
  })

  test('formatResult 非对象直接返回', () => {
    expect(wrapper.vm.formatResult('plain string')).toBe('plain string')
  })
})

describe('ModelDetail — 版本入口位置', () => {
  let wrapper
  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('详情页保留模型测试，版本管理仅从模型列表进入', async () => {
    const manager = wrapper.findComponent({ name: 'ResourceVersionManager' })
    expect(wrapper.vm.model.id).toBe(1)
    expect(manager.exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-open-test"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('历史文件')
  })
})

describe('ModelDetail — 模型测试执行', () => {
  let wrapper
  const attributedResult = result => ({ data: {
    ...result, version: 1, modelDigest: 'file-1', configurationDigest: 'configuration-1'
  } })

  beforeEach(async () => {
    wrapper = await mountAndWait()
    await wrapper.vm.openTestDialog(1)
    wrapper.vm.testInputBaseJson = '{}'
    wrapper.vm.testFields = [
      { fieldName: 'age', fieldType: 'INTEGER' },
      { fieldName: 'score', fieldType: 'DOUBLE' }
    ]
    wrapper.vm.testParams = { age: 30, score: 85.5 }
    wrapper.vm.testJsonStr = '{"age": 30, "score": 85.5}'
  })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('doTest 成功执行后设置 testResult', async () => {
    modelApi.executeModel.mockResolvedValue(attributedResult({ success: true, outputs: { result: 100 } }))
    wrapper.vm.testMode = 'manual'
    wrapper.vm.testVisible = true
    await wrapper.vm.doTest()
    expect(wrapper.vm.testResult).toBeDefined()
    expect(wrapper.vm.testResult.success).toBe(true)
    expect(wrapper.vm.testResult).toMatchObject({ hasOutput: true, output: { result: 100 } })
    expect(wrapper.vm.testExecuting).toBe(false)
    expect(modelApi.executeModel).toHaveBeenCalledWith(1, '{"age":30,"score":85.5}', 95000, 1)
  })

  test('doTest JSON 模式解析参数', async () => {
    modelApi.executeModel.mockResolvedValue(attributedResult({ success: true, outputs: {} }))
    wrapper.vm.testMode = 'json'
    wrapper.vm.testJsonStr = '{"age": 25}'
    await wrapper.vm.doTest()
    expect(modelApi.executeModel).toHaveBeenCalled()
  })

  test('doTest JSON 格式错误时显示错误', async () => {
    wrapper.vm.testMode = 'json'
    wrapper.vm.testJsonStr = 'invalid json'
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    await wrapper.vm.doTest()
    expect(wrapper.vm.testExecuting).toBe(false)
    consoleSpy.mockRestore()
  })

  test('数字表单输入无效时在页面报错且不执行也不保存', async () => {
    wrapper.vm.testParams.age = '不是数字'
    await expect(wrapper.vm.doTest()).resolves.toBeUndefined()
    await expect(wrapper.vm.handleSaveParams()).resolves.toBeUndefined()
    expect(modelApi.executeModel).not.toHaveBeenCalled()
    expect(modelApi.saveTestParams).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.error).toHaveBeenCalledWith(expect.stringContaining('数字'))
  })

  test('doTest 失败时设置错误信息', async () => {
    modelApi.executeModel.mockRejectedValue(new Error('模型执行失败'))
    wrapper.vm.testMode = 'manual'
    await wrapper.vm.doTest()
    expect(wrapper.vm.testResult).toBeDefined()
    expect(wrapper.vm.testResult.error).toContain('模型执行失败')
  })

  test('连续执行时只保留最后一次测试结果和加载状态', async () => {
    let resolveFirst
    let resolveSecond
    modelApi.executeModel
      .mockReturnValueOnce(new Promise(resolve => { resolveFirst = resolve }))
      .mockReturnValueOnce(new Promise(resolve => { resolveSecond = resolve }))

    const first = wrapper.vm.doTest()
    wrapper.vm.testParams.age = 40
    const second = wrapper.vm.doTest()
    resolveSecond(attributedResult({ success: true, outputs: { result: 'current' } }))
    await second
    resolveFirst(attributedResult({ success: true, outputs: { result: 'old' } }))
    await first

    expect(wrapper.vm.testResult.output).toEqual({ result: 'current' })
    expect(wrapper.vm.testExecuting).toBe(false)
  })

  test('handleSaveParams 保存测试参数', async () => {
    modelApi.saveTestParams.mockResolvedValue({ data: { id: 77 } })
    wrapper.vm.testVisible = true
    wrapper.vm.testMode = 'manual'
    wrapper.vm.testParams = { age: 30 }
    await wrapper.vm.handleSaveParams()
    expect(modelApi.saveTestParams).toHaveBeenCalled()
    expect(wrapper.vm.testSaving).toBe(false)
    expect(wrapper.vm.$message.success).toHaveBeenCalledWith(expect.stringContaining('草稿已保存'))
    expect(wrapper.vm.$router.push).not.toHaveBeenCalled()
    expect(wrapper.vm.$message.success).toHaveBeenCalledWith(expect.stringContaining('草稿已保存'))
  })

  test('弹窗已隐藏但关闭动画未结束时迟到保存不能提示或跳转', async () => {
    let resolveSave
    modelApi.saveTestParams.mockReturnValueOnce(new Promise(resolve => {
      resolveSave = resolve
    }))
    wrapper.vm.testVisible = true
    wrapper.vm.testMode = 'manual'
    wrapper.vm.testParams = { age: 30 }

    const saving = wrapper.vm.handleSaveParams()
    expect(wrapper.vm.testSaving).toBe(true)
    wrapper.vm.testVisible = false
    resolveSave({ data: { id: 77 } })
    await saving

    expect(wrapper.vm.$message.success).not.toHaveBeenCalled()
    expect(wrapper.vm.$router.push).not.toHaveBeenCalled()
    expect(wrapper.vm.testSaving).toBe(false)
  })

  test('handleSaveParams JSON 模式保存 JSON 字符串', async () => {
    modelApi.saveTestParams.mockResolvedValue({ data: true })
    wrapper.vm.testVisible = true
    wrapper.vm.testMode = 'json'
    wrapper.vm.testJsonStr = '{"age": 30}'
    await wrapper.vm.handleSaveParams()
    expect(modelApi.saveTestParams).toHaveBeenCalled()
  })
})

describe('ModelDetail — 边界情况', () => {
  test('inputFields 为空时不报错', async () => {
    const modelData = { ...mockModel(), inputFields: [], outputFields: [] }
    const wrapper = await mountAndWait(modelData)
    expect(wrapper.vm.model.inputFields).toEqual([])
    wrapper.unmount()
  })

  test('outputFields 为空时不报错', async () => {
    const modelData = { ...mockModel(), inputFields: [], outputFields: [] }
    const wrapper = await mountAndWait(modelData)
    expect(wrapper.vm.model.outputFields).toEqual([])
    wrapper.unmount()
  })

  test('projectId 为 null 时加载全局变量', async () => {
    variableApi.listVariables.mockResolvedValueOnce({ data: { records: mockVars() } })
    variableApi.listVariables.mockResolvedValueOnce({ data: { records: mockConsts() } })
    dataObjectApi.getVariableTree.mockResolvedValueOnce(mockObjectTree())

    const modelData = { ...mockModel(), projectId: null }
    const wrapper = await mountAndWait(modelData)
    await wrapper.vm.loadGlobalVars()
    await nextTick()
    expect(variableApi.listVariables).toHaveBeenCalled()
    wrapper.unmount()
  })

  test('全局模型即使残留 projectId 也只加载全局资源', async () => {
    const modelData = { ...mockModel(), scope: 'GLOBAL', projectId: 1, projectName: '项目A' }
    const wrapper = await mountAndWait(modelData)
    vi.clearAllMocks()
    variableApi.listVariables.mockResolvedValue({ data: { records: [] } })
    dataObjectApi.getVariableTree.mockResolvedValue({ data: [] })
    modelApi.listAllModelsByProject.mockResolvedValue({ data: [] })
    functionApi.listAllFunctionsByProject.mockResolvedValue({ data: [] })

    await wrapper.vm.loadVars()

    expect(variableApi.listVariablesByProject).not.toHaveBeenCalled()
    expect(variableApi.listVariables).toHaveBeenCalledWith(expect.objectContaining({ scope: 'GLOBAL' }))
    expect(dataObjectApi.getVariableTree).toHaveBeenCalledWith(0)
    wrapper.unmount()
  })

  test('buildVarOptions 处理空数组', () => {
    const localWrapper = mount(ModelDetail, {
      mocks: {
        $route: { params: { id: 1 } },
        $router: { push: vi.fn(), replace: vi.fn() }
      },
      stubs: {
        'el-descriptions': true, 'el-descriptions-item': true, 'el-button': true,
        'el-tabs': true, 'el-tab-pane': true, 'el-table': true, 'el-table-column': true,
        'el-loading': true, 'el-card': true, 'el-dialog': true, 'monaco-editor': true,
        'el-input': true, 'el-select': true, 'el-option': true, 'el-input-number': true,
        'el-form': true, 'el-form-item': true, 'el-tag': true, 'el-tooltip': true,
        'el-divider': true, 'el-alert': true, 'el-date-picker': true
      }
    })
    localWrapper.vm.buildVarOptions([], [])
    expect(localWrapper.vm.varMap).toEqual({})
    expect(localWrapper.vm.varPickerGroups.length).toBe(4)
    localWrapper.unmount()
  })
})
