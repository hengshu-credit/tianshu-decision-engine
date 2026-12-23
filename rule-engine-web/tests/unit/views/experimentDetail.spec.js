import GroupActionForm from '@/views/experiment/GroupActionForm.vue'
import ExperimentDetail from '@/views/experiment/ExperimentDetail.vue'
import { compileExperiment, listExperimentLogs, saveExperiment } from '@/api/experiment'
import * as governance from '@/api/governance'
import { listProjectDefinitions } from '@/api/definition'

const leaf = (code, value, label = code) => ({
  type: 'leaf',
  leftOperand: { kind: 'PATH', value: code, code, label, valueType: 'NUMBER' },
  operator: '>=',
  rightOperand: { kind: 'LITERAL', value, valueType: 'NUMBER' }
})

function createContext(overrides = {}) {
  const ctx = {
    rulesRequestId: 0,
    refsRequestId: 0,
    markConfigurationSaved: vi.fn(),
    skipUnchangedConfiguration: vi.fn(() => false),
    $set(target, key, value) { target[key] = value },
    $forceUpdate: vi.fn(),
    $message: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    $confirm: vi.fn().mockResolvedValue(),
    $router: { replace: vi.fn(), push: vi.fn() },
    $route: { params: {} },
    $refs: { form: { validate: cb => cb(true) } },
    projectRefs: [],
    projectVars: [],
    projectFunctions: [],
    projectLists: [],
    varPickerOptions: [],
    rulesForProject: [],
    ruleCatalogState: 'ready',
    ruleFieldMap: {},
    fieldValidationOptions: [],
    inputValidationConfigMap: {},
    nextUid: 1,
    logs: [],
    logTotal: 0,
    logLoading: false,
    logQuery: { pageNum: 1, pageSize: 10, requestKey: '', traceId: '', stage: '', groupCode: '', success: '' },
    saving: false,
    detailVersion: null,
    ...overrides
  }
  Object.keys(ExperimentDetail.methods).forEach(name => {
    ctx[name] = ExperimentDetail.methods[name].bind(ctx)
  })
  ctx.experimentGuideCards = overrides.experimentGuideCards || ExperimentDetail.data.call(ctx).experimentGuideCards
  ctx.requestKeyKinds = ExperimentDetail.data.call(ctx).requestKeyKinds
  ctx.form = overrides.form || ctx.emptyForm()
  Object.defineProperty(ctx, 'productionFormGroups', {
    get() { return ExperimentDetail.computed.productionFormGroups.call(ctx) }
  })
  Object.defineProperty(ctx, 'testFormGroups', {
    get() { return ExperimentDetail.computed.testFormGroups.call(ctx) }
  })
  Object.defineProperty(ctx, 'ratioTotal', {
    get() { return ExperimentDetail.computed.ratioTotal.call(ctx) }
  })
  Object.defineProperty(ctx, 'testRatioTotal', {
    get() { return ExperimentDetail.computed.testRatioTotal.call(ctx) }
  })
  Object.defineProperty(ctx, 'experimentInputFields', {
    get() { return ExperimentDetail.computed.experimentInputFields.call(ctx) }
  })
  Object.defineProperty(ctx, 'experimentOutputFields', {
    get() { return ExperimentDetail.computed.experimentOutputFields.call(ctx) }
  })
  return ctx
}

test('分流实验切换项目时丢弃较晚返回的旧规则目录', async () => {
  let oldResult
  listProjectDefinitions.mockImplementationOnce(() => new Promise(resolve => { oldResult = resolve }))
    .mockResolvedValueOnce({ data: { records: [{ id: 22, ruleCode: 'current', ruleName: '当前项目规则', modelType: 'SCRIPT', status: 1 }], total: 1 } })
  const ctx = createContext()
  const previous = ctx.loadRules(1)
  await ctx.loadRules(2)
  oldResult({ data: { records: [{ id: 11, ruleCode: 'old', ruleName: '旧项目规则', modelType: 'SCRIPT', status: 1 }], total: 1 } })
  await previous
  expect(ctx.rulesForProject.map(rule => rule.id)).toEqual([22])
})

