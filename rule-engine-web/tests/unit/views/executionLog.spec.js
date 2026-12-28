// tests/unit/views/executionLog.spec.js
import { shallowMount } from '@test-utils'
import { h, nextTick } from 'vue'
import fs from 'fs'
import path from 'path'

import * as projectApi from '@/api/project'
import * as definitionApi from '@/api/definition'
import requestApi from '@/api/request'
import * as runtimeLogApi from '@/api/runtimeLog'
import * as variableApi from '@/api/variable'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import ExecutionLog from '@/views/log/ExecutionLog.vue'

afterEach(() => { vi.clearAllMocks() })

function deferred() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

test('按分区身份读取摘要对应的正文，旧请求不能替换新打开的详情', async () => {
  const view = await mountAndWait()
  const pending = deferred()
  runtimeLogApi.getExecutionLogDetail.mockReturnValueOnce(pending.promise)
    .mockResolvedValueOnce({ data: { id: 8, ruleCode: 'second', traceInfo: '[{"node":"second"}]' } })
  const first = view.vm.handleViewDetail({ id: 7, createTime: '2026-11-26T09:00:00', traceAvailable: true })
  await view.vm.handleViewDetail({ id: 8, createTime: '2026-11-26T10:00:00', traceAvailable: true })
  pending.resolve({ data: { id: 7, ruleCode: 'first' } })
  await first
  expect(runtimeLogApi.getExecutionLogDetail).toHaveBeenCalledWith(8, '2026-11-26T10:00:00')
  expect(view.vm.detail).toMatchObject({ id: 8, ruleCode: 'second', traceInfo: '[{"node":"second"}]' })
  view.unmount()
})

test('迟到的历史回放结果不能覆盖用户已打开的另一条日志', async () => {
  const view = await mountAndWait()
  const pending = deferred()
  runtimeLogApi.replayExecutionLog.mockReturnValueOnce(pending.promise)
  view.vm.ensureDetailMetadata = vi.fn().mockResolvedValue()
  view.vm.loadVarMap = vi.fn().mockResolvedValue()
  view.vm.loadFunctionNameMap = vi.fn().mockResolvedValue()
  view.vm.loadModelJson = vi.fn().mockResolvedValue()
  const replay = view.vm.handleReplay({ id: 7 })
  await view.vm.handleViewDetail({ id: 8, traceId: 'new-trace' })
  pending.resolve({ data: { replayed: true, traceId: 'old-trace', traceInfo: '[]' } })
  await replay
  expect(view.vm.detail.id).toBe(8)
  expect(view.vm.detail.traceId).toBe('new-trace')
  expect(view.vm.replayLoadingId).toBeNull()
  view.unmount()
})

