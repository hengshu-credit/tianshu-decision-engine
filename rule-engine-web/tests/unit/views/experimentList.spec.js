import ExperimentList from '@/views/experiment/ExperimentList.vue'
import experimentListTemplate from '@/views/experiment/ExperimentList.vue?raw'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import { shallowMount, flushPromises } from '@test-utils'
import RuleTest from '@/views/test/RuleTest.vue'
import ruleTemplate from '@/views/test/RuleTest.vue?raw'
import ExperimentRunResult from '@/views/test/ExperimentRunResult.vue'
import resultTemplate from '@/views/test/ExperimentRunResult.vue?raw'
import { stringifyExactJson } from '@/utils/exactJson'
import { getTestRunSchema, executeTestRun } from '@/api/testRuns'
import { getExperiment, executeExperiment, listExperiments } from '@/api/experiment'
vi.mock('@/api/testRuns', () => ({
  getTestRunSchema: vi.fn(), executeTestRun: vi.fn(), submitTestRun: vi.fn(), getTestRun: vi.fn(),
  reviewTestRun: vi.fn(), listTestRuns: vi.fn(), cancelTestRun: vi.fn(), testRunTemplate: vi.fn(),
  parseTestRunFile: vi.fn(), testRunHistory: vi.fn(), downloadTestRun: vi.fn(),
}))
let page
const toJson = value => JSON.parse(stringifyExactJson(value))
const response = () => ({ data: { results: [{ success: true }], responseJson: '{"success":true}', experimentResult: { tags: ['champion'] } } })
const schema = (inputs, sampleParams = {}) => ({ data: { executionIdentity: { sourceType: 'LATEST' }, inputs, sampleParams } })

function openPage(fields = [], sample, query = {}) {
  getExperiment.mockResolvedValue({ data: { id: 9, projectId: 4, experimentName: '风险实验' } })
  getTestRunSchema.mockResolvedValue(schema(fields, sample))
  executeTestRun.mockResolvedValue(response())
  page = shallowMount(RuleTest, { mocks: {
    $route: { path: '/test', query: { targetType: 'EXPERIMENT', targetId: '9', projectId: '4', ...query } },
    $message: { error: vi.fn(), warning: vi.fn() },
  } })
  return page.vm
}

afterEach(() => {
  expect(executeExperiment).not.toHaveBeenCalled()
  page?.unmount()
  page = null
  vi.resetAllMocks()
})

function createContext(overrides = {}) {
  const ctx = {
    form: { groups: [] },
    query: { pageNum: 1, pageSize: 10, projectId: '', status: '', keyword: '' },
    experiments: [],
    total: 0,
    loading: false,
    rulesForProject: [],
    $message: { success: vi.fn(), error: vi.fn() },
    $refs: { form: { validate: cb => cb(true) } },
    $set(target, key, value) { target[key] = value },
    ...overrides
  }
  Object.keys(ExperimentList.methods).forEach(name => {
    ctx[name] = ExperimentList.methods[name].bind(ctx)
  })
  return ctx
}

function deferred() {
  let resolve
  const promise = new Promise((done) => { resolve = done })
  return { promise, resolve }
}

