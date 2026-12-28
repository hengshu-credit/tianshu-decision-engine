import { shallowMount, flushPromises } from '@test-utils'
import { nextTick } from 'vue'
import RuleTest from '@/views/test/RuleTest.vue'
import BatchTestInput from '@/views/test/BatchTestInput.vue'
import TestHistoryPicker from '@/views/test/TestHistoryPicker.vue'
import { parseExactJson } from '@/utils/exactJson'
import TestRunRecords from '@/views/test/TestRunRecords.vue'
import * as api from '@/api/testRuns'
import * as definitions from '@/api/definition'
import * as experiments from '@/api/experiment'
import { stringifyExactJson } from '@/utils/exactJson'

vi.mock('@/api/testRuns', () => ({
  getTestRunSchema: vi.fn(), submitTestRun: vi.fn(), executeTestRun: vi.fn(), getTestRun: vi.fn(),
  listTestRuns: vi.fn(), reviewTestRun: vi.fn(), resumeTestRun: vi.fn(), parseTestRunFile: vi.fn(), testRunHistory: vi.fn(),
  testRunTemplate: vi.fn(), cancelTestRun: vi.fn(), downloadTestRun: vi.fn(), changeTestRunRow: vi.fn(),
}))

const source = { sourceType: 'REVISION', sourceId: '31', lockVersion: 2 }
const identity = { definitionId: '9', ...source }
const rule = { id: '9', ruleName: '信用分', projectId: '1', scope: 'PROJECT' }
const fields = [
  { scriptName: 'create_time', refType: 'SYSTEM' }, { scriptName: 'trace_id', refType: 'SYSTEM' },
  { scriptName: 'customer.age', valueType: 'INTEGER', sourceType: 'INPUT' },
  { scriptName: 'db.score', valueType: 'NUMBER', sourceType: 'DB' },
  { scriptName: 'model.score', valueType: 'NUMBER', sourceType: 'MODEL' },
]
const schema = ({ mode, targetType, versionId }) => ({ data: { inputs: mode === 'OFFLINE' ? fields : [fields[2]],
  sampleParams: { customer: { age: 0 } }, executionIdentity: targetType === 'EXPERIMENT'
    ? (versionId ? { sourceType: 'VERSION', sourceId: versionId } : { sourceType: 'LATEST' }) : identity } })
const production = { projectId: '1', targetType: 'RULE', targetId: '9', executionSource: source, mode: 'PRODUCTION',
  batch: false, rows: [{ customer: { age: 0 } }] }
const view = (status, request = production) => ({ data: { id: 'R001', status, ...request, rowCount: request.rows.length, request,
  results: [{ success: true, result: false, executionIdentity: identity }], responseJson: '{"success":true,"result":false}' } })
let page, vm, confirm

beforeEach(async () => {
  vi.clearAllMocks()
  definitions.listDefinitions.mockResolvedValue({ data: { records: [rule] } })
  definitions.listRuleRevisions.mockResolvedValue({ data: [{ id: 31, revisionNo: 3, state: 'DRAFT', lockVersion: 2 }] })
  definitions.listPublishedVersions.mockResolvedValue({ data: [] })
  definitions.listApiScenarios.mockResolvedValue({ data: [] })
  api.getTestRunSchema.mockImplementation(schema)
  api.submitTestRun.mockImplementation(request => view('PENDING', request))
  api.getTestRun.mockResolvedValue(view('APPROVED'))
  api.executeTestRun.mockImplementation(({ request }) => view('COMPLETED', request))
  confirm = vi.fn().mockResolvedValue('confirm')
  page = shallowMount(RuleTest, { mocks: { $route: { params: {} }, $confirm: confirm, $message: { warning: vi.fn(), error: vi.fn(), success: vi.fn() } } })
  vm = page.vm
  await nextTick()
  vm.selectedRuleId = '9'
  await vm.onRuleChange()
})
afterEach(() => page.unmount())