describe('ExperimentDetail', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  test('迁移实验用目标 ID 查回草稿及第二页规则，保留固定版本绑定并排除无关草稿', async () => {
    const base = { scope: 'PROJECT', projectId: 7, modelType: 'FLOW', status: 0, publishedVersion: null }
    const draft = { ...base, id: 125, ruleCode: 'renamed_credit' }
    const live = { ...base, id: 126, ruleCode: 'live_credit', status: 1, publishedVersion: 2 }
    listProjectDefinitions.mockImplementation(async (_id, params) => {
      const rules = params.status === 1 ? [live] : [draft, { ...base, id: 127 }, live]
      return { data: { records: rules.slice(params.pageNum - 1, params.pageNum), total: rules.length } }
    })
    const ctx = createContext()
    ctx.form.groups = [{ ruleId: 125, ruleCode: 'old_code', versionMode: 'LATEST' },
      { ruleId: '126', ruleCode: 'gone', versionMode: 'FIXED', versionBindingId: '9007199254740997' }]
    await ctx.loadRules(7)
    expect(ctx.rulesForProject.map(rule => rule.id)).toEqual([125, 126])
    expect(ctx.form.groups[0].ruleCode).toBe('renamed_credit')
    expect(ctx.form.groups[1]).toMatchObject({ ruleId: 126, ruleCode: 'live_credit', versionMode: 'FIXED', versionBindingId: '9007199254740997' })
  })

  test('目录失败允许重试，且保留原绑定供重试后核对', async () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleId = 125
    listProjectDefinitions.mockRejectedValueOnce(new Error('读取失败'))
    await ctx.loadRules(7)
    expect(ctx.ruleCatalogState).toBe('error')
    expect(ctx.form.groups[0].ruleId).toBe(125)
    listProjectDefinitions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    await ctx.loadRules(7)
    expect(ctx.ruleCatalogState).toBe('ready')
  })

  test('全局实验优先查询已启用规则，仅在已有绑定缺失时读取同范围的历史候选', async () => {
    const active = { id: 8, ruleCode: 'GLOBAL_ACTIVE', projectId: 0, scope: 'GLOBAL', status: 1,
      modelType: 'SCRIPT', publishedVersion: 1 }
    const retired = { ...active, id: 9, ruleCode: 'GLOBAL_RETIRED', status: 0 }
    listProjectDefinitions.mockResolvedValueOnce({ data: [active] })
      .mockResolvedValueOnce({ data: [active, retired, { ...retired, id: 10 }] })
    const ctx = createContext()
    ctx.form.scope = 'GLOBAL'
    ctx.form.groups = [{ ruleId: 9 }]
    await ctx.loadRules(null)
    expect(listProjectDefinitions.mock.calls.map(([id, filters]) => [id, filters.scope, filters.status]))
      .toEqual([[0, 'GLOBAL', 1], [0, 'GLOBAL', undefined]])
    expect(ctx.rulesForProject.map(rule => [rule.id, rule.disabled])).toEqual([[8, false], [9, true]])
    expect(ctx.form.groups[0].ruleCode).toBe('GLOBAL_RETIRED')
  })

  test('全局实验的候选仅包含已发布的全局规则，并保留 ID 关联和字段元数据', async () => {
    const global = { id: 8, ruleCode: 'GLOBAL_RULE', projectId: 0, scope: 'GLOBAL', status: 1,
      publishedVersion: 2, modelType: 'SCRIPT', inputFieldsJson: [{ scriptName: 'age' }] }
    listProjectDefinitions.mockResolvedValueOnce({ data: { records: [
      global, { ...global, id: 9, projectId: 12, scope: 'PROJECT' },
      { ...global, id: 10, status: 0 }, { ...global, id: 11, publishedVersion: null },
    ], total: 4 } })
    const ctx = createContext()
    ctx.form.scope = 'GLOBAL'
    await ctx.loadRules(null)
    expect(listProjectDefinitions).toHaveBeenCalledWith(0, { pageNum: 1, pageSize: 200, status: 1, scope: 'GLOBAL' })
    expect(ctx.rulesForProject.map(rule => rule.id)).toEqual([8])
    expect(ctx.ruleFieldMap[8].input[0].scriptName).toBe('age')
  })

  test('新建实验只采用显式项目上下文，不默认第一个项目', async () => {
    const ctx = createContext({
      projects: [
        { id: 1, projectCode: 'FIRST' },
        { id: 9, projectCode: 'RISK' }
      ]
    })
    ctx.loadRules = vi.fn().mockResolvedValue()
    ctx.loadExperimentRefs = vi.fn().mockResolvedValue()

    expect(ctx.form.projectId).toBeNull()
    await ctx.applyProjectContext(9)

    expect(ctx.form.projectId).toBe(9)
    expect(ctx.form.projectCode).toBe('RISK')
    expect(ctx.loadRules).toHaveBeenCalledWith(9)
  })

  test('空跑组默认关闭外数，载入已明确开启的旧分组时保留配置', () => {
    const ctx = createContext()
    const group = ctx.newGroup('TEST', 'shadow', '测试', 0)
    expect(group.invokeExternalSource).toBe(0)
    expect(ctx.normalizeGroupForEdit({ ...group, invokeExternalSource: null }).invokeExternalSource).toBe(0)
    expect(ctx.normalizeGroupForEdit({ ...group, invokeExternalSource: 1 }).invokeExternalSource).toBe(1)
    expect(ctx.newGroup('CHAMPION', 'live', '生产', 100).invokeExternalSource).toBe(1)
  })

  test('允许调整冠军组类型，但保存前必须只有一个冠军组', () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleCode = 'rule_challenger'
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].trafficRatio = 40
    ctx.form.groups[0].groupType = 'CHALLENGER'
    ctx.form.groups.push(ctx.withUid(ctx.newGroup('CHAMPION', 'champion_2', '冠军组2', 60)))
    ctx.form.groups[1].ruleCode = 'rule_champion'
    ctx.form.groups[1].ruleId = 2

    expect(ctx.validateGroups()).toBe('')

    ctx.form.groups.push(ctx.withUid(ctx.newGroup('CHAMPION', 'champion_3', '冠军组3', 0)))
    ctx.form.groups[2].ruleCode = 'rule_champion_2'
    ctx.form.groups[2].ruleId = 3
    expect(ctx.validateGroups()).toBe('必须且只能配置一组冠军组')
  })

  test('随机分流保存时清空条件配置，避免和条件分流混用', () => {
    const ctx = createContext()
    ctx.form.routingMode = 'RATIO'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].conditionConfig.children[0] = leaf('amount', '1000')

    const groups = ctx.prepareGroupsForSave()

    expect(groups[0].conditionExpression).toBe('')
    expect(groups[0].conditionConfig).toBe('')
  })

  test('条件分流按左条件右动作保存完整条件树和兜底动作', () => {
    const ctx = createContext()
    ctx.form.routingMode = 'CONDITION'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].conditionConfig.children[0] = leaf('amount', '1000')
    ctx.addProductionFallback()
    ctx.productionFormGroups[1].ruleCode = 'fallback_rule'

    const groups = ctx.prepareGroupsForSave()

    expect(groups[0].conditionExpression).toBe('')
    expect(JSON.parse(groups[0].conditionConfig).children[0]).toMatchObject({
      operator: '>=', leftOperand: { value: 'amount' }, rightOperand: { value: '1000' },
    })
    expect(JSON.parse(groups[1].conditionConfig).fallback).toBe(true)
  })

  test('分流日志按当前实验 ID 查询', async () => {
    listExperimentLogs.mockResolvedValue({ data: { records: [{ requestKey: 'REQ001' }], total: 1 } })
    const ctx = createContext()
    ctx.form.id = 9
    ctx.logQuery.requestKey = 'REQ'
    ctx.logQuery.traceId = 'EXP0001'

    await ctx.loadLogs()

    expect(listExperimentLogs).toHaveBeenCalledWith({
      pageNum: 1, pageSize: 10, requestKey: 'REQ', traceId: 'EXP0001', experimentId: 9
    })
    expect(ctx.logs[0].requestKey).toBe('REQ001')
    expect(ctx.logTotal).toBe(1)
  })

  test('输入输出字段归集条件字段和执行规则字段', () => {
    const ctx = createContext({
      ruleFieldMap: {
        8: {
          input: [{ scriptName: 'age', fieldLabel: '年龄', fieldType: 'NUMBER' }],
          output: [{ scriptName: 'riskLevel', fieldLabel: '风险等级', fieldType: 'STRING' }]
        }
      }
    })
    ctx.form.routingMode = 'CONDITION'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].ruleId = 8
    ctx.form.groups[0].conditionConfig.children[0] = leaf('amount', '1000', '申请金额')

    expect(ctx.experimentInputFields.map(f => f.fieldName)).toEqual(['amount', 'age'])
    expect(ctx.experimentOutputFields.map(f => f.fieldName)).toEqual(['riskLevel'])
  })

  test('可选保存实验输入字段校验绑定', async () => {
    saveExperiment.mockResolvedValue({ data: { id: 12 } })
    const ctx = createContext({
      ruleFieldMap: { 8: { input: [{ scriptName: 'age', fieldLabel: '年龄', fieldType: 'NUMBER' }], output: [] } },
      fieldValidationOptions: [{ id: 11, validationName: '必填', validationType: 'REQUIRED' }],
    })
    ctx.form.projectId = 1
    ctx.form.experimentCode = 'EXP_VALIDATION'
    ctx.form.experimentName = '输入校验'
    ctx.form.groups[0].ruleId = 8
    ctx.form.groups[0].ruleCode = 'rule'
    ctx.form.groups[0].conditionConfig = null
    ctx.inputValidationConfigMap = { 'PATH:age': [11] }

    await ctx.handleSave()

    expect(JSON.parse(saveExperiment.mock.calls[0][0].inputValidationConfig)).toEqual({ 'PATH:age': [11] })
  })

  test('请求键使用统一表达式保存并归集引用字段', async () => {
    saveExperiment.mockResolvedValue({ data: { id: 12 } })
    const ctx = createContext()
    ctx.form.projectId = 1
    ctx.form.experimentCode = 'EXP_KEY'
    ctx.form.experimentName = '组合请求键'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].ruleId = 8
    ctx.form.groups[0].conditionConfig = null
    ctx.form.requestKeyOperand = {
      kind: 'CAST',
      targetType: 'STRING',
      operand: {
        kind: 'OPERATION',
        terms: [
          { operand: { kind: 'REFERENCE', refId: 8, refType: 'VARIABLE', code: 'customerId', label: '客户ID', valueType: 'STRING' } },
          { operator: '+', operand: { kind: 'LITERAL', value: '-RISK', valueType: 'STRING' } }
        ]
      }
    }

    expect(ctx.experimentInputFields.map(field => field.fieldName)).toContain('customerId')

    await ctx.handleSave()

    const payload = saveExperiment.mock.calls[0][0]
    expect(JSON.parse(payload.requestKeyPath)).toEqual(ctx.form.requestKeyOperand)
    expect(payload.requestKeyOperand).toBeUndefined()
  })

  test('新建保存后进入同一资源的草稿编辑页，发布前不进入审批', async () => {
    saveExperiment.mockResolvedValue({ data: { id: 12, resourceId: 23, status: 'EDITING' } })
    const ctx = createContext()
    expect(ctx.form.routingErrorPolicy).toBe('PAUSE')
    ctx.form.routingErrorPolicy = 'FALLBACK'
    ctx.form.projectId = 1
    ctx.form.experimentCode = 'EXP_A'
    ctx.form.experimentName = '实验A'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].ruleId = 8
    ctx.form.groups[0].conditionConfig = null

    await ctx.handleSave()

    expect(saveExperiment.mock.calls[0][0].routingErrorPolicy).toBe('FALLBACK')
    expect(ctx.$router.push).not.toHaveBeenCalled()
    expect(ctx.$router.replace).toHaveBeenCalledWith('/experiment/detail/23')
    expect(ctx.form.id).toBe(23)
    expect(ctx.$message.success).toHaveBeenCalledWith(expect.stringContaining('草稿已保存'))
  })

  test('项目规则列表直接使用 ID 键控的输入输出元数据', async () => {
    listProjectDefinitions.mockResolvedValue({ data: { records: [{
      id: 8,
      projectId: 1,
      scope: 'PROJECT',
      ruleCode: 'score_card',
      modelType: 'SCORE',
      status: 1,
      inputFieldsJson: [{ scriptName: 'CREDIT_AMOUNT' }],
      outputFieldsJson: [{ scriptName: 'score' }]
    }] } })
    const ctx = createContext()
    ctx.form.groups = [{ ruleId: 8, ruleCode: 'old_name' }, { ruleId: null, ruleCode: 'score_card' }]

    await ctx.loadRules(1)

    expect(listProjectDefinitions).toHaveBeenCalledWith(1, { pageNum: 1, pageSize: 200 })
    expect(ctx.form.groups[0]).toEqual({ ruleId: 8, ruleCode: 'score_card' })
    expect(ctx.form.groups[1]).toEqual({ ruleId: null, ruleCode: 'score_card' })
    expect(ctx.ruleFieldMap[8].input[0].scriptName).toBe('CREDIT_AMOUNT')
    expect(ctx.ruleFieldMap[8].output[0].scriptName).toBe('score')
  })

  test('切换项目会同时清空实验组规则 ID 和编码快照', () => {
    const ctx = createContext({ projects: [{ id: 2, projectCode: 'P2' }] })
    ctx.form.groups[0].ruleId = 8
    ctx.form.groups[0].ruleCode = 'score_card'
    ctx.loadRules = vi.fn()
    ctx.loadExperimentRefs = vi.fn()

    ctx.onProjectChange(2)

    expect(ctx.form.groups[0].ruleId).toBeNull()
    expect(ctx.form.groups[0].ruleCode).toBe('')
  })

  test('experimentGuideCards 解释冠军挑战和空跑测试', () => {
    const ctx = createContext()

    expect(ctx.experimentGuideCards.map(item => item.label)).toEqual([
      '冠军组',
      '挑战组',
      '空跑测试'
    ])
    expect(ctx.experimentGuideCards[2].detail).toContain('不影响生产结果')
  })
})