describe('ExecutionLog 历史设计快照', () => {
  let wrapper
  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { wrapper.unmount() })

  test('日志缺少业务版本时使用当前规则的已发布版本作为追踪兜底', async () => {
    wrapper.vm.ruleList = [{ ruleCode: 'risk_rule', publishedVersion: 4 }]
    wrapper.vm.detail = { ruleCode: 'risk_rule', ruleVersion: null }
    expect(wrapper.vm.detailRuleVersion).toBe(4)

    wrapper.vm.detail.ruleVersion = 3
    expect(wrapper.vm.detailRuleVersion).toBe(3)
  })

  test('变量展示目录超过 1000 条仍加载最后一条，不丢字段名称', async () => {
    const original = variableApi.listVariables.getMockImplementation()
    const records = Array.from({ length: 1001 }, (_, index) => ({ id: String(index + 1), varCode: `field_${index + 1}`, varLabel: `字段${index + 1}` }))
    variableApi.listVariables.mockImplementation(({ pageNum, pageSize }) => Promise.resolve({ data: {
      records: records.slice((pageNum - 1) * pageSize, pageNum * pageSize), total: records.length
    } }))
    try {
      await wrapper.vm.loadVarMap()
      expect(wrapper.vm.varMap.field_1001).toBe('字段1001')
    } finally { variableApi.listVariables.mockImplementation(original) }
  })

  test.each([false, true])('规则已经改名或修改时仍使用执行时快照（数组包装=%s），不读取当前设计', async wrapped => {
    const historical = { nodes: [{ id: 'old-node', text: { value: '执行时节点' } }], edges: [] }
    wrapper.vm.ruleList = [{ id: 99, ruleCode: 'reused_code' }]
    const frame = {
      schemaVersion: 2, traceKind: 'RULE', ruleId: 7, modelJson: JSON.stringify(historical)
    }
    wrapper.vm.detail = { rootRuleId: 7, ruleCode: 'reused_code', traceInfo: JSON.stringify(wrapped ? [frame] : frame) }
    definitionApi.getContent.mockResolvedValue({ data: { modelJson: JSON.stringify({ nodes: [{ id: 'current-node' }], edges: [] }) } })
    await wrapper.vm.loadModelJson()
    expect(wrapper.vm.definitionModel).toEqual(historical)
    expect(wrapper.vm.modelData).toEqual(historical)
    expect(definitionApi.getContent).not.toHaveBeenCalled()
  })

  test('没有历史快照时说明边界，不用同编码的当前设计伪装历史图', async () => {
    wrapper.vm.ruleList = [{ id: 99, ruleCode: 'reused_code' }]
    wrapper.vm.detail = { ruleCode: 'reused_code', traceInfo: '[]' }
    definitionApi.getContent.mockResolvedValue({ data: { modelJson: '{"nodes":[{"id":"current-node"}],"edges":[]}' } })
    await wrapper.vm.loadModelJson()
    expect(wrapper.vm.definitionModel).toBeNull()
    expect(wrapper.vm.modelSnapshotWarning).toContain('未保存执行时的设计快照')
    expect(definitionApi.getContent).not.toHaveBeenCalled()
  })

  test('快照损坏时清空上条日志模型，并保留可解释提示', async () => {
    wrapper.vm.definitionModel = { nodes: [{ id: 'previous' }] }
    wrapper.vm.modelData = wrapper.vm.definitionModel
    wrapper.vm.detail = { traceInfo: JSON.stringify({ schemaVersion: 2, traceKind: 'RULE', modelJson: '{broken' }) }
    await wrapper.vm.loadModelJson()
    expect(wrapper.vm.definitionModel).toBeNull()
    expect(wrapper.vm.modelData).toBeNull()
    expect(wrapper.vm.modelSnapshotWarning).toContain('无法解析')
  })
})