test('默认离线，单笔和批量按同一份嵌套结构加载，未取到的数据为空且模型缺键，生产清除来源和系统字段', async () => {
  expect(vm.runMode).toBe('OFFLINE')
  expect(vm.runFields.map(field => field.scriptName)).toEqual(fields.map(field => field.scriptName))
  const row = JSON.parse(stringifyExactJson(vm.buildParamMap()))
  expect(row).toMatchObject({ create_time: expect.stringMatching(/^\d{4}-/), trace_id: expect.any(String), customer: { age: 0 }, db: { score: null } })
  expect(row).not.toHaveProperty('model')
  vm.params[3].value = '85'
  vm.switchInputMode('json')
  await vm.changeRunMode('PRODUCTION')
  expect(JSON.parse(vm.paramsJson)).toEqual({ customer: { age: 0 } })
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
  vm.activeTestTab = 'batch'
  await flushPromises()
  expect(api.getTestRunSchema.mock.lastCall[0]).toMatchObject({ batch: true, mode: 'OFFLINE', targetId: '9' })
  expect(vm.runFields.map(field => field.scriptName)).toEqual(fields.map(field => field.scriptName))
})

test('生产无业务字段时提示保持空对象，不提供手工添加入口', async () => {
  api.getTestRunSchema.mockResolvedValueOnce({ data: { inputs: [], executionIdentity: identity } })
  await vm.changeRunMode('PRODUCTION')
  expect(vm.inputLoadStateDescription).toContain('保持空对象')
  expect(page.find('.input-parameters-card').text()).not.toContain('手动添加')
  expect(page.find('.input-parameters-card').text()).not.toContain('添加参数')
  await vm.submitRun()
  expect(api.submitTestRun.mock.lastCall[0].rows).toEqual([{}])
})

test.each([false, true])('单笔或整批分别确认提交、获批、执行，取消不发请求，一次授权只用一次，batch=%s', async batch => {
  if (batch) { vm.activeTestTab = 'batch'; await flushPromises() }
  await vm.changeRunMode('PRODUCTION')
  const request = batch ? { ...production, batch, fileDigest: 'xyz', rows: [...production.rows, { customer: { age: 21 } }] } : production
  if (batch) vm.setRunRows({ rows: request.rows, fileDigest: 'xyz' })
  confirm.mockRejectedValueOnce('cancel')
  await vm.submitRun()
  expect(api.submitTestRun).not.toHaveBeenCalled()
  await vm.submitRun()
  expect(confirm.mock.lastCall[0]).toMatch(/计费/)
  expect(JSON.parse(stringifyExactJson(api.submitTestRun.mock.lastCall[0]))).toMatchObject(request)
  expect(vm.runRecord.status).toBe('PENDING')
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
  api.getTestRun.mockResolvedValueOnce(view('APPROVED', request))
  await vm.refreshRun()
  expect(vm.canExecuteRun).toBe(true)
  confirm.mockRejectedValueOnce('cancel')
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
  await vm.handleExecute()
  expect(confirm.mock.lastCall[1]).toBe('确认执行生产测试')
  expect(JSON.parse(stringifyExactJson(api.executeTestRun.mock.lastCall[0]))).toMatchObject({ approvalId: 'R001', confirmed: true, request })
  await vm.handleExecute()
  expect(api.executeTestRun).toHaveBeenCalledTimes(1)
  expect(vm.canExecuteRun).toBe(false)
  expect(definitions.executeApiScenarioValidated).not.toHaveBeenCalled()
})

test('旧提交、旧审批刷新、旧确认弹窗都不能在输入、目标或页签变动后授予生产执行', async () => {
  await vm.changeRunMode('PRODUCTION')
  let finish
  api.submitTestRun.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const submitting = vm.submitRun()
  await nextTick()
  vm.params[0].value = '10'
  finish(view('APPROVED'))
  await submitting
  expect(vm.runRecord).toBeNull()
  vm.params[0].value = '0'
  await vm.submitRun()
  api.getTestRun.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const refreshing = vm.refreshRun()
  vm.params[0].value = '11'
  vm.params[0].value = '0'
  finish(view('APPROVED'))
  await refreshing
  expect(vm.canExecuteRun).toBe(false)
  await vm.submitRun()
  await vm.refreshRun()
  confirm.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const executing = vm.handleExecute()
  vm.activeTestTab = 'cases'
  vm.activeTestTab = 'test'
  finish('confirm')
  await executing
  expect(api.executeTestRun).not.toHaveBeenCalled()
})