describe('分流实验详情操作', () => {
  let ctx, preflight, submit
  beforeEach(() => {
    vi.clearAllMocks()
    ctx = createContext({
      rulesForProject: [{ id: '9007199254740993', ruleName: '规则' }],
      workspaceDraft: { id: 23, action: 'UPDATE', status: 'EDITING', snapshotDigest: 'draft-a' },
      configurationFingerprint: 'local-a',
      productionProjectId: 4,
    })
    Object.assign(ctx.form, { id: 42, projectId: 4, experimentName: '实验' })
    ctx.form.groups[0].ruleId = '9007199254740993'
    preflight = vi.spyOn(governance, 'preflightGovernanceRequest').mockResolvedValue({ data: { valid: true } })
    submit = vi.spyOn(governance, 'submitGovernanceRequest').mockResolvedValue({ data: {} })
  })
  afterEach(() => vi.restoreAllMocks())

  test('送审后从审批页返回会重新读取生效实验，保留仍在编辑的内容', async () => {
    ctx.submitted = true
    ctx.loadDetail = vi.fn()
    ctx.configurationHasUnsavedChanges = true
    await ExperimentDetail.activated.call(ctx)
    expect(ctx.loadDetail).not.toHaveBeenCalled()
    ctx.configurationHasUnsavedChanges = false
    await ExperimentDetail.activated.call(ctx)
    expect(ctx.loadDetail).toHaveBeenCalledTimes(1)
    expect(ctx.submitted).toBe(false)
    expect(ctx.refreshing).toBe(false)
  })

  test('检查和编译拒绝无效的总比例，不触发草稿写入', async () => {
    ctx.form.groups[0].trafficRatio = 99
    await ctx.handleCheck()
    await ctx.handleCompile()
    expect(ctx.$message.error).toHaveBeenCalledWith(expect.stringContaining('100%'))
    expect(compileExperiment).not.toHaveBeenCalled()
    expect(saveExperiment).not.toHaveBeenCalled()
  })

  test('编译和保存共用当前配置，丢弃配置变化前发出的编译结果', async () => {
    compileExperiment.mockImplementationOnce(async () => {
      ctx.configurationFingerprint = 'local-b'
      return { data: [{ groupCode: 'champion', ruleVersion: 1 }] }
    })
    await ctx.handleCompile()
    expect(compileExperiment).toHaveBeenCalledWith(ctx.experimentPayload())
    expect(compileExperiment.mock.calls[0][0].groups[0].ruleId).toBe('9007199254740993')
    expect(ctx.$message.error).toHaveBeenCalledWith(expect.stringContaining('重新编译'))
    expect(ctx.compileVisible).toBeFalsy()
    expect(saveExperiment).not.toHaveBeenCalled()
  })

  test('发布只提交已预检的当前草稿及其摘要，阻止重复提交', async () => {
    ctx.configurationHasUnsavedChanges = true
    await ctx.handlePublish()
    expect(preflight).not.toHaveBeenCalled()
    ctx.configurationHasUnsavedChanges = false
    preflight.mockResolvedValueOnce({ data: { valid: false, errors: [{ message: '依赖未发布' }] } })
    await ctx.handlePublish()
    expect(ctx.$message.error).toHaveBeenCalledWith('依赖未发布')
    expect(submit).not.toHaveBeenCalled()
    ctx.$confirm.mockRejectedValueOnce('cancel')
    await ctx.handlePublish()
    expect(submit).not.toHaveBeenCalled()
    await ctx.handlePublish()
    await ctx.handlePublish()
    expect(preflight).toHaveBeenCalledWith(23)
    expect(submit).toHaveBeenCalledTimes(1)
    expect(submit).toHaveBeenCalledWith(23, '提交分流实验发布审批', 'draft-a')
  })

  test('审批中的申请禁止直接改写，未修改的可执行版本按快照 ID 打开离线测试', async () => {
    Object.defineProperty(ctx, 'versionLocked', { get() { return ExperimentDetail.computed.versionLocked.call(ctx) } })
    ctx.detailVersion = { group: 'REVISION', row: { id: '9007199254740997', status: 'PENDING' }, editable: false, testable: false }
    expect(ctx.versionLocked).toBe(true)
    await ctx.handleSave()
    await ctx.handlePublish()
    await ctx.handleTest()
    expect(saveExperiment).not.toHaveBeenCalled()
    expect(preflight).not.toHaveBeenCalled()
    expect(ctx.$router.push).not.toHaveBeenCalled()
    ctx.detailVersion = { group: 'VERSION', row: { id: '9007199254740997' }, testable: true }
    expect(ctx.versionLocked).toBe(false)
    await ctx.handleTest()
    expect(ctx.$router.push).toHaveBeenCalledWith({ path: '/test', query: {
      targetId: 42, projectId: 4, targetType: 'EXPERIMENT', mode: 'OFFLINE', versionId: '9007199254740997',
    } })
  })
})