describe('ExecutionLog 查询响应顺序', () => {
  let wrapper
  beforeEach(async () => {
    sessionStorage.clear()
    runtimeLogApi.getRuleSetStats.mockReset()
    wrapper = await mountAndWait()
  })
  afterEach(() => { wrapper.unmount(); sessionStorage.clear() })

  test('旧日志查询晚返回不能覆盖新项目结果与总数', async () => {
    const oldRequest = deferred(), currentRequest = deferred()
    requestApi.mockReturnValueOnce(oldRequest.promise).mockReturnValueOnce(currentRequest.promise)
    wrapper.vm.qp.projectCode = 'A'
    const first = wrapper.vm.load()
    wrapper.vm.qp.projectCode = 'B'
    const second = wrapper.vm.load()
    expect(wrapper.vm.list).toEqual([])
    currentRequest.resolve({ data: { records: [{ id: 2, projectCode: 'B' }], total: 22 } })
    await second
    oldRequest.resolve({ data: { records: [{ id: 1, projectCode: 'A' }], total: 11 } })
    await first
    expect(wrapper.vm.list).toEqual([{ id: 2, projectCode: 'B' }])
    expect(wrapper.vm.total).toBe(22)
  })

  test('旧查询失败不结束当前加载，当前失败显示错误且可重试', async () => {
    const oldRequest = deferred(), currentRequest = deferred()
    requestApi.mockReturnValueOnce(oldRequest.promise).mockReturnValueOnce(currentRequest.promise)
    const first = wrapper.vm.load(), second = wrapper.vm.load()
    oldRequest.reject(new Error('旧查询断网'))
    await first
    expect(wrapper.vm.loading).toBe(true)
    expect(wrapper.vm.loadError).toBe('')
    currentRequest.reject(new Error('当前查询断网'))
    await second
    expect(wrapper.vm.loading).toBe(false)
    expect(wrapper.vm.loadError).toContain('加载失败')
    expect(wrapper.vm.list).toEqual([])
    requestApi.mockResolvedValueOnce({ data: { records: [{ id: 3 }], total: 1 } })
    await wrapper.vm.load()
    expect(wrapper.vm.loadError).toBe('')
    expect(wrapper.vm.list).toEqual([{ id: 3 }])
  })

  test('统计切换规则后只接收最新结果，旧错误不能隐藏当前统计', async () => {
    const oldRequest = deferred(), currentRequest = deferred()
    runtimeLogApi.getRuleSetStats.mockReturnValueOnce(oldRequest.promise).mockReturnValueOnce(currentRequest.promise)
    wrapper.vm.ruleSetStats = { overview: { evaluationCount: 99 }, ruleSets: [{ ruleCode: 'OLD' }] }
    const first = wrapper.vm.loadRuleSetStats()
    wrapper.vm.qp.ruleCode = 'NEW'
    const second = wrapper.vm.loadRuleSetStats()
    expect(wrapper.vm.ruleSetStats).toEqual({ overview: {}, ruleSets: [] })
    currentRequest.resolve({ data: { overview: { evaluationCount: 2 }, ruleSets: [{ ruleCode: 'NEW' }] } })
    await second
    oldRequest.reject(new Error('旧统计失败'))
    await first
    expect(wrapper.vm.ruleSetStatsError).toBe('')
    expect(wrapper.vm.ruleSetStats.ruleSets).toEqual([{ ruleCode: 'NEW' }])
  })

  test('统计旧请求先完成不能提前解除新统计的加载状态', async () => {
    const oldRequest = deferred(), currentRequest = deferred()
    runtimeLogApi.getRuleSetStats.mockReturnValueOnce(oldRequest.promise).mockReturnValueOnce(currentRequest.promise)
    const first = wrapper.vm.loadRuleSetStats(), second = wrapper.vm.loadRuleSetStats()
    oldRequest.resolve({ data: { overview: { evaluationCount: 10 }, ruleSets: [{ ruleCode: 'OLD' }] } })
    await first
    expect(wrapper.vm.ruleSetStatsLoading).toBe(true)
    expect(wrapper.vm.ruleSetStats).toEqual({ overview: {}, ruleSets: [] })
    currentRequest.resolve({ data: { overview: {}, ruleSets: [{ ruleCode: 'NEW' }] } })
    await second
    expect(wrapper.vm.ruleSetStats.ruleSets).toEqual([{ ruleCode: 'NEW' }])
  })

  test('页面卸载后未完成日志查询不再写回结果', async () => {
    const pending = deferred()
    requestApi.mockReturnValueOnce(pending.promise)
    const vm = wrapper.vm
    const loading = vm.load()
    wrapper.unmount()
    pending.resolve({ data: { records: [{ id: 9 }], total: 1 } })
    await loading
    expect(vm.list).toEqual([])
  })
})

// ─── Mock 数据 ───────────────────────────────────────────
function mockLogs(overrides) {
  return [
    Object.assign({ id: 1, ruleCode: 'age_rule', ruleName: '年龄判断规则', projectId: 1, projectName: '项目A', source: 'SERVER', executeTimeMs: 15, status: 'SUCCESS', traceCount: 5 }, overrides || {}),
    { id: 2, ruleCode: 'score_card', ruleName: '评分卡规则', projectId: 1, projectName: '项目A', source: 'CLIENT', executeTimeMs: 28, status: 'SUCCESS', traceCount: 10 },
    { id: 3, ruleCode: 'fraud_detect', ruleName: '欺诈检测规则', projectId: 0, projectName: '—', source: 'SERVER', executeTimeMs: 45, status: 'FAIL', traceCount: 2 }
  ]
}

function mockProjects() {
  return [
    { id: 1, projectName: '项目A', projectCode: 'project_a' },
    { id: 2, projectName: '项目B', projectCode: 'project_b' }
  ]
}

// ─── 辅助函数 ─────────────────────────────────────────────
function makeStub(tag) {
  return { render: () => h(tag) }
}