test.each([false, true])('生产请求断开后保留申请编号，核实中断后引导在记录中按追踪号恢复，batch=%s', async batch => {
  if (batch) { vm.activeTestTab = 'batch'; await flushPromises() }
  await vm.changeRunMode('PRODUCTION')
  if (batch) vm.setRunRows({ rows: production.rows })
  await vm.submitRun()
  await vm.refreshRun()
  api.executeTestRun.mockRejectedValueOnce(new Error('连接已中断'))
  await vm.handleExecute()
  expect(vm.runRecord).toMatchObject({ id: 'R001', status: 'UNKNOWN' })
  expect(vm.result).toBeNull()
  expect(vm.runError).toContain('连接已中断')
  expect(vm.canSubmitRun).toBe(false)
  expect(vm.canExecuteRun).toBe(false)
  api.getTestRun.mockResolvedValueOnce(view('INTERRUPTED', { ...production, batch }))
  await vm.refreshRun()
  expect(vm.canSubmitRun).toBe(false)
  expect(vm.canExecuteRun).toBe(false)
  expect(page.get('.run-status').text()).toContain('trace_id')
  await vm.handleExecute()
  expect(api.executeTestRun).toHaveBeenCalledTimes(1)
})

test('只同步同一申请的恢复结果，追踪与预期始终绑定原审批输入', async () => {
  await vm.changeRunMode('PRODUCTION')
  const request = { ...production, rows: [parseExactJson('{"customer":{"age":9007199254740993}}')],
    expectationJson: '{"mode":"SNAPSHOT"}', expectedResponseJson: '{"success":true}' }
  vm.runRecord = view('INTERRUPTED', request).data
  const resumed = view('COMPLETED', request).data
  vm.onRunResumed({ ...resumed, id: 'other' }, request)
  expect(vm.runRecord.status).toBe('INTERRUPTED')
  vm.onRunResumed(resumed, request)
  expect(vm.runRecord.status).toBe('COMPLETED')
  expect(vm.executedInputParamsJson).toBe('{"customer":{"age":9007199254740993}}')
  expect(vm.executedExpectationJson).toBe(request.expectationJson)
  expect(vm.executedExpectedSnapshotJson).toBe(request.expectedResponseJson)
  expect(vm.validationStale).toBe(true)
  expect(api.executeTestRun).not.toHaveBeenCalled()
})

test('修改已批文件行时清空审批及文件摘要，生产拒绝带入离线系统字段', async () => {
  vm.activeTestTab = 'batch'
  await flushPromises()
  await vm.changeRunMode('PRODUCTION')
  vm.setRunRows({ rows: production.rows, fileDigest: 'abc' })
  await vm.submitRun()
  vm.setRunRows({ rows: [{ customer: { age: 50 } }] })
  expect(vm.runRecord).toBeNull()
  expect(vm.runFileDigest).toBeFalsy()
  vm.setRunRows({ rows: [{ trace_id: 'unexpected' }] })
  await vm.submitRun()
  expect(api.submitTestRun).toHaveBeenCalledTimes(1)
})

test('分流选择按实验和版本 ID 请求，不查询同 ID 的规则或用例', async () => {
  experiments.listExperiments.mockResolvedValue({ data: { records: [{ id: '9', projectId: 8, experimentName: '流量对照' }] } })
  await vm.changeTargetType('EXPERIMENT')
  vm.selectedRuleId = '9'
  await vm.onRuleChange()
  vm.experimentVersion = { versionMode: 'FIXED', versionId: '888' }
  await vm.onTestSourceChange()
  expect(api.getTestRunSchema.mock.lastCall[0]).toMatchObject({ targetType: 'EXPERIMENT', targetId: '9', versionId: '888', projectId: 8 })
  expect(definitions.listRuleRevisions).toHaveBeenCalledTimes(1)
  expect(definitions.listApiScenarios).toHaveBeenCalledTimes(1)
})