describe('ExperimentDetail — 从旧列表迁移的分组行为', () => {
  beforeEach(() => vi.clearAllMocks())
  test('handleSave posts groups with sort order after validation', async () => {
    saveExperiment.mockResolvedValue({ data: {} })
    const ctx = createContext()
    ctx.form.projectId = 1
    ctx.form.experimentCode = 'EXP_A'
    ctx.form.experimentName = '实验A'
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].conditionConfig = null

    await ctx.handleSave()

    expect(saveExperiment).toHaveBeenCalled()
    expect(saveExperiment.mock.calls[0][0].groups[0].sortOrder).toBe(0)
  })

  test('experiment group keeps stable rule ID and code snapshot', () => {
    const ctx = createContext()
    const group = ctx.newGroup('TEST', 'test_1', '测试组1', 0)

    expect(group.ruleId).toBeNull()

    GroupActionForm.methods.onRuleSelect.call({ row: group }, { id: 21, ruleCode: 'score_rule' })

    expect(group.ruleId).toBe(21)
    expect(group.ruleCode).toBe('score_rule')
  })

  test('loadRules requests enabled project and linked global rules with field metadata', async () => {
    listProjectDefinitions.mockResolvedValue({ data: { records: [{ id: 11, ruleCode: 'rule_a', modelType: 'FLOW', inputFieldsJson: [{ scriptName: 'amount' }] }] } })
    const ctx = createContext()

    await ctx.loadRules(7)

    expect(listProjectDefinitions).toHaveBeenCalledWith(7, { pageNum: 1, pageSize: 200, status: 1 })
    expect(ctx.rulesForProject[0].id).toBe(11)
    expect(ctx.rulesForProject[0].ruleCode).toBe('rule_a')
    expect(ctx.rulesForProject[0].inputFields[0].scriptName).toBe('amount')
  })

  test('prepareGroupsForSave serializes visual conditions and fallback markers', () => {
    const ctx = createContext()
    ctx.form.routingMode = 'CONDITION'
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].conditionConfig.children[0] = leaf('amount', '1000')
    ctx.addProductionFallback()
    ctx.productionFormGroups[1].ruleCode = 'fallback_rule'

    const groups = ctx.prepareGroupsForSave()

    expect(groups[0].conditionExpression).toBe('')
    expect(JSON.parse(groups[0].conditionConfig).children[0]).toMatchObject({
      operator: '>=', leftOperand: { value: 'amount' }, rightOperand: { value: '1000' },
    })
    expect(JSON.parse(groups[0].conditionConfig).children[0].leftOperand.value).toBe('amount')
    expect(groups[1].conditionExpression).toBe('')
    expect(JSON.parse(groups[1].conditionConfig).fallback).toBe(true)
  })

  test('validateGroups requires fallback for visual condition routing', () => {
    const ctx = createContext()
    ctx.form.routingMode = 'CONDITION'
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].conditionConfig.children[0] = { ...leaf('amount', '100'), operator: '>' }

    expect(ctx.validateGroups()).toBe('冠军挑战条件分流必须配置兜底动作')
  })

  test('validateGroups allows independent condition routing with fallback actions', () => {
    const ctx = createContext()
    ctx.form.routingMode = 'CONDITION'
    ctx.form.testRoutingMode = 'CONDITION'
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].trafficRatio = 10
    ctx.form.groups[0].conditionConfig.children[0] = leaf('amount', '1000')
    ctx.addProductionFallback()
    ctx.productionFormGroups[1].ruleId = 2
    ctx.productionFormGroups[1].ruleCode = 'fallback_rule'
    ctx.form.groups.push(ctx.newGroup('TEST', 'test_1', '测试组1', 0))
    ctx.testFormGroups[0].ruleId = 3
    ctx.testFormGroups[0].ruleCode = 'test_rule_1'
    ctx.testFormGroups[0].conditionConfig.children[0] = leaf('score', '80')
    ctx.addTestFallback()
    ctx.testFormGroups[1].ruleId = 4
    ctx.testFormGroups[1].ruleCode = 'test_fallback_rule'

    expect(ctx.validateGroups()).toBe('')
  })

  test('validateGroups checks test ratio separately from production ratio', () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.testRoutingMode = 'RATIO'
    ctx.form.groups.push(ctx.newGroup('TEST', 'test_1', '测试组1', 60))
    ctx.form.groups[1].ruleId = 2
    ctx.form.groups[1].ruleCode = 'test_rule_1'
    ctx.form.groups.push(ctx.newGroup('TEST', 'test_2', '测试组2', 30))
    ctx.form.groups[2].ruleId = 3
    ctx.form.groups[2].ruleCode = 'test_rule_2'

    expect(ctx.validateGroups()).toBe('测试组随机分流比例之和必须为100%')
  })

  test('validateGroups rejects multiple champion groups after type edits', () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups.push(ctx.newGroup('CHAMPION', 'champion_2', '冠军组2', 0))
    ctx.form.groups[1].ruleId = 2
    ctx.form.groups[1].ruleCode = 'champion_rule_2'

    expect(ctx.validateGroups()).toBe('必须且只能配置一组冠军组')
  })

  test('validateGroups allows one champion and multiple challengers when ratio totals 100', () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].trafficRatio = 70
    ctx.form.groups.push(ctx.newGroup('CHALLENGER', 'challenger_1', '挑战组1', 30))
    ctx.form.groups[1].ruleId = 2
    ctx.form.groups[1].ruleCode = 'challenger_rule'

    expect(ctx.validateGroups()).toBe('')
  })

  test('validateGroups rejects production ratio that is not 100 percent', () => {
    const ctx = createContext()
    ctx.form.groups[0].ruleId = 1
    ctx.form.groups[0].ruleCode = 'champion_rule'
    ctx.form.groups[0].trafficRatio = 80
    ctx.form.groups.push(ctx.newGroup('CHALLENGER', 'challenger_1', '挑战组1', 10))
    ctx.form.groups[1].ruleId = 2
    ctx.form.groups[1].ruleCode = 'challenger_rule'

    expect(ctx.validateGroups()).toBe('冠军组和挑战组随机分流比例之和必须为100%')
  })
})