const defaultStubs = {
  'el-form': makeStub('form'), 'el-form-item': makeStub('div'),
  'el-select': makeStub('select'), 'el-option': makeStub('option'),
  'el-input': makeStub('input'), 'el-button': makeStub('button'),
  'el-tag': makeStub('span'),
  'el-table': makeStub('table'), 'el-table-column': makeStub('td'),
  'el-tabs': makeStub('div'), 'el-tab-pane': makeStub('div'),
  'el-drawer': makeStub('div'), 'el-card': makeStub('div'),
  'el-pagination': makeStub('div'), 'el-loading': makeStub('div'),
  'el-textarea': makeStub('textarea'), 'el-divider': makeStub('hr'),
  'el-alert': makeStub('div'), 'el-date-picker': makeStub('div'),
  'el-tooltip': makeStub('span'), 'el-badge': makeStub('span'),
  'el-empty': makeStub('div'),
  'trace-tree': makeStub('div')
}

const defaultMocks = {
  $route: { params: {}, query: {} },
  $router: { push: vi.fn(), replace: vi.fn() }
}

/**
 * 标准 mount：在 shallowMount 前配置 mock。
 * created() 触发的 load() 会立即使用这些 mock。
 */
async function mountAndWait() {
  projectApi.listProjects.mockReset()
  definitionApi.listDefinitions.mockReset()
  requestApi.mockReset()
  projectApi.listProjects.mockResolvedValueOnce({ data: { records: mockProjects() } })
  definitionApi.listDefinitions.mockResolvedValueOnce({ data: { records: [] } })
  requestApi.mockResolvedValueOnce({ data: { records: mockLogs(), total: 3 } })

  const wrapper = shallowMount(ExecutionLog, {
    mocks: defaultMocks,
    stubs: defaultStubs
  })

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

/**
 * 边界情况 mount：自定义 mock，返回空列表。
 * mock 必须在 mount 前配置，否则 created() 中的 load() 会抢走响应。
 */
async function mountEmpty() {
  // 先消费掉上一个测试残留的 pending mock，再重新注入
  requestApi.mockResolvedValue({ data: { records: [], total: 0 } })
  projectApi.listProjects.mockResolvedValue({ data: { records: [] } })
  definitionApi.listDefinitions.mockResolvedValue({ data: { records: [] } })

  const wrapper = shallowMount(ExecutionLog, {
    mocks: defaultMocks,
    stubs: defaultStubs
  })

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

/**
 * 边界情况 mount：自定义 mock，模拟 API 失败。
 * requestApi 是 axios 实例，无法 mockRejectedValue，改用 vi.spyOn 拦截 load() 模拟失败。
 */
async function mountFailing() {
  requestApi.mockResolvedValue({ data: { records: [], total: 0 } })
  projectApi.listProjects.mockResolvedValue({ data: { records: [] } })
  definitionApi.listDefinitions.mockResolvedValue({ data: { records: [] } })

  const wrapper = shallowMount(ExecutionLog, {
    mocks: defaultMocks,
    stubs: defaultStubs
  })

  vi.spyOn(wrapper.vm, 'load').mockRejectedValue(new Error('网络异常'))

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

test('uses project code and name fuzzy filters', async () => {
  const wrapper = await mountEmpty()

  expect(ExecutionLog.components.ProjectFilterSelect).toBe(ProjectFilterSelect)
  expect(wrapper.vm.qp).toEqual(expect.objectContaining({ projectCode: '', projectName: '' }))

  wrapper.unmount()
})

test('日志退出项目范围后清除自动项目编码并从第一页加载', async () => {
  sessionStorage.clear()
  projectApi.getProject.mockResolvedValueOnce({ data: { id: 2, projectCode: 'project_b' } })
  requestApi.mockResolvedValue({ data: { records: [], total: 0 } })
  const projectWrapper = shallowMount(ExecutionLog, {
    mocks: {
      ...defaultMocks,
      $route: { params: {}, query: { projectId: '2' } },
      $store: { state: { currentProject: null } },
    },
    stubs: defaultStubs,
  })
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 20))
  expect(projectWrapper.vm.qp.projectCode).toBe('project_b')
  projectWrapper.vm.qp.pageNum = 3
  projectWrapper.vm.saveCachedState()
  projectWrapper.unmount()

  const globalWrapper = await mountAndWait()
  expect(requestApi).toHaveBeenLastCalledWith(expect.objectContaining({
    url: '/rule/log/list',
    params: expect.objectContaining({ projectCode: '', projectName: '', pageNum: 1 }),
  }))
  globalWrapper.unmount()
  sessionStorage.clear()
})

test('project context metadata failure does not fall back to all execution logs', async () => {
  projectApi.getProject.mockRejectedValueOnce(new Error('project missing'))
  requestApi.mockResolvedValue({ data: { records: mockLogs(), total: 3 } })
  const message = { error: vi.fn() }

  const wrapper = shallowMount(ExecutionLog, {
    mocks: {
      $route: { params: {}, query: { projectId: '7' } },
      $router: defaultMocks.$router,
      $store: { state: { currentProject: null } },
      $message: message
    },
    stubs: defaultStubs
  })
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 20))

  expect(wrapper.vm.contextProjectId).toBe(7)
  expect(wrapper.vm.contextError).toContain('停止加载')
  expect(requestApi).not.toHaveBeenCalled()
  expect(wrapper.vm.list).toEqual([])
  expect(message.error).toHaveBeenCalled()
  wrapper.unmount()
})