test('生产模式下执行固定用例也只走离线预期校验，按用例保持 false 和 0', async () => {
  await vm.changeRunMode('PRODUCTION')
  vm.testCases = [{ id: 729, scenarioName: '边界', requestJson: '{"params":{"age":0,"paid":false}}', expectationJson: '{"mode":"NONE"}' }]
  vm.selectedTestCaseIds = [729]
  await vm.executeSelectedTestCases()
  const body = JSON.parse(stringifyExactJson(api.executeTestRun.mock.lastCall[0]))
  expect(body).toMatchObject({ scenarioId: 729, request: { mode: 'OFFLINE', batch: false, rows: [{ age: 0, paid: false, create_time: expect.any(String), trace_id: expect.any(String) }] } })
  expect(body).not.toHaveProperty('approvalId')
})

const boundCase = {
  definitionId: '9', id: '9007199254740993', scenarioName: '零值场景', status: 1,
  requestJson: '{"params":{"customer":{"age":0},"trace_id":"fixed-1"},"metadata":{"keep":true}}',
  expectationJson: '{"version":1,"mode":"SNAPSHOT"}', responseJson: '{"success":true,"result":false}',
}

test('目录按规则和用例 ID 载入输入与预期，保留当前修订并只执行所选用例', async () => {
  vm.activeTestTab = 'cases'
  definitions.getDefinition.mockResolvedValueOnce({ data: rule })
  definitions.listApiScenarios.mockResolvedValueOnce({ data: [{ ...boundCase, id: '73', requestJson: '{}' }, boundCase] })
  definitions.listRuleRevisions.mockResolvedValueOnce({ data: [
    { id: 41, revisionNo: 4, state: 'DRAFT', lockVersion: 1 },
    { id: 31, revisionNo: 3, state: 'DRAFT', lockVersion: 2 },
  ] })
  await vm.openCatalogCase({ type: 'RULE', source: 'CASE', ownerId: 9, id: boundCase.id })
  expect(vm.activeTestTab).toBe('test')
  expect(vm.loadedTestCase).toEqual(boundCase)
  expect(vm.selectedExecutionSource).toEqual(source)
  expect(vm.buildParamMap().trace_id).toBe('fixed-1')
  expect(api.executeTestRun).not.toHaveBeenCalled()
  await vm.handleExecute()
  expect(api.executeTestRun.mock.lastCall[0]).toMatchObject({
    scenarioId: boundCase.id, expectationJson: boundCase.expectationJson, expectedResponseJson: boundCase.responseJson,
    request: { targetType: 'RULE', targetId: rule.id, executionSource: source, mode: 'OFFLINE' },
  })
})

test('载入目录默认输入读取保存原文，保存其他样例时不覆盖单笔编辑或选中用例', async () => {
  vm.activeTestTab = 'cases'
  definitions.getDefinition.mockResolvedValueOnce({ data: rule })
  definitions.getRuleTestSchema.mockResolvedValueOnce({ data: { sampleParamsJson: '{"customer":{"age":9007199254740993}}' } })
  const row = { type: 'RULE', source: 'DEFAULT', ownerId: 9 }
  await vm.openCatalogCase(row)
  expect(vm.loadedTestCase).toBeNull()
  expect(stringifyExactJson(vm.buildParamMap())).toContain('"age":9007199254740993')
  const trace = vm.buildParamMap().trace_id
  vm.syncCatalogDefault(row, '{"customer":{"age":34}}', '{"customer":{"age":9007199254740993}}')
  expect(vm.buildParamMap().trace_id).toBe(trace)
  expect(stringifyExactJson(vm.buildParamMap())).toContain('"age":34')
  vm.syncCatalogDefault(row, '{"customer":{"age":77}}', '{"customer":{"age":31}}')
  expect(stringifyExactJson(vm.buildParamMap())).toContain('"age":34')
  await vm.applyTestCase(boundCase)
  vm.syncCatalogDefault(row, '{"customer":{"age":77}}')
  expect(vm.buildParamMap().trace_id).toBe('fixed-1')
})

