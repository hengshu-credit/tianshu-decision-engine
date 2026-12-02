/**
 * varPickerMixin 单元测试
 *
 * 关键点：
 * - 测试文件直接 import setup.js 预置的 vi.fn()，通过 .mockResolvedValueOnce() 配置返回值
 * - 不在测试文件中写 vi.mock()（避免覆盖 setup.js 的基础 mock）
 * - API 返回值应传原始数据（数组），axios 拦截器会包成 { data: ... }，mixin 解包后得到正确数组
 * - 使用 vi.resetAllMocks() 而非 vi.clearAllMocks()，确保返回值的重置
 */

import { mount } from '@test-utils'
import varPickerMixin from '@/mixins/varPickerMixin'
import { setCurrentUser, clearCurrentUser } from '@/security/permissionState'

// 直接 import setup.js 预置的 mock
import * as definitionApi from '@/api/definition'
import * as variableApi from '@/api/variable'
import * as dataObjectApi from '@/api/dataObject'
import * as functionApi from '@/api/function'
import * as modelApi from '@/api/model'
import * as ruleListApi from '@/api/ruleList'
import * as datasourceApi from '@/api/datasource'
import { API_MODULE_FIELDS } from '@/utils/apiExecution'
import { PLATFORM_SUCCESS_CODE } from '@/utils/platformResponse'

// ─── Mock 数据（传原始数组，由 axios 拦截器包成 { data: ... }） ─────
const mockDefs = { id: 1, projectId: 1, scope: 'PROJECT' }

const mockVars = [
  { id: 1, varCode: 'age', varLabel: '年龄', varType: 'Integer', varSource: 'INPUT', scriptName: 'age' },
  { id: 2, varCode: 'income', varLabel: '收入', varType: 'NUMBER', varSource: 'INPUT', scriptName: 'income' },
  { id: 3, varCode: 'MAX_AGE', varLabel: '最大年龄', varType: 'Integer', varSource: 'CONSTANT', scriptName: 'MAX_AGE' },
  { id: 20, varCode: 'level', varLabel: '等级', varType: 'ENUM', varSource: 'ENUM', scriptName: 'level',
    options: [{ label: '高', value: 'HIGH' }, { label: '中', value: 'MID' }, { label: '低', value: 'LOW' }] }
]

// getVariableTree 返回数组（axios 拦截器会包成 { data: [...] }）
const mockObjectTree = [
  {
    object: { objectCode: 'TaxRequest', objectLabel: '税务请求', scriptName: 'TaxRequest' },
    variables: [
      { varCode: 'amount', varLabel: '金额', varType: 'NUMBER', varSource: 'OBJECT', scriptName: 'amount' }
    ]
  }
]

const mockModels = [
  {
    id: 101,
    modelCode: 'creditModel',
    modelName: '信用模型',
    modelType: 'LR',
    status: 1,
    outputFields: [
      { id: 201, modelId: 101, fieldName: 'score', scriptName: 'score', fieldLabel: '评分', fieldType: 'NUMBER' }
    ]
  }
]

// getVariableTree 返回数组（axios 拦截器会包成 { data: [...] }）