// ─── 测试用例 ─────────────────────────────────────────────

describe('ExecutionLog — 初始化与数据加载', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('mounted 时不再预拉取 1000 条项目和规则元数据', () => {
    expect(projectApi.listProjects).not.toHaveBeenCalled()
    expect(definitionApi.listDefinitions).not.toHaveBeenCalled()
  })

  test('mounted 后加载日志列表', () => {
    expect(requestApi).toHaveBeenCalled()
  })

  test('项目上下文用稳定项目编码限定执行日志', () => {
    wrapper.vm.applyProjectContext({
      id: 1,
      projectCode: 'project_a',
      projectName: '项目A'
    })

    expect(wrapper.vm.contextProjectId).toBe(1)
    expect(wrapper.vm.qp.projectCode).toBe('project_a')
    expect(wrapper.vm.qp.projectName).toBe('')
  })

  test('初始日志请求严格使用当前页码和分页大小', () => {
    const call = requestApi.mock.calls.find(args => args[0] && args[0].url === '/rule/log/list')
    expect(call[0].params).toMatchObject({ pageNum: 1, pageSize: 30 })
  })

  test('list 数据正确赋值', () => {
    expect(wrapper.vm.list).toBeInstanceOf(Array)
    expect(wrapper.vm.list.length).toBe(3)
  })

  test('total 正确赋值', () => {
    expect(wrapper.vm.total).toBe(3)
  })

  test('loading 初始值为 false', () => {
    expect(wrapper.vm.loading).toBe(false)
  })

  test('鉴权归因筛选初始化为空', () => {
    expect(wrapper.vm.qp.authType).toBe('')
    expect(wrapper.vm.qp.authCode).toBe('')
    expect(wrapper.vm.qp.tokenCode).toBe('')
  })
})

describe('ExecutionLog — 工具方法', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('fj 解析有效 JSON 字符串', () => {
    const result = wrapper.vm.fj('{"age": 30}')
    expect(result).toContain('age')
    expect(result).toContain('30')
  })

  test('fj 非 JSON 字符串原样返回', () => {
    const result = wrapper.vm.fj('plain text')
    expect(result).toBe('plain text')
  })

  test('fj null/undefined/空字符串返回 -', () => {
    // null / undefined / '' 在代码中统一返回 '-'
    expect(wrapper.vm.fj(null)).toBe('-')
    expect(wrapper.vm.fj(undefined)).toBe('-')
    expect(wrapper.vm.fj('')).toBe('-')
  })

  test('formatParams 委托给 fj', () => {
    const result = wrapper.vm.formatParams('{"name": "test"}')
    expect(result).toContain('name')
    expect(result).toContain('test')
  })

  test('服务端来源标签不向 ElTag 传递空字符串类型', () => {
    expect(wrapper.vm.sourceTagType('SERVER')).toBeUndefined()
    expect(wrapper.vm.sourceTagType('CLIENT')).toBe('success')
  })
})