test('离开目录后再返回，旧载入请求不能打开单笔或覆盖现有输入', async () => {
  vm.activeTestTab = 'cases'
  let resolveRule
  definitions.getDefinition.mockReturnValueOnce(new Promise(resolve => { resolveRule = resolve }))
  definitions.listApiScenarios.mockResolvedValueOnce({ data: [boundCase] })
  const loading = vm.openCatalogCase({ type: 'RULE', source: 'CASE', ownerId: 9, id: boundCase.id })
  vm.activeTestTab = 'test'
  vm.activeTestTab = 'cases'
  resolveRule({ data: rule })
  await loading
  expect(vm.activeTestTab).toBe('cases')
  expect(vm.loadedTestCase).toBeNull()
  expect(vm.restoringRun).toBe(false)
})

test('解除选择保留试算内容，用历史替换输入则解除旧关联及预期，不沿用旧报文元数据', async () => {
  vm.testCases = [boundCase]
  await vm.selectFixedCase(boundCase.id)
  expect(vm.buildRequestJson()).toContain('"keep":true')
  vm.selectFixedCase(null)
  expect(vm.loadedTestCase).toBeNull()
  expect(vm.buildParamMap().trace_id).toBe('fixed-1')
  expect(vm.expectedSnapshotJson).toBe(boundCase.responseJson)
  expect(vm.buildRequestJson()).not.toContain('"keep":true')
  await vm.selectFixedCase(boundCase.id)
  vm.applyHistory([{ trace_id: 'history', create_time: '2026-12-01 12:00:00', customer: { age: 12 } }])
  await vm.saveCurrentTestCase('UPDATE')
  expect(definitions.updateApiScenario).not.toHaveBeenCalled()
  await vm.handleExecute()
  const body = api.executeTestRun.mock.lastCall[0]
  expect(body).not.toHaveProperty('scenarioId')
  expect(JSON.parse(body.expectationJson).mode).toBe('NONE')
  expect(body.expectedResponseJson).toBe('')
  expect(body.request.rows[0].trace_id).toBe('history')
})

test('无效或其他规则用例不覆盖输入，刷新后过期绑定不允许回写', async () => {
  await vm.applyTestCase(boundCase)
  await vm.applyTestCase({ ...boundCase, definitionId: 8, id: '8' })
  await vm.applyTestCase({ ...boundCase, requestJson: '{"params":[]}', id: '7' })
  expect(vm.loadedTestCase.id).toBe(boundCase.id)
  expect(vm.buildParamMap().trace_id).toBe('fixed-1')
  definitions.listApiScenarios.mockResolvedValueOnce({ data: [{ ...boundCase, responseJson: '{"result":true}' }] })
  await vm.loadTestCases()
  expect(vm.loadedTestCase).toBeNull()
  expect(vm.expectedSnapshotJson).toBe(boundCase.responseJson)
  await vm.saveCurrentTestCase('UPDATE')
  expect(definitions.updateApiScenario).not.toHaveBeenCalled()
  expect(definitions.createApiScenario).not.toHaveBeenCalled()
})

test('所选用例字段加载失败后不能将其预期应用到重试的默认输入', async () => {
  api.getTestRunSchema.mockRejectedValueOnce(new Error('所选版本已变更'))
  await vm.applyTestCase(boundCase)
  expect(vm.loadedTestCase).toBeNull()
  expect(vm.testCaseLoading).toBe(false)
  expect(vm.canExecuteRun).toBe(false)
  await vm.loadVariables()
  expect(vm.canExecuteRun).toBe(true)
  expect(vm.expectedSnapshotJson).toBe('')
  expect(JSON.parse(vm.expectationJson).mode).toBe('NONE')
})

test('声明为 OBJECT 的字段保持整体可编辑，普通嵌套路径仍按字段载入', async () => {
  api.getTestRunSchema.mockResolvedValueOnce({ data: {
    executionIdentity: identity, inputs: [...fields, { scriptName: 'profile', valueType: 'OBJECT' }],
  } })
  await vm.applyTestCase({ ...boundCase, requestJson: '{"params":{"customer":{"age":18},"profile":{"tag":false,"amount":9007199254740993}}}' })
  expect(vm.params.map(item => item.key)).toEqual(['create_time', 'trace_id', 'customer.age', 'profile'])
  expect(vm.params.at(-1)).toMatchObject({ fromVar: true, type: 'OBJECT', value: '{"tag":false,"amount":9007199254740993}' })
  vm.params.at(-1).value = '{"tag":true,"amount":9007199254740995}'
  vm.switchInputMode('json')
  vm.switchInputMode('form')
  expect(stringifyExactJson(vm.buildParamMap())).toContain('"profile":{"tag":true,"amount":9007199254740995}')
})