describe('ExperimentList', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  test('uses project code and name fuzzy filters for list queries', () => {
    const context = {}
    Object.keys(ExperimentList.methods).forEach(name => {
      context[name] = ExperimentList.methods[name].bind(context)
    })
    const query = ExperimentList.data.call(context).query

    expect(ExperimentList.components.ProjectFilterSelect).toBe(ProjectFilterSelect)
    expect(query).toEqual(expect.objectContaining({ projectCode: '', projectName: '' }))
    expect(query.projectId).toBe('')
  })

  test('验证执行以实验、版本和项目 ID 进入规则测试，不携带实验编码和业务参数', () => {
    const push = vi.fn()
    const ctx = createContext({ $router: { push } })
    ctx.handleTest({ id: '9007199254740993', projectId: 8, experimentCode: 'NEW_CODE' })
    expect(push).toHaveBeenCalledWith({ path: '/test', query: {
      targetType: 'EXPERIMENT', targetId: '9007199254740993', projectId: 8, mode: 'OFFLINE',
    } })
    ctx.handleTest({ id: 9, projectId: 8 }, { versionMode: 'FIXED', versionId: '9007199254740994' })
    expect(push.mock.lastCall[0].query.versionId).toBe('9007199254740994')
    expect(experimentListTemplate).toContain('>验证执行</el-button')
    expect(experimentListTemplate).not.toContain('executeExperiment')
    for (const label of ['输入状态提示','表单填写','JSON 编辑','分流上下文','重新加载字段','inputLoadError']) expect(ruleTemplate).toContain(label)
    for (const label of ['原始执行结果','overflow: auto','overflow-wrap: anywhere','max-width: 100%']) expect(resultTemplate).toContain(label)
  })

  test('分流枚举控件优先于基础类型，表单执行保持数值和布尔类型', async () => {
    const vm = openPage([{ scriptName: 'amount', valueType: 'NUMBER', validValues: ['12.5','7'] },
      { scriptName: 'years', valueType: 'INTEGER', validValues: ['7'] },
      { scriptName: 'active', valueType: 'BOOLEAN', validValues: ['false','1'] },
      { scriptName: 'day', valueType: 'DATE', validValues: ['2026-08-04'] }])
    await flushPromises()
    expect(ruleTemplate.indexOf('v-if="p.options?.length"')).toBeGreaterThan(-1)
    expect(ruleTemplate.indexOf('v-if="p.options?.length"')).toBeLessThan(ruleTemplate.indexOf("p.type === 'BOOLEAN'"))
    for (const p of vm.params) p.value = p.options[0].optionValue
    expect(toJson(vm.buildParamMap())).toEqual({ amount: 12.5, years: 7, active: false, day: '2026-08-04' })
    expect(vm.params[2].options[1].optionValue).toBe(true)
  })

  test('项目上下文限定实验列表并传递给新建页面', async () => {
    const push = vi.fn()
    const ctx = createContext({ $router: { push }, contextProjectId: 9 })
    ctx.query.projectId = 9
    listExperiments.mockResolvedValue({ data: { records: [], total: 0 } })

    await ctx.loadExperiments()
    await ctx.handleCreate()

    expect(listExperiments).toHaveBeenCalledWith(
      expect.objectContaining({ projectId: 9 })
    )
    expect(push).toHaveBeenCalledWith({
      path: '/experiment/new',
      query: { projectId: 9 }
    })
  })

  test('loadExperiments removes blank query params', async () => {
    listExperiments.mockResolvedValue({ data: { records: [{ experimentCode: 'EXP_A' }], total: 1 } })
    const ctx = createContext()

    await ctx.loadExperiments()

    expect(listExperiments).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    expect(ctx.experiments[0].experimentCode).toBe('EXP_A')
  })

  test('离线分流带入指定追踪号和进件时间，按实验和版本 ID 执行', async () => {
    getTestRunSchema.mockResolvedValueOnce({ data: { inputs: [], executionIdentity: { sourceType: 'VERSION', sourceId: '9007199254740993' } } })
    const vm = openPage([], {}, { versionId: '9007199254740993' })
    await flushPromises()
    vm.inputMode = 'json'
    vm.paramsJson = '{"trace_id":"REQ001","create_time":"2026-07-01 10:00:00","requestId":"REQ001","amount":100}'
    await vm.handleExecute()
    expect(toJson(executeTestRun.mock.lastCall[0].request)).toEqual({
      mode: 'OFFLINE', targetId: 9, targetType: 'EXPERIMENT', projectId: 4, batch: false, versionId: '9007199254740993',
      rows: [{ trace_id: 'REQ001', create_time: '2026-07-01 10:00:00', requestId: 'REQ001', amount: 100 }],
    })
    expect(vm.runRecord.experimentResult.tags).toEqual(['champion'])
  })

  test('加载分流字段前不可执行，加载后保持嵌套结构和 Schema 样例', async () => {
    const pending = deferred()
    getTestRunSchema.mockReturnValueOnce(pending.promise)
    const vm = openPage()
    await flushPromises()
    expect(vm.inputLoadState).toBe('LOADING')
    expect(vm.canExecuteRun).toBe(false)
    pending.resolve(schema([{ scriptName: 'profile.age', valueType: 'INTEGER' }, { scriptName: 'profile.active', valueType: 'BOOLEAN' }],
      { profile: { age: 36, active: true } }))
    await flushPromises()
    expect(getTestRunSchema).toHaveBeenCalledWith(expect.objectContaining({ targetType: 'EXPERIMENT', targetId: 9, mode: 'OFFLINE', projectId: 4 }))
    expect(vm.inputLoadState).toBe('READY')
    expect(vm.canExecuteRun).toBe(true)
    expect(vm.params.map(param => param.key)).toEqual(['profile.age', 'profile.active'])
    expect(toJson(vm.buildParamMap())).toEqual({ profile: { age: 36, active: true } })
  })

  test('高级 JSON 模式提交已编辑的年龄，不使用初始样例', async () => {
    const vm = openPage([{ scriptName: 'profile.age', valueType: 'INTEGER' }], { profile: { age: 36 } })
    await flushPromises()
    expect(vm.inputMode).toBe('form')
    vm.switchInputMode('json')
    vm.paramsJson = '{"profile":{"age":37}}'
    await vm.handleExecute()
    expect(vm.inputMode).toBe('json')
    expect(toJson(executeTestRun.mock.lastCall[0].request.rows[0]).profile).toEqual({ age: 37 })
  })

  test('分流字段加载中不能发请求', async () => {
    const pending = deferred()
    getTestRunSchema.mockReturnValueOnce(pending.promise)
    const vm = openPage()
    await flushPromises()
    await vm.handleExecute()
    expect(vm.inputLoadState).toBe('LOADING')
    expect(executeTestRun).not.toHaveBeenCalled()
    pending.resolve(schema([]))
    await flushPromises()
  })

  test('未提供样例按业务字段类型提供默认值，离线外部来源保持空值', async () => {
    const vm = openPage(['NUMBER','BOOLEAN','ARRAY','OBJECT','STRING','NUMBER'].map((valueType, i) => ({
      scriptName: 'credit.' + ['score','approved','tags','meta','note','dbScore'][i], valueType, sourceType: i === 5 ? 'DB' : 'INPUT',
    })))
    await flushPromises()
    expect(vm.inputLoadState).toBe('READY')
    const expected = { credit: { score: 0, approved: false, tags: [], meta: {}, note: '', dbScore: null } }
    expect(toJson(vm.buildParamMap())).toEqual(expected)
    vm.switchInputMode('json')
    expect(JSON.parse(vm.paramsJson)).toEqual(expected)
  })

  test('分流字段缺少路径时保留可读提示及 JSON 编辑入口', async () => {
    const vm = openPage([{ refId: 1, valueType: 'NUMBER' }])
    await flushPromises()
    expect(vm.inputLoadState).toBe('EMPTY')
    expect(vm.inputMode).toBe('json')
    expect(vm.params).toEqual([])
    expect(vm.paramsJson).toBe('{}')
    expect(vm.inputLoadWarnings.join(' ')).toContain('无法生成字段化入参')
  })

  test('Schema 初始化失败显示原因并禁止执行', async () => {
    getTestRunSchema.mockRejectedValueOnce({ response: { data: { message: '找不到有效规则，无法建立执行上下文' } } })
    const vm = openPage()
    await flushPromises()
    await vm.handleExecute()
    expect(vm.inputLoadState).toBe('ERROR')
    expect(vm.canExecuteRun).toBe(false)
    expect(vm.inputLoadError).toContain('找不到有效规则')
    expect(vm.inputLoadWarnings).toEqual([])
    expect(executeTestRun).not.toHaveBeenCalled()
  })

  test('表单与 JSON 保持嵌套字段，错误 JSON 保留错误说明并阻止执行', async () => {
    const vm = openPage([{ scriptName: 'profile.age', valueType: 'INTEGER' }, { scriptName: 'profile.active', valueType: 'BOOLEAN' }],
      { profile: { age: 36, active: true } })
    await flushPromises()
    vm.switchInputMode('json')
    expect(JSON.parse(vm.paramsJson)).toEqual({ profile: { age: 36, active: true } })
    vm.paramsJson = '{"profile":{"age":37,"active":false}}'
    vm.switchInputMode('form')
    expect(toJson(vm.buildParamMap())).toEqual({ profile: { age: 37, active: false } })
    vm.switchInputMode('json')
    vm.paramsJson = '{invalid json'
    await vm.handleExecute()
    expect(vm.inputJsonError).toContain('JSON 格式错误')
    expect(executeTestRun).not.toHaveBeenCalled()
  })

  test('JSON 数组字段不能提供对象，继续保留 JSON 编辑状态', async () => {
    const vm = openPage([{ scriptName: 'profile.tags', valueType: 'ARRAY' }])
    await flushPromises()
    vm.switchInputMode('json')
    vm.paramsJson = '{"profile":{"tags":{"not":"an array"}}}'
    vm.switchInputMode('form')
    await vm.handleExecute()
    expect(vm.inputMode).toBe('json')
    expect(vm.inputJsonError).toContain('JSON 数组')
    expect(executeTestRun).not.toHaveBeenCalled()
  })

  test('从 JSON 移除字段后表单执行不能带入原值', async () => {
    const vm = openPage([{ scriptName: 'profile.age', valueType: 'INTEGER' }, { scriptName: 'profile.note' }],
      { profile: { age: 36, note: 'stale' } })
    await flushPromises()
    vm.switchInputMode('json')
    vm.paramsJson = '{"profile":{"age":37}}'
    vm.switchInputMode('form')
    await vm.handleExecute()
    expect(toJson(vm.buildParamMap())).toEqual({ profile: { age: 37 } })
    expect(toJson(executeTestRun.mock.lastCall[0].request.rows[0]).profile).toEqual({ age: 37 })
  })

  test('表单保持上下文并阻止并发重复提交', async () => {
    const vm = openPage([{ scriptName: 'profile.age', valueType: 'INTEGER' }], { profile: { age: 36 } })
    await flushPromises()
    const pending = deferred()
    executeTestRun.mockReturnValueOnce(pending.promise)
    const first = vm.handleExecute()
    await vm.handleExecute()
    expect(executeTestRun).toHaveBeenCalledTimes(1)
    expect(toJson(executeTestRun.mock.lastCall[0].request.rows[0])).toEqual({ profile: { age: 36 }, trace_id: expect.any(String), create_time: expect.any(String) })
    pending.resolve(response())
    await first
    expect(vm.runRecord.experimentResult.tags).toEqual(['champion'])
  })

  test('数组表单保持复杂值，非法 JSON 不发起执行', async () => {
    const vm = openPage([{ scriptName: 'profile.tags', valueType: 'ARRAY' }])
    await flushPromises()
    vm.params[0].value = '["new","priority"]'
    await vm.handleExecute()
    expect(toJson(executeTestRun.mock.lastCall[0].request.rows[0]).profile).toEqual({ tags: ['new','priority'] })
    vm.params[0].value = '{invalid json'
    await vm.handleExecute()
    expect(vm.complexFieldError(vm.params[0])).toContain('JSON 格式错误')
    expect(executeTestRun).toHaveBeenCalledTimes(1)
  })

  test('复杂字段独立保留原文和错误，全部修正后才允许切换和执行', async () => {
    const vm = openPage([{ scriptName: 'profile.tags', valueType: 'ARRAY' }, { scriptName: 'profile.meta', valueType: 'OBJECT' }])
    await flushPromises()
    vm.params[0].value = '["unfinished"'
    expect(vm.complexFieldError(vm.params[0])).toContain('JSON 格式错误')
    vm.params[1].value = '{"level":"A"}'
    expect(vm.params[1].value).toBe('{"level":"A"}')
    expect(vm.params[0].value).toBe('["unfinished"')
    expect(vm.complexFieldError(vm.params[0])).toContain('JSON 格式错误')
    expect(vm.complexFieldError(vm.params[1])).toBe('')
    vm.switchInputMode('json')
    await vm.handleExecute()
    expect(vm.inputMode).toBe('form')
    expect(executeTestRun).not.toHaveBeenCalled()
    vm.params[0].value = '["complete"]'
    expect(vm.complexFieldError(vm.params[0])).toBe('')
    vm.switchInputMode('json')
    expect(vm.inputMode).toBe('json')
    expect(JSON.parse(vm.paramsJson)).toEqual({ profile: { tags: ['complete'], meta: { level: 'A' } } })
  })

  test('退出测试页时废弃在途执行的回调', async () => {
    const vm = openPage()
    await flushPromises()
    const pending = deferred()
    executeTestRun.mockReturnValueOnce(pending.promise)
    const executing = vm.handleExecute()
    vm.suspendRun()
    pending.resolve(response())
    await executing
    expect(vm.workspaceActive).toBe(false)
    expect(vm.result).toBeNull()
    expect(vm.executing).toBe(false)
  })

  test('切换分流实验后迟到的响应不得覆盖新目标', async () => {
    const vm = openPage()
    await flushPromises()
    const pending = deferred()
    executeTestRun.mockReturnValueOnce(pending.promise)
    const executing = vm.handleExecute()
    getTestRunSchema.mockResolvedValueOnce(schema([{ scriptName: 'session.version' }], { session: { version: 'B' } }))
    const target = { id: 10, experimentName: '实验 B', projectId: 4 }
    vm.rules = [target]
    vm.selectedRuleId = 10
    await vm.onRuleChange()
    pending.resolve(response())
    await executing
    expect(vm.selectedRule).toEqual(target)
    expect(toJson(vm.buildParamMap())).toEqual({ session: { version: 'B' } })
    expect(vm.result).toBeNull()
  })

  test('跨项目分流链接不能带入其他项目目标或发起试跑', async () => {
    const vm = openPage([], {}, { projectId: '7' })
    await flushPromises()
    expect(vm.runError).toContain('项目不一致')
    expect(vm.selectedRuleId).toBeNull()
    expect(vm.canExecuteRun).toBe(false)
    expect(getTestRunSchema).not.toHaveBeenCalled()
    expect(executeTestRun).not.toHaveBeenCalled()
  })

  test('分流链接项目或版本不匹配时禁用执行，不重试旧生产接口', async () => {
    const vm = openPage([], {}, { versionId: '999' })
    await flushPromises()
    expect(vm.inputLoadState).toBe('ERROR')
    expect(vm.canExecuteRun).toBe(false)
    expect(vm.inputLoadError).toContain('版本不一致')
    expect(executeTestRun).not.toHaveBeenCalled()
  })

  test('buildExecutionResultSummary distinguishes overall success, production outcomes, and test group outcomes', () => {
    const ctx = ExperimentRunResult.methods

    expect(ctx.buildExecutionResultSummary).toBeTypeOf('function')
    expect(ctx.buildExecutionResultSummary({
      success: true,
      productionGroup: { groupCode: 'champion', skipped: false, success: true },
      testGroups: [
        { groupCode: 'test_hit', matched: true, skipped: false, success: true },
        { groupCode: 'test_skipped', matched: false, skipped: true, success: true },
        { groupCode: 'test_failed', matched: true, skipped: false, success: false, errorMessage: 'rule failed' }
      ]
    })).toEqual({
      overall: { status: 'SUCCESS' },
      groups: [
        { groupCode: 'champion', stage: 'PRODUCTION', status: 'SUCCESS' },
        { groupCode: 'test_hit', stage: 'TEST', status: 'MATCHED' },
        { groupCode: 'test_skipped', stage: 'TEST', status: 'SKIPPED' },
        { groupCode: 'test_failed', stage: 'TEST', status: 'FAILED', errorMessage: 'rule failed' }
      ]
    })
    expect(ctx.buildExecutionResultSummary({
      success: false,
      errorMessage: 'production failed',
      productionGroup: { groupCode: 'champion', skipped: false, success: false, errorMessage: 'production failed' },
      testGroups: []
    })).toEqual({
      overall: { status: 'FAILED', errorMessage: 'production failed' },
      groups: [{ groupCode: 'champion', stage: 'PRODUCTION', status: 'FAILED', errorMessage: 'production failed' }]
    })
    expect(ctx.buildExecutionResultSummary({
      success: true,
      productionGroup: { groupCode: 'champion', skipped: true, success: true },
      testGroups: []
    })).toEqual({
      overall: { status: 'SUCCESS' },
      groups: [{ groupCode: 'champion', stage: 'PRODUCTION', status: 'SKIPPED' }]
    })
  })

  test('分组摘要保留实际命中原因、版本和零值输出，避免只在原始JSON中解释', () => {
    const ctx = ExperimentRunResult.methods
    const result = ctx.buildExecutionResultSummary({ success: true, productionGroup: { groupCode: 'champion', success: true,
      ruleCode: 'Stable_Rule', ruleVersion: 3, revisionId: '9007199254740993', routeReason: '比例分流命中桶位: 12.34', result: 0 } })
    expect(result.groups[0]).toMatchObject({ ruleCode: 'Stable_Rule', ruleVersion: 3, revisionId: '9007199254740993', routeReason: '比例分流命中桶位: 12.34', result: 0 })
    expect(ctx.groupResultPreview(false)).toBe('false')
    expect(ctx.groupResultPreview(0)).toBe('0')
    expect(ctx.groupResultPreview('x'.repeat(3000))).toContain('完整内容请展开原始执行结果')
  })
})