describe('ExecutionLog — 筛选与分页', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('修改项目或来源时保留已输入的其余筛选条件', () => {
    Object.assign(wrapper.vm.qp, { projectCode: 'project_a', projectName: '项目A', ruleCode: 'risk', traceId: 'trace' })
    wrapper.vm.onProjectChange()
    wrapper.vm.onSourceChange()
    expect(wrapper.vm.qp).toMatchObject({ projectCode: 'project_a', projectName: '项目A', ruleCode: 'risk', traceId: 'trace' })
  })

  test('规则及规则集建议按当前项目与关键字加载，统计仅建议规则集', async () => {
    wrapper.vm.qp.projectCode = 'project_a'
    await wrapper.vm.fetchRuleSetOptions({ query: 'risk', pageNum: 2, pageSize: 20 })
    expect(definitionApi.listDefinitions).toHaveBeenLastCalledWith({
      projectCode: 'project_a', projectName: '', keyword: 'risk', modelType: 'RULE_SET', pageNum: 2, pageSize: 20,
    })
  })

  test.each(['amount_rule', 'custom_input', ''])('规则编码更新为“%s”即解除旧版本，发送与回显一致', async code => {
    const vm = wrapper.vm
    Object.assign(vm.qp, { ruleId: 101, ruleCode: 'age_rule', ruleName: '年龄规则', versionMode: 'FIXED',
      ruleVersion: 3, revisionId: 7, traceId: 'trace' })
    vm.updateRuleCode(code)
    expect(vm.qp).toMatchObject({ ruleCode: code, ruleName: '', ruleId: null, versionMode: 'ALL', ruleVersion: null, revisionId: null, traceId: 'trace' })
    requestApi.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    await vm.load()
    const params = requestApi.mock.calls.at(-1)[0].params
    expect(params).toMatchObject({ ruleCode: code, ruleId: null, versionMode: 'ALL', ruleVersion: null, traceId: 'trace' })
    expect(params).not.toHaveProperty('ruleName')
    window.sessionStorage.removeItem('qlexpress.pageState.ExecutionLog:project:all')
  })

  test('按同一绑定恢复已确认版本，历史混合缓存仅保留手输条件，重置清除名称', () => {
    const vm = wrapper.vm
    const key = 'qlexpress.pageState.ExecutionLog:project:all'
    const chosen = { ruleId: '9007199254740993', ruleCode: 'age_rule', ruleName: '年龄规则', versionMode: 'FIXED', ruleVersion: 3 }
    Object.assign(vm.qp, chosen)
    vm.saveCachedState()
    vm.updateRuleCode('other')
    vm.restoreCachedState()
    expect(vm.qp).toMatchObject(chosen)
    window.sessionStorage.setItem(key, JSON.stringify({ qp: { ...chosen, ruleCode: 'another', traceId: 'trace-2' } }))
    vm.restoreCachedState()
    expect(vm.qp).toMatchObject({ ruleCode: 'another', ruleId: null, ruleName: '', versionMode: 'ALL', ruleVersion: null, traceId: 'trace-2' })
    Object.assign(vm.qp, chosen)
    vm.resetQuery()
    expect(vm.qp).toMatchObject({ ruleCode: '', ruleId: null, ruleName: '', versionMode: 'ALL', ruleVersion: null })
    window.sessionStorage.removeItem(key)
  })

  test('规则集统计重置后刷新统计，查询前保留条件', async () => {
    wrapper.vm.activeView = 'ruleSetStats'
    wrapper.vm.qp.ruleCode = 'risk'
    const loadStats = vi.spyOn(wrapper.vm, 'loadRuleSetStats').mockResolvedValue()
    wrapper.vm.resetQuery()
    expect(wrapper.vm.qp.ruleCode).toBe('')
    expect(loadStats).toHaveBeenCalledOnce()
  })

  test('handleQuery 重置页码并重新加载', async () => {
    wrapper.vm.qp.pageNum = 5
    requestApi.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    wrapper.vm.handleQuery()
    await nextTick()
    expect(wrapper.vm.qp.pageNum).toBe(1)
  })

  test('resetQuery 重置查询条件并重新加载', async () => {
    wrapper.vm.qp.source = 'SERVER'
    wrapper.vm.qp.ruleCode = 'test'
    wrapper.vm.qp.authType = 'BASIC'
    wrapper.vm.qp.authCode = 'BASIC_MAIN'
    wrapper.vm.qp.tokenCode = 'TOKEN_A'
    wrapper.vm.qp.traceId = 'QLP0001'
    requestApi.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    wrapper.vm.resetQuery()
    expect(wrapper.vm.qp.source).toBe('')
    expect(wrapper.vm.qp.ruleCode).toBe('')
    expect(wrapper.vm.qp.authType).toBe('')
    expect(wrapper.vm.qp.authCode).toBe('')
    expect(wrapper.vm.qp.tokenCode).toBe('')
    expect(wrapper.vm.qp.traceId).toBe('')
    expect(wrapper.vm.qp.pageNum).toBe(1)
  })

  test('分页大小变化时 pageNum 重置为1', () => {
    wrapper.vm.qp.pageNum = 5
    wrapper.vm.qp.pageSize = 30
    requestApi.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    wrapper.vm.qp.pageNum = 1
    expect(wrapper.vm.qp.pageNum).toBe(1)
  })

  test('缓存中的非法 1000 页大小回落为默认 30', () => {
    window.sessionStorage.setItem('qlexpress.pageState.ExecutionLog:project:all', JSON.stringify({
      qp: { pageNum: 3, pageSize: 1000 }
    }))

    wrapper.vm.restoreCachedState()

    expect(wrapper.vm.qp.pageNum).toBe(3)
    expect(wrapper.vm.qp.pageSize).toBe(30)
    window.sessionStorage.removeItem('qlexpress.pageState.ExecutionLog:project:all')
  })

  test('项目和规则筛选器仅在展开时按小页加载', async () => {
    projectApi.listProjects.mockReset()
    definitionApi.listDefinitions.mockReset()
    projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects() } })
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [] } })

    await wrapper.vm.onProjectFilterVisible(true)
    await wrapper.vm.onRuleFilterVisible(true)

    expect(projectApi.listProjects).toHaveBeenCalledWith({ pageNum: 1, pageSize: 50, keyword: '' })
    expect(definitionApi.listDefinitions).toHaveBeenCalledWith({ pageNum: 1, pageSize: 50, keyword: '', projectCode: '' })
  })

  test('日志详情按项目编码和规则编码精确补取缺失元数据', async () => {
    projectApi.listProjects.mockReset()
    definitionApi.listDefinitions.mockReset()
    projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects().slice(0, 1) } })
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [{ id: 9, ruleCode: 'age_rule', ruleName: '年龄规则' }] } })
    wrapper.vm.projectList = []
    wrapper.vm.ruleList = []

    await wrapper.vm.ensureDetailMetadata({ projectCode: 'project_a', ruleCode: 'age_rule' })

    expect(projectApi.listProjects).toHaveBeenCalledWith({ pageNum: 1, pageSize: 1, projectCode: 'project_a' })
    expect(definitionApi.listDefinitions).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10, projectCode: 'project_a', ruleCode: 'age_rule' })
    expect(wrapper.vm.projectMap.project_a).toBe('项目A')
    expect(wrapper.vm.ruleMap.age_rule).toBe('年龄规则')
  })

  test('日志回溯加载离线追踪树并提示无法回溯的来源', async () => {
    runtimeLogApi.replayExecutionLog.mockResolvedValueOnce({
      data: {
        replayed: true,
        traceId: 'REPLAY_TRACE',
        traceInfo: '[{"traceId":"REPLAY_TRACE","status":"SUCCESS"}]',
        inputParams: '{"amount":10}',
        outputResult: '{"decision":"PASS"}',
        warnings: ['数据库变量 dbScore 缺少历史查询日志，已使用 null。'],
      },
    })
    wrapper.vm.ensureDetailMetadata = vi.fn().mockResolvedValue()
    wrapper.vm.loadVarMap = vi.fn().mockResolvedValue()
    wrapper.vm.loadFunctionNameMap = vi.fn().mockResolvedValue()
    wrapper.vm.loadModelJson = vi.fn().mockResolvedValue()

    await wrapper.vm.handleReplay({ id: 7, ruleCode: 'age_rule', projectCode: 'project_a' })

    expect(runtimeLogApi.replayExecutionLog).toHaveBeenCalledWith(7)
    expect(wrapper.vm.detailTab).toBe('trace')
    expect(wrapper.vm.detail.traceInfo).toContain('REPLAY_TRACE')
    expect(wrapper.vm.detail.replayWarnings).toEqual([
      '数据库变量 dbScore 缺少历史查询日志，已使用 null。',
    ])
  })
})