test('历史回填和编辑保持原值，改成生产后只保留可执行的业务字段和用例预期', async () => {
  const expectationJson = '{"mode":"FIELDS","checks":[]}'
  await vm.applyTestCase({ id: 72, requestJson: '{"params":{"customer":{"age":18},"db":{"score":78},"trace_id":"T01"}}', expectationJson })
  expect(vm.buildParamMap().trace_id).toBe('T01')
  await vm.changeRunMode('PRODUCTION')
  expect(stringifyExactJson(vm.buildParamMap())).toBe('{"customer":{"age":18}}')
  expect(vm.loadedTestCase.id).toBe(72)
  expect(vm.expectationJson).toBe(expectationJson)
  await vm.submitRun()
  const submitted = api.submitTestRun.mock.lastCall[0]
  expect(submitted).toMatchObject({ scenarioId: 72, expectationJson, expectedResponseJson: '' })
  definitions.getDefinition.mockResolvedValueOnce({ data: rule })
  definitions.listApiScenarios.mockResolvedValueOnce({ data: [{ id: 72, requestJson: '{"params":{"customer":{"age":18}}}' }] })
  await vm.restoreRun(view('APPROVED', submitted).data)
  expect(vm.loadedTestCase.id).toBe(72)
  await vm.handleExecute()
  expect(api.executeTestRun.mock.lastCall[0].request).toEqual(submitted)
  expect(api.executeTestRun.mock.lastCall[0]).toMatchObject({ scenarioId: 72, approvalId: 'R001', confirmed: true, expectationJson })
})

test('审批文本锁与数字草稿锁一致才可恢复，实际版本升级后旧审批不可复用', async () => {
  const request = { ...production, targetId: 9, projectId: 1, executionSource: { ...source, sourceId: 31, lockVersion: '2' } }
  definitions.getDefinition.mockResolvedValue({ data: rule })
  await vm.restoreRun(view('APPROVED', request).data)
  expect(vm.canExecuteRun).toBe(true)
  const expired = { ...request, executionSource: { ...request.executionSource, lockVersion: '1' } }
  await vm.restoreRun(view('APPROVED', expired).data)
  expect(vm.runError).toContain('版本已变更')
  expect(vm.canExecuteRun).toBe(false)
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
})

test('已批准的申请支持通过测试记录恢复，载入精确原输入不提前执行，切换页签中止旧恢复请求', async () => {
  definitions.getDefinition.mockResolvedValue({ data: rule })
  const request = { ...production, rows: [parseExactJson('{"customer":{"age":9007199254740993}}')] }
  await vm.restoreRun(view('APPROVED', request).data)
  expect(vm.canExecuteRun).toBe(true)
  expect(api.executeTestRun).not.toHaveBeenCalled()
  await vm.handleExecute()
  expect(stringifyExactJson(api.executeTestRun.mock.lastCall[0].request.rows)).toContain('9007199254740993')
  let finish
  definitions.getDefinition.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const pending = vm.restoreRun(view('APPROVED', request).data)
  vm.activeTestTab = 'cases'
  finish({ data: rule })
  await pending
  expect(vm.activeTestTab).toBe('cases')
  expect(vm.canExecuteRun).toBe(false)
})