describe('varPickerMixin', () => {
  const mountedWrappers = []

  beforeEach(() => {
    // clearAllMocks：清除调用记录，保留 mockResolvedValueOnce 的配置
    // resetAllMocks 会清除所有实现，导致测试体内设置的 mock 无效
    vi.clearAllMocks()
    // 默认 mock（大多数测试需要）
    definitionApi.getDefinition.mockResolvedValue(mockDefs)
    variableApi.listVariablesByProject.mockResolvedValue(mockVars)
    dataObjectApi.getVariableTree.mockResolvedValue(mockObjectTree)
    functionApi.listAllFunctionsByProject.mockResolvedValue([])
    modelApi.listAllModelsByProject.mockResolvedValue(mockModels)
    ruleListApi.listLibraries.mockResolvedValue({ records: [{ id: 9, listCode: 'mobile_black', listName: '手机号黑名单' }] })
    datasourceApi.listAvailableApiConfigs.mockResolvedValue([{ id: 31, apiCode: 'credit_api', apiName: '征信接口', status: 1 }])
    dataObjectApi.getDataObjectFieldOptions.mockResolvedValue([])
  })

  afterEach(() => {
    mountedWrappers.splice(0).forEach((wrapper) => wrapper.unmount())
  })

  function mountMixinVM(component) {
    const wrapper = mount({ ...component, template: '<div />' })
    mountedWrappers.push(wrapper)
    return wrapper.vm
  }

  test('保存后复核修订但复用同一项目目录，授权版本变化时重新加载', async () => {
    for (const sourceId of ['7', '8', '8']) {
      definitionApi.getRuleReferenceCatalog.mockResolvedValueOnce({ data: { status: 'AVAILABLE', localEditingAllowed: true,
        referenceNamespace: 'LOCAL', variables: [], objectTree: [], models: [], functions: [], rules: [], apis: [], lists: [],
        executionIdentity: { definitionId: '1', sourceType: 'REVISION', sourceId } } })
    }
    setCurrentUser({ userId: 3, permissionVersion: 1, permissions: ['variable:view'] })
    const vm = mountMixinVM({ mixins: [varPickerMixin], data: () => ({ definitionId: 1, draftGuardActive: true, usesDesignerReferenceCatalog: true }) })
    try {
      await vm.loadDesignerReferenceCatalog({ id: '7', state: 'DRAFT' })
      await vm.loadDesignerReferenceCatalog({ id: '8', state: 'DRAFT' }, { afterSave: true })
      expect(definitionApi.getRuleReferenceCatalog).toHaveBeenCalledTimes(2)
      expect(variableApi.listVariablesByProject).toHaveBeenCalledTimes(1)
      expect(vm.projectRefs.some(field => field.refCode === 'age')).toBe(true)
      setCurrentUser({ userId: 3, permissionVersion: 2, permissions: ['variable:view'] })
      await vm.loadDesignerReferenceCatalog({ id: '8', state: 'DRAFT' }, { afterSave: true })
      expect(variableApi.listVariablesByProject).toHaveBeenCalledTimes(2)
    } finally { clearCurrentUser() }
  })

  test.each([false, true])('枚举选项从平台响应 data 解包，保持值和标签原样（对象字段=%s）', async objectField => {
    const vm = mountMixinVM({ mixins: [varPickerMixin] })
    const options = [{ optionValue: 'Keep_MixedCase', optionLabel: '业务自定标签' }]
    const api = objectField ? dataObjectApi.getDataObjectFieldOptions : variableApi.getVariableOptions
    api.mockResolvedValueOnce({ code: PLATFORM_SUCCESS_CODE, data: options })

    await vm.loadVarOptionsForRef('customerType', { id: 7, objectField })

    expect(vm.getVarOptions('customerType')).toEqual([{ value: 'Keep_MixedCase', label: '业务自定标签' }])
  })

  /** 创建混入了 varPickerMixin 的 Vue 实例 */
  function createMixinVM() {
    const ComponentDef = {
      mixins: [varPickerMixin],
      data() {
        return {
          definitionId: 1,
          projectId: 1,
          loadingVars: false,
          varsLoadError: false,
          projectVars: [],
          projectRefs: [],
          variableTree: [],
          projectFunctions: [],
          // contentLoaded: true 触发 _trySyncModelVarRefs()
          contentLoaded: true
        }
      }
    }
    return mountMixinVM(ComponentDef)
  }

  // ─── API Mock 验证测试 ────────────────────────────────────
  test('设计器加载规则名称后只更新请求发起时的所属页签', async () => {
    let resolveDefinition
    definitionApi.getDefinition.mockReturnValueOnce(new Promise(resolve => { resolveDefinition = resolve }))
    const vm = createMixinVM()
    const route = { fullPath: '/designer/table/1', path: '/designer/table/1', params: { id: '1' } }
    vm.$route = route
    vm.$store = { getters: { 'workspaceTabs/tabs': [] }, dispatch: vi.fn() }
    const pending = vm.loadProjectVars(1)
    vm.$route = { fullPath: '/project/2', path: '/project/2', params: { id: '2' } }
    resolveDefinition({ ...mockDefs, ruleName: '授信准入规则' })
    await pending
    expect(vm.$store.dispatch).toHaveBeenCalledWith('workspaceTabs/updateDetailTitle', {
      fullPath: '/designer/table/1', path: '/designer/table/1', detailTitle: '授信准入规则'
    })
  })

  test('loadProjectVars 调用正确的 API 并传入正确的参数', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(definitionApi.getDefinition).toHaveBeenCalledWith(1)
    expect(variableApi.listVariablesByProject).toHaveBeenCalledWith(1)
    expect(dataObjectApi.getVariableTree).toHaveBeenCalledWith(1)
    expect(functionApi.listAllFunctionsByProject).toHaveBeenCalledWith(1)
    expect(modelApi.listAllModelsByProject).toHaveBeenCalledWith(1)
    expect(ruleListApi.listLibraries).toHaveBeenCalledWith({ pageNum: 1, pageSize: 1000, projectId: 1, status: 1 })
    expect(datasourceApi.listAvailableApiConfigs).toHaveBeenCalledWith(1)
    expect(vm.projectLists).toEqual([{ id: 9, listCode: 'mobile_black', listName: '手机号黑名单' }])
  })

  test('loadProjectVars 完成后 projectVars 非空', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.projectVars.length).toBeGreaterThan(0)
  })

  test('loadProjectVars 完成后 projectRefs 非空（扁平数组）', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.projectRefs.length).toBeGreaterThan(0)
  })

  test('projectRefs 包含外数 API 上下文字段', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const external = vm.projectRefs.filter(ref => ref.category === 'external')
    expect(external.some(ref => ref.refType === 'EXTERNAL_API' && ref.relativePath === 'response.httpStatus')).toBe(true)
    expect(external.some(ref => ref.relativePath === 'response.headers')).toBe(true)
  })

  test('设计器使用可引用目录同时加载全局和当前项目 API，刷新保留响应字段结构', async () => {
    const apis = [
      { id: '9007199254740993', apiCode: 'global_api', apiName: '全局接口', scope: 'GLOBAL', projectId: '0', resultFields: [{ value: 'body.Score', label: 'Score', type: 'NUMBER' }] },
      { id: 32, apiCode: 'local_api', apiName: '项目接口', scope: 'PROJECT', projectId: '1' }
    ]
    datasourceApi.listAvailableApiConfigs.mockResolvedValue({ data: apis })
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.projectApis).toEqual(apis)
    expect(vm.projectRefs).toEqual(expect.arrayContaining([expect.objectContaining({ id: '9007199254740993', relativePath: 'body.Score' })]))
    await vm.refreshProjectRefs()
    expect(datasourceApi.listAvailableApiConfigs).toHaveBeenLastCalledWith(1)
    expect(vm.projectApis).toEqual(apis)
  })

  test('缓存设计器重新激活时刷新项目字段引用', async () => {
    const refreshProjectRefs = vi.fn().mockResolvedValue()

    await varPickerMixin.activated.call({
      projectIdForRefs: 1,
      refreshProjectRefs
    })

    expect(refreshProjectRefs).toHaveBeenCalledTimes(1)
  })

  test('loadProjectVars 完成后 inputVars 仅包含 INPUT 类型', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    // age, income 是 INPUT；MAX_AGE 是 CONSTANT；level 是 ENUM（非 INPUT）
    expect(vm.inputVars.length).toBe(2)
    expect(vm.inputVars.every(v => v.varSource === 'INPUT')).toBe(true)
  })

  // ─── 变量分类测试 ────────────────────────────────────────
  test('projectRefs 包含 standalone 类别的变量（非 CONSTANT）', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const standalone = vm.projectRefs.filter(r => r.category === 'standalone')
    // age, income, level（varSource = INPUT/ENUM，排除 CONSTANT）
    expect(standalone.length).toBe(3)
    expect(standalone.every(r => r.varObj.varSource !== 'CONSTANT')).toBe(true)
  })

  test('projectRefs 包含 constant 类别的常量（varSource=CONSTANT）', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const constant = vm.projectRefs.filter(r => r.category === 'constant')
    expect(constant.length).toBe(1)
    expect(constant[0].refCode).toBe('MAX_AGE')
  })

  test('projectRefs 包含 object 类别的对象字段', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const object = vm.projectRefs.filter(r => r.category === 'object')
    expect(object.length).toBe(1)
    expect(object[0].refCode).toBe('TaxRequest.amount')
  })

  test('projectRefs 包含 model 类别的模型输出字段', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const models = vm.projectRefs.filter(r => r.category === 'model')
    expect(models.length).toBe(2)
    expect(models[1]).toMatchObject({ refType: 'MODEL', refCode: 'creditModel', varType: 'OBJECT' })
    expect(models[0].refCode).toBe('creditModel.score')
    expect(models[0].refType).toBe('MODEL_OUTPUT')
    expect(models[0].varObj.id).toBe(201)
  })

  // ─── 方法测试 ────────────────────────────────────────────
  test('getVarByIdentity 通过 ID + ref_type 查找变量', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const varItem = vm.getVarByIdentity(1, 'VARIABLE')
    expect(varItem).toBeDefined()
    expect(varItem.varCode).toBe('age')
  })

  test('getVarByIdentity 对缺失类型或未知 ID 返回 null', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.getVarByIdentity(1, null)).toBeNull()
    expect(vm.getVarByIdentity(999, 'VARIABLE')).toBeNull()
  })

  test('findRefByVarId 通过 varId 精确匹配', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const ref = vm.findRefByVarId(1, 'VARIABLE')
    expect(ref).toBeDefined()
    expect(ref.refCode).toBe('age')
  })

  test('findRefByVarId 对未知 varId 返回 null', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const ref = vm.findRefByVarId(999, 'VARIABLE')
    expect(ref).toBeNull()
  })

  test('syncVarItem 通过 _varId 更新 varCode', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    // syncVarItem 要求 item.varCode 存在，否则直接返回 false
    const leaf = { _varId: 2, _refType: 'VARIABLE', varCode: 'oldValue' }
    const changed = vm.syncVarItem(leaf)
    expect(changed).toBe(true)
    expect(leaf.varCode).toBe('income')
  })

  test('syncVarItem 对未知 _varId 不修改 varCode', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const leaf = { _varId: 999, varCode: 'original' }
    const changed = vm.syncVarItem(leaf)
    expect(changed).toBe(false)
    expect(leaf.varCode).toBe('original')
  })

  test('syncVarItem 不通过 varCode、varLabel 或缺失 refType 的裸 ID 关联', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const byCode = { varCode: 'age', varLabel: '年龄' }
    const byLabel = { varCode: 'oldAge', varLabel: '年龄' }
    const bareId = { _varId: 1, varCode: 'oldAge' }

    expect(vm.syncVarItem(byCode)).toBe(false)
    expect(vm.syncVarItem(byLabel)).toBe(false)
    expect(vm.syncVarItem(bareId)).toBe(false)
    expect(vm.findVarPickerOptionByModelItem(byCode)).toBeNull()
    expect(vm.findVarPickerOptionByModelItem(byLabel)).toBeNull()
    expect(vm.findVarPickerOptionByModelItem(bareId)).toBeNull()
  })

  test('syncActionDataVarRefs 通过字段级变量 ID 更新 actionData', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const actionData = [{
      type: 'ternary',
      target: 'oldDecision',
      _targetVarId: 2,
      _targetRefType: 'VARIABLE',
      condVar: 'oldAge',
      _condVarId: 1,
      _condVarRefType: 'VARIABLE',
      condOp: '>=',
      condValue: '18',
      trueValue: '"PASS"',
      falseValue: '"REJECT"'
    }]

    const changed = vm.syncActionDataVarRefs(actionData)

    expect(changed).toBe(true)
    expect(actionData[0].target).toBe('income')
    expect(actionData[0].condVar).toBe('age')
  })

  // ─── 变量选择器选项测试 ───────────────────────────────────
  test('varPickerOptions 包含所有选项', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const options = vm.varPickerOptions
    expect(options.length).toBe(7 + API_MODULE_FIELDS.length) // 包含模型整体及其输出字段
    const ageOpt = options.find(o => o.varCode === 'age')
    expect(ageOpt).toBeDefined()
    expect(ageOpt.varLabel).toMatch(/年龄.*age/)
  })

  test('varPickerOptions 中对象字段的 varLabel 包含对象路径', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const options = vm.varPickerOptions
    const amountOpt = options.find(o => o.varCode === 'TaxRequest.amount')
    expect(amountOpt).toBeDefined()
    // makeRefLabel 生成 label 为 "金额" 或带前缀格式
    expect(amountOpt.varLabel).toMatch(/金额|TaxRequest/)
  })

  test('selectedVarPickerOptions 从页面模型字段中按引用去重汇总已选字段', async () => {
    const ComponentDef = {
      mixins: [varPickerMixin],
      data() {
        return {
          contentLoaded: true,
          selectedModelItems: [
            { _varId: 1, _refType: 'VARIABLE', varCode: 'legacyAge' },
            { varCode: 'TaxRequest.amount' },
            { _varId: 201, _refType: 'MODEL_OUTPUT' },
            { varCode: 'age' }
          ],
          selectedActionData: [
            { type: 'assign', target: 'income', value: '1' },
            { type: 'switch-block', matchVar: 'level', cases: [{ actions: [{ target: 'TaxRequest.amount' }] }] }
          ]
        }
      },
      methods: {
        collectSelectedVarItems() {
          return [
            ...this.selectedModelItems,
            ...this.collectActionDataVarItems(this.selectedActionData)
          ]
        }
      }
    }
    const vm = mountMixinVM(ComponentDef)
    await vm.loadProjectVars(1)

    expect(vm.selectedVarPickerOptions.map(o => o.varCode)).toEqual(['age', 'creditModel.score'])
  })

  // ─── 错误处理测试 ────────────────────────────────────────
  test('loadProjectVars 失败时 varsLoadError 为 true', async () => {
    // getDefinition 失败才会触发 varsLoadError（因为 listVariablesByProject 等使用了 .catch(() => [])）
    definitionApi.getDefinition.mockRejectedValue(new Error('network error'))
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.varsLoadError).toBe(true)
  })

  test('loadProjectVars 失败时 projectRefs 保持为空数组', async () => {
    // 同上，getDefinition 失败才会进入 catch 块
    definitionApi.getDefinition.mockRejectedValue(new Error('network error'))
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.projectRefs).toEqual([])
  })

  // ─── refreshProjectRefs 测试 ─────────────────────────────
  test('refreshProjectRefs 重新加载变量并更新 projectRefs', async () => {
    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    const initialCount = vm.projectRefs.length

    // 追加新变量（模拟 refresh 返回更多数据）
    variableApi.listVariablesByProject.mockResolvedValue([
      ...mockVars,
      { id: 4, varCode: 'balance', varLabel: '余额', varType: 'NUMBER', varSource: 'INPUT', scriptName: 'balance' }
    ])
    dataObjectApi.getVariableTree.mockResolvedValue(mockObjectTree)
    functionApi.listAllFunctionsByProject.mockResolvedValue([])
    modelApi.listAllModelsByProject.mockResolvedValue(mockModels)

    await vm.refreshProjectRefs()
    expect(vm.projectRefs.length).toBe(initialCount + 1)
    expect(vm.getVarByIdentity(4, 'VARIABLE')).toBeDefined()
  })

  // ─── 空数据边界测试 ─────────────────────────────────────
  test('空变量列表时仍保留可直接引用的外数模块字段', async () => {
    // beforeEach 已 mock getDefinition，此处只需覆盖返回空数组
    variableApi.listVariablesByProject.mockResolvedValue([])
    dataObjectApi.getVariableTree.mockResolvedValue([])
    modelApi.listAllModelsByProject.mockResolvedValue([])

    const vm = createMixinVM()
    await vm.loadProjectVars(1)
    expect(vm.projectRefs.filter(ref => ref.category === 'external')).toHaveLength(API_MODULE_FIELDS.length)
    expect(vm.inputVars).toEqual([])
  })
})