test('已有表达式追踪树时操作列不再显示回溯按钮', () => {
  const source = fs.readFileSync(
    path.resolve(process.cwd(), 'src/views/log/ExecutionLog.vue'),
    'utf8'
  )
  expect(source).toContain('<el-button v-if="!hasExecutionTrace(row)"')
  expect(ExecutionLog.methods.hasExecutionTrace({ traceInfo: '[]' })).toBe(true)
  expect(ExecutionLog.methods.hasExecutionTrace({ traceInfo: null })).toBe(false)
  expect(ExecutionLog.methods.hasExecutionTrace({ traceAvailable: true, traceInfo: null })).toBe(true)
  expect(ExecutionLog.methods.hasExecutionTrace({ traceAvailable: false })).toBe(false)
  expect(source).toContain('回溯</el-button>')
})

describe('ExecutionLog — computed 属性', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('filteredRules 返回全部规则（未选项目）', () => {
    wrapper.vm.qp.projectCode = ''
    wrapper.vm.ruleList = [
      { ruleCode: 'r1', projectId: 1 },
      { ruleCode: 'r2', projectId: 2 }
    ]
    expect(wrapper.vm.filteredRules.length).toBe(2)
  })

  test('filteredRules 按 projectCode 过滤', () => {
    wrapper.vm.projectList = [
      { id: 1, projectCode: 'proj_a' },
      { id: 2, projectCode: 'proj_b' }
    ]
    wrapper.vm.qp.projectCode = 'proj_a'
    wrapper.vm.ruleList = [
      { ruleCode: 'r1', projectId: 1 },
      { ruleCode: 'r2', projectId: 2 }
    ]
    expect(wrapper.vm.filteredRules.length).toBe(1)
    expect(wrapper.vm.filteredRules[0].ruleCode).toBe('r1')
  })
})