test('离线明细只提交修改行，确认后同时替换输入、结果和汇总，切换目标不回填', async () => {
  vm.activeTestTab = 'batch'
  await flushPromises()
  const first = { trace_id: 'a', create_time: '2026-12-21 11:10:00' }
  const second = { ...first, trace_id: 'b' }
  vm.setRunRows({ rows: [first, second], fileDigest: 'original' })
  vm.runRecord = view('COMPLETED', vm.buildRunRequest()).data
  const input = { ...second, customer: { age: 22 } }
  const changed = { ...view('COMPLETED', { ...vm.runTarget, rows: [first, input] }).data,
    id: 'next', results: [{ success: true, result: false }, { success: true, result: true }],
    traceSummary: { root: { executions: 2 } } }
  api.changeTestRunRow.mockResolvedValueOnce({ data: changed })
  await vm.changeBatchRow(2, { action: 'EDIT', input })
  expect(api.changeTestRunRow).toHaveBeenCalledWith('R001', 2, { action: 'EDIT', input }, vm.requestTimeoutMs)
  expect(vm.runRecord).toEqual(changed)
  expect(vm.runRows).toEqual([first, input])
  expect(vm.runFileDigest).toBe('')
  api.changeTestRunRow.mockRejectedValueOnce(new Error('版本已变化'))
  await expect(vm.changeBatchRow(2, { action: 'REMOVE' })).rejects.toThrow('版本已变化')
  expect(vm.runRecord).toEqual(changed)
  let finish
  api.changeTestRunRow.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const pending = vm.changeBatchRow(1, { action: 'REMOVE' })
  vm.activeTestTab = 'test'
  finish({ data: changed })
  await pending
  expect(vm.runRecord).toBeNull()
  expect(api.executeTestRun).not.toHaveBeenCalled()
})

test.each(['错误.csv', '损坏.xlsx'])('批量换文件失败后不能误执行已审批的旧数据，明确确认才允许继续 %s', async name => {
  vm.activeTestTab = 'batch'
  await flushPromises()
  await vm.changeRunMode('PRODUCTION')
  vm.setRunRows({ rows: production.rows, fileDigest: 'original' })
  await vm.submitRun()
  await vm.refreshRun()
  expect(vm.canExecuteRun).toBe(true)
  const panel = shallowMount(BatchTestInput, { props: { blankRow: vm.blankRunRow, target: vm.runTarget, fields: [fields[2]],
    rows: vm.runRows, ready: true, onUploading: vm.onRunUpload } })
  if (name.endsWith('.xlsx')) api.parseTestRunFile.mockRejectedValueOnce(new Error('表头不匹配'))
  await panel.vm.upload({ target: { files: [new File(['xx'], name)] } })
  expect(panel.vm.failedReplacement).toBe(true)
  expect(vm.canExecuteRun).toBe(false)
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
  panel.vm.keepRows()
  expect(vm.canExecuteRun).toBe(true)
  expect(vm.buildRunRequest().fileDigest).toBe('original')
  panel.unmount()
})

test.each([false,true])('已结束但生产回执未知时不显示成功或允许再次提交，批量 %s', async batch => {
  if (batch) { vm.activeTestTab = 'batch'; await flushPromises() }
  await vm.changeRunMode('PRODUCTION')
  if (batch) vm.setRunRows({ rows: production.rows })
  await vm.submitRun()
  await vm.refreshRun()
  api.executeTestRun.mockResolvedValueOnce({ data: { ...view('COMPLETED', { ...production, batch }).data,
    hasUnknown: true, recoveries: [{ status: 'UNKNOWN', reason: '待核实原回执' }], results: [{ success: false, executionStatus: 'UNKNOWN' }] } })
  await vm.handleExecute()
  expect(page.get('.run-status').text()).toContain('状态待核实')
  expect(vm.canSubmitRun).toBe(false)
  expect(vm.canExecuteRun).toBe(false)
  if (!batch) expect(vm.runError).toBe('待核实原回执')
})

test('批量模式上传成功替换整批，上传解析未完成时离开页签不得回填', async () => {
  const onReplace = vi.fn()
  const props = { blankRow: vm.blankRunRow, onReplace, target: { ...production, batch: true, rows: [] }, fields: [fields[2]], rows: [], ready: true }
  const panel = shallowMount(BatchTestInput, { props })
  const data = { rows: production.rows, fileDigest: 'one' }
  const event = { target: { files: [new File(['xx'], 'test.xlsx')] } }
  api.parseTestRunFile.mockResolvedValueOnce({ data })
  await panel.vm.upload(event)
  expect(panel.emitted('replace')).toEqual([[data]])
  let finish
  api.parseTestRunFile.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const upload = panel.vm.upload(event)
  panel.unmount()
  finish({ data: { ...data, fileDigest: 'old' } })
  await upload
  expect(onReplace).toHaveBeenCalledTimes(1)
})

test('选择历史查询保留时间边界、数量、零值与空值，重复追踪号不能批量执行', async () => {
  const row = { trace_id: '001', create_time: '2026-01-01 00:00:00', db: { score: null }, paid: false, age: 0 }
  api.testRunHistory.mockResolvedValue({ data: { rows: [row] } })
  const picker = shallowMount(TestHistoryPicker, { props: { target: vm.runTarget, fields } })
  await picker.setData({ limit: 5, range: ['2026-01-01 00:00:00', '2026-01-02 00:00:00'] })
  await picker.vm.load()
  expect(api.testRunHistory.mock.lastCall[0]).toMatchObject({ limit: 5, startTime: '2026-01-01 00:00:00', endTime: '2026-01-02 00:00:00' })
  vm.applyHistory(picker.vm.rows)
  expect(JSON.parse(stringifyExactJson(vm.buildParamMap()))).toEqual(row)
  picker.unmount()
  vm.activeTestTab = 'batch'
  await flushPromises()
  vm.applyHistory([row, row])
  await vm.handleExecute()
  expect(api.executeTestRun).not.toHaveBeenCalled()
  expect(vm.$message.warning).toHaveBeenCalledWith(expect.stringContaining('重复'))
})

test('中断详情核实未知回执后，列表跟随状态更新且不再提示恢复', async () => {
  const record = view('INTERRUPTED', { ...production, batch: true, rows: [...production.rows, { customer: { age: 25 } }] }).data
  const unknown = { status: 'UNKNOWN', traceId: 'uncertain', canResume: false, rowNo: 1, attemptNo: 1 }
  api.listTestRuns.mockResolvedValue({ data: { total: 1, records: [{ ...record }] } })
  api.getTestRun.mockResolvedValueOnce({ data: { ...record, hasUnknown: true, canResume: true,
    recoveries: [unknown, { status: 'QUEUED', traceId: 'pending', canResume: true, rowNo: 2, attemptNo: 0 }] } })
  const panel = shallowMount(TestRunRecords)
  try {
    await flushPromises()
    const listed = panel.vm.records[0]
    await panel.vm.inspect(listed)
    expect(panel.vm.displayStatus(listed)).toBe('INTERRUPTED')
    await panel.vm.resume(panel.vm.recoveryRows[0])
    expect(api.resumeTestRun).not.toHaveBeenCalled()
    api.getTestRun.mockResolvedValueOnce({ data: { ...record, hasUnknown: true, canResume: false,
      recoveries: [unknown, { status: 'SUCCEEDED', traceId: 'pending', canResume: false, rowNo: 2, attemptNo: 1 }] } })
    await panel.vm.refreshRecovery()
    expect(panel.vm.displayStatus(panel.vm.detail)).toBe('UNKNOWN')
    expect(panel.vm.displayStatus(listed)).toBe('UNKNOWN')
    expect(api.resumeTestRun).not.toHaveBeenCalled()
  } finally { panel.unmount() }
})

test.each(['APPROVE', 'REJECT'])('审批列表读取生产申请详情后才能审核，%s 不触发执行', async action => {
  api.listTestRuns.mockResolvedValue({ data: { total: 1, records: [view('PENDING').data] } })
  api.getTestRun.mockResolvedValueOnce(view('PENDING'))
  api.reviewTestRun.mockResolvedValueOnce(view(action === 'APPROVE' ? 'APPROVED' : 'REJECTED'))
  const panel = shallowMount(TestRunRecords, { props: { review: true }, mocks: { $confirm: confirm } })
  try {
    await flushPromises()
    expect(api.listTestRuns.mock.lastCall[0].review).toBe(true)
    await panel.vm.inspect({ id: 'R001' })
    panel.vm.comment = '核对完成'
    await panel.vm.decide(action)
    expect(api.reviewTestRun).toHaveBeenCalledWith('R001', action, '核对完成')
    expect(api.executeTestRun).not.toHaveBeenCalled()
  } finally { panel.unmount() }
})