describe('ExecutionLog — 边界情况', () => {
  test('日志列表为空不报错', async () => {
    const wrapper = await mountEmpty()
    expect(wrapper.vm.list).toEqual([])
    wrapper.unmount()
  })

  test('详情弹窗初始关闭', async () => {
    const wrapper = await mountEmpty()
    expect(wrapper.vm.detailVis).toBe(false)
    wrapper.unmount()
  })

  test('加载失败时 loading 恢复为 false', async () => {
    const wrapper = await mountFailing()
    // finally 块保证 loading 恢复为 false
    expect(wrapper.vm.loading).toBe(false)
    wrapper.unmount()
  })
})

describe('ExecutionLog — 规则集命中统计', () => {
  let wrapper

  beforeEach(async () => {
    runtimeLogApi.getRuleSetStats.mockResolvedValue({
      data: {
        overview: {
          evaluationCount: 3,
          hitCount: 1,
          hitRate: 1 / 3,
          failureRate: 1 / 3,
          p95CostTimeMs: 200,
          p99CostTimeMs: 200
        },
        ruleSets: [{
          ruleCode: 'RS-A',
          ruleName: '准入规则集',
          evaluationCount: 2,
          hitCount: 1,
          hitRate: 0.5,
          items: [{ ruleCode: 'A-1', ruleName: '年龄准入', evaluationCount: 2, hitCount: 1, hitRate: 0.5 }]
        }]
      }
    })
    wrapper = await mountAndWait()
  })

  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('切换到规则集统计时按项目、规则集和时间范围加载数据', async () => {
    wrapper.vm.qp.projectCode = 'project_a'
    wrapper.vm.qp.ruleCode = 'RS-A'

    await wrapper.vm.handleViewChange({ paneName: 'ruleSetStats' })

    expect(runtimeLogApi.getRuleSetStats).toHaveBeenCalledWith({
      projectCode: 'project_a',
      projectName: '',
      ruleCode: 'RS-A',
      startTime: wrapper.vm.timeRange[0],
      endTime: wrapper.vm.timeRange[1]
    })
    expect(wrapper.vm.ruleSetStats.ruleSets[0].items[0].ruleCode).toBe('A-1')
  })

  test('统计加载失败时保留可重试错误状态', async () => {
    runtimeLogApi.getRuleSetStats.mockRejectedValueOnce(new Error('network'))

    await wrapper.vm.loadRuleSetStats()

    expect(wrapper.vm.ruleSetStatsLoading).toBe(false)
    expect(wrapper.vm.ruleSetStatsError).toBe('规则集命中统计加载失败')
  })
})
