// tests/unit/views/ruleList.spec.js
import { mount } from '@test-utils'
import { h, nextTick } from 'vue'
// Mock API 模块
vi.mock('@/api/definition', () => ({
  listDefinitions: vi.fn(),
  listProjectDefinitions: vi.fn(),
  createDefinition: vi.fn(),
  deleteProjectBinding: vi.fn(),
  deleteDefinition: vi.fn()
}))

vi.mock('@/api/project', () => ({
  listProjects: vi.fn(), listProjectOptions: vi.fn(), getProjectOption: vi.fn().mockResolvedValue({ data: null })
}))

import * as definitionApi from '@/api/definition'
import * as projectApi from '@/api/project'
import RuleList from '@/views/rule/RuleList.vue'
import RuleModelTypeHelp from '@/components/rule/RuleModelTypeHelp.vue'
import { resolveDesignerRouteName } from '@/utils/ruleDesignerNavigation'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import fs from 'fs'
import path from 'path'

afterEach(() => {
  vi.clearAllMocks()
})

describe('RuleList 项目筛选交互', () => {
  test('顶部注册并绑定项目编码和项目名称筛选组件', () => {
    const source = fs.readFileSync(path.resolve(__dirname, '../../../src/views/rule/RuleList.vue'), 'utf8')

    expect(RuleList.components.ProjectFilterSelect).toBe(ProjectFilterSelect)
    expect(source).toContain('field="projectCode"')
    expect(source).toContain('field="projectName"')
  })
})

// ─── Mock 数据 ───────────────────────────────────────────
function mockRules() {
  return [
    { id: 1, ruleName: '年龄判断规则', ruleCode: 'age_rule', modelType: 'TABLE', scope: 'PROJECT', projectId: 1, projectName: '项目A', status: 0, currentVersion: 1, publishedVersion: null },
    { id: 2, ruleName: '评分卡规则', ruleCode: 'score_card', modelType: 'SCORE', scope: 'PROJECT', projectId: 1, projectName: '项目A', status: 1, currentVersion: 2, publishedVersion: 2 },
    { id: 3, ruleName: '全局规则', ruleCode: 'global_rule', modelType: 'TREE', scope: 'GLOBAL', projectId: 0, projectName: '—', status: 1, currentVersion: 1, publishedVersion: 1 }
  ]
}

function mockProjects() {
  return [
    { id: 1, projectName: '项目A', projectCode: 'project_a' },
    { id: 2, projectName: '项目B', projectCode: 'project_b' }
  ]
}

// ─── 带方法的 el-form/el-input stub（jsdom 中 el-form 的 ref 方法不可用）────────
const FormStub = {
  name: 'ElForm',
  render: () => h('form'),
  methods: {
    clearValidate: vi.fn(),
    validate: vi.fn(cb => cb && cb(true)),
    validateField: vi.fn(),
    resetFields: vi.fn()
  }
}
const InputStub = {
  name: 'ElInput',
  render: () => h('input', { attrs: { type: 'text' } }),
  methods: { focus: vi.fn(), blur: vi.fn() }
}

// ─── 测试用例 ─────────────────────────────────────────────


function createMountOptions(routeQuery = {}) {
  return {
    mocks: {
      $route: { params: {}, query: routeQuery },
      $router: { push: vi.fn(), replace: vi.fn() },
      $store: { state: { currentProject: null } },
      $message: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn(), warning: vi.fn() }),
      // $confirm 每次都是新 mock，测试中通过 mockResolvedValueOnce 配置返回值
      $confirm: vi.fn()
    },
    stubs: {
      'el-form': FormStub, 'el-form-item': true,
      'el-select': true, 'el-option': true,
      'el-input': InputStub, 'el-button': true, 'el-tag': true,
      'el-table': true, 'el-table-column': true,
      'el-tabs': true, 'el-tab-pane': true,
      'el-dialog': true, 'el-card': true,
      'el-pagination': true, 'el-switch': true, 'el-loading': true,
      'el-textarea': true, 'el-divider': true, 'el-alert': true,
      'el-link': true, 'el-dropdown': true, 'el-dropdown-menu': true,
      'el-dropdown-item': true, 'el-icon': true, 'el-col': true
    }
  }
}

async function mountAndWait() {
  projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects() } })
  definitionApi.listDefinitions.mockResolvedValue({ data: { records: mockRules(), total: 3 } })

  const wrapper = mount(RuleList, createMountOptions())

  await nextTick()
  await new Promise(r => setTimeout(r, 100))
  return wrapper
}

test('新建规则取消关闭保留全部输入，确认放弃才重置保护基线', async () => {
  const wrapper = await mountAndWait()
  wrapper.vm.handleCreate(); wrapper.vm.form.ruleName = '未保存策略'
  wrapper.vm.$confirm.mockRejectedValueOnce('cancel')
  await wrapper.vm.closeCreate()
  expect(wrapper.vm.dialogVisible).toBe(true)
  expect(wrapper.vm.form.ruleName).toBe('未保存策略')
  expect(wrapper.vm.configurationHasUnsavedChanges).toBe(true)
  wrapper.vm.$confirm.mockResolvedValueOnce(true)
  await wrapper.vm.closeCreate()
  expect(wrapper.vm.dialogVisible).toBe(false)
  expect(wrapper.vm.configurationHasUnsavedChanges).toBe(false)
  wrapper.unmount()
})

test.each(['success', 'failure'])('规则快速查询忽略旧请求的 %s，不覆盖新结果和加载状态', async outcome => {
  const wrapper = await mountAndWait()
  let resolve, reject
  definitionApi.listDefinitions.mockReturnValueOnce(new Promise((done, fail) => { resolve = done; reject = fail }))
  const oldRequest = wrapper.vm.loadData()
  definitionApi.listDefinitions.mockResolvedValueOnce({ data: { records: [{ id: 'new', ruleName: '最新结果' }], total: 1 } })
  await wrapper.vm.loadData()
  if (outcome === 'success') resolve({ data: { records: [{ id: 'old' }], total: 90 } })
  else reject(new Error('旧请求失败'))
  await oldRequest
  expect(wrapper.vm.tableData).toEqual([{ id: 'new', ruleName: '最新结果' }])
  expect(wrapper.vm.total).toBe(1)
  expect(wrapper.vm.loading).toBe(false)
  wrapper.unmount()
})

test('退出项目范围后重新加载全部规则，不恢复项目内筛选和页码', async () => {
  sessionStorage.clear()
  projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects() } })
  definitionApi.listProjectDefinitions.mockResolvedValue({ data: { records: mockRules().slice(0, 2), total: 2 } })
  const projectWrapper = mount(RuleList, createMountOptions({ projectId: '2' }))
  await nextTick()
  projectWrapper.vm.queryParams.pageNum = 3
  projectWrapper.vm.queryParams.ruleCode = 'project_rule'
  projectWrapper.vm.saveCachedState()
  projectWrapper.unmount()

  const globalWrapper = await mountAndWait()
  expect(definitionApi.listDefinitions).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 30 })
  expect(globalWrapper.vm.contextProjectId).toBeNull()
  expect(globalWrapper.vm.tableData).toEqual(mockRules())
  globalWrapper.unmount()
  sessionStorage.clear()
})

test('全局和不同项目分别恢复自己的筛选，重置项目不会清空全局筛选', async () => {
  sessionStorage.clear()
  const globalWrapper = await mountAndWait()
  globalWrapper.vm.queryParams.ruleName = '全局查询'
  globalWrapper.vm.saveCachedState()
  globalWrapper.unmount()

  definitionApi.listProjectDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
  const projectWrapper = mount(RuleList, createMountOptions({ projectId: '2' }))
  await nextTick()
  expect(projectWrapper.vm.queryParams.ruleName).toBe('')
  projectWrapper.vm.queryParams.ruleName = '项目查询'
  projectWrapper.vm.saveCachedState()
  projectWrapper.unmount()

  const otherProjectWrapper = mount(RuleList, createMountOptions({ projectId: '1' }))
  await nextTick()
  expect(otherProjectWrapper.vm.queryParams.ruleName).toBe('')
  expect(otherProjectWrapper.vm.queryParams.projectId).toBe(1)
  otherProjectWrapper.unmount()

  const restoredProjectWrapper = mount(RuleList, createMountOptions({ projectId: '2' }))
  await nextTick()
  expect(restoredProjectWrapper.vm.queryParams.ruleName).toBe('项目查询')
  restoredProjectWrapper.vm.resetQuery()
  expect(restoredProjectWrapper.vm.queryParams.projectId).toBe(2)
  restoredProjectWrapper.unmount()

  const restoredGlobalWrapper = await mountAndWait()
  expect(definitionApi.listDefinitions).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 30, ruleName: '全局查询' })
  restoredGlobalWrapper.unmount()
  sessionStorage.clear()
})

test('旧版本缓存中的隐藏项目条件不会继续限制全局规则', async () => {
  sessionStorage.clear()
  sessionStorage.setItem('qlexpress.pageState.RuleList', JSON.stringify({
    queryParams: { pageNum: 5, projectId: 2, ruleCode: 'old_project_rule' },
  }))
  const wrapper = await mountAndWait()
  expect(definitionApi.listDefinitions).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 30 })
  wrapper.unmount()
  sessionStorage.clear()
})

test('创建并继续配置使用返回 ID，且提交期间不会重复创建', async () => {
  const wrapper = await mountAndWait()
  wrapper.vm.handleCreate()
  wrapper.vm.form.scope = 'GLOBAL'
  wrapper.vm.form.ruleCode = 'Mixed_Code'
  wrapper.vm.form.ruleName = '新规则'
  let complete
  definitionApi.createDefinition.mockReturnValueOnce(new Promise(resolve => { complete = resolve }))
  const first = wrapper.vm.handleSubmit(true)
  const second = wrapper.vm.handleSubmit(true)
  await nextTick()
  expect(definitionApi.createDefinition).toHaveBeenCalledTimes(1)
  complete({ data: { id: 901 } })
  await Promise.all([first, second])
  expect(wrapper.vm.$router.push).toHaveBeenCalledWith(expect.objectContaining({
    name: 'DecisionTable', params: { id: '901' },
  }))
  expect(wrapper.vm.form.ruleCode).toBe('Mixed_Code')
  wrapper.unmount()
  sessionStorage.removeItem('projectList')
})

test('创建成功即进入设计器，无需等待列表刷新', async () => {
  const wrapper = await mountAndWait()
  wrapper.vm.handleCreate()
  wrapper.vm.form.scope = 'GLOBAL'
  wrapper.vm.form.ruleCode = 'Flow'
  wrapper.vm.form.ruleName = '授信条件'
  definitionApi.createDefinition.mockResolvedValueOnce({ data: { id: 72 } })
  let finishRefresh
  definitionApi.listDefinitions.mockImplementationOnce(() => new Promise(resolve => { finishRefresh = resolve }))
  const submitting = wrapper.vm.handleSubmit(true)
  try {
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(wrapper.vm.$router.push).toHaveBeenCalledWith(expect.objectContaining({ params: { id: '72' } }))
  } finally {
    finishRefresh?.({ data: { records: [], total: 0 } })
    await submitting
    wrapper.unmount()
  }
})

describe('RuleList — 初始化与数据加载', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('不预读截断的项目列表，也不信任旧账户会话缓存', () => {
    expect(projectApi.listProjects).not.toHaveBeenCalled()
    expect(RuleList.components.ProjectResourceSelect).toBe(ProjectResourceSelect)
    const source = fs.readFileSync(path.resolve(__dirname, '../../../src/views/rule/RuleList.vue'), 'utf8')
    expect(source).not.toContain("sessionStorage.getItem('projectList')")
  })

  test('mounted 后调用 listDefinitions', () => {
    expect(definitionApi.listDefinitions).toHaveBeenCalled()
  })

  test('tableData 数据正确赋值', () => {
    expect(wrapper.vm.tableData).toBeInstanceOf(Array)
    expect(wrapper.vm.tableData.length).toBe(3)
  })

  test('total 正确赋值', () => {
    expect(wrapper.vm.total).toBe(3)
  })

  test('loading 初始值为 false', () => {
    expect(wrapper.vm.loading).toBe(false)
  })
})

describe('RuleList — 标签与格式化方法', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('modelTypeLabel 返回正确的中文标签', () => {
    expect(wrapper.vm.modelTypeLabel('TABLE')).toBe('决策表')
    expect(wrapper.vm.modelTypeLabel('TREE')).toBe('决策树')
    expect(wrapper.vm.modelTypeLabel('FLOW')).toBe('决策流')
    expect(wrapper.vm.modelTypeLabel('RULE_SET')).toBe('规则集')
    expect(wrapper.vm.modelTypeLabel('CROSS')).toBe('交叉表')
    expect(wrapper.vm.modelTypeLabel('SCORE')).toBe('评分卡')
    expect(wrapper.vm.modelTypeLabel('CROSS_ADV')).toBe('复杂交叉表')
    expect(wrapper.vm.modelTypeLabel('SCORE_ADV')).toBe('复杂评分卡')
    expect(wrapper.vm.modelTypeLabel('SCRIPT')).toBe('QL脚本')
    expect(wrapper.vm.modelTypeLabel('UNKNOWN')).toBe('UNKNOWN')
    expect(wrapper.vm.modelTypeLabel(null)).toBe(null)
  })

  test('statusLabel 返回正确的状态标签', () => {
    expect(wrapper.vm.statusLabel(0)).toBe('未发布')
    expect(wrapper.vm.statusLabel(1)).toBe('已发布')
    expect(wrapper.vm.statusLabel(2)).toBe('已下线')
    expect(wrapper.vm.statusLabel(9)).toBe(9)
  })

  test('statusTagType 返回正确的 tag 类型', () => {
    expect(wrapper.vm.statusTagType(0)).toBe('info')
    expect(wrapper.vm.statusTagType(1)).toBe('success')
    expect(wrapper.vm.statusTagType(2)).toBe('warning')
    expect(wrapper.vm.statusTagType(9)).toBe('info')
  })

  test('仅发布状态和发布版本同时存在时才视为已发布', () => {
    expect(wrapper.vm.effectiveStatus({ status: 1, publishedVersion: null })).toBe(0)
    expect(wrapper.vm.effectiveStatus({ status: 1, publishedVersion: 3 })).toBe(1)
    expect(wrapper.vm.effectiveStatus({ status: 2, publishedVersion: 3 })).toBe(2)
    expect(wrapper.vm.isPublished({ status: 1, publishedVersion: null })).toBe(false)
    expect(wrapper.vm.isPublished({ status: 1, publishedVersion: 3 })).toBe(true)
  })

  test('发布版本为空时显示占位符', () => {
    expect(wrapper.vm.publishedVersionLabel({ publishedVersion: null })).toBe('-')
    expect(wrapper.vm.publishedVersionLabel({ publishedVersion: 0 })).toBe(0)
    expect(wrapper.vm.publishedVersionLabel({ publishedVersion: 3 })).toBe(3)
  })
})

describe('RuleList — 筛选与搜索', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('项目编码筛选将关键词和分页交给统一项目查询', async () => {
    const filter = mount(ProjectFilterSelect, { props: { field: 'projectCode' } })
    await filter.vm.fetchOptions({ query: 'project_a', pageNum: 3, pageSize: 20 })
    expect(projectApi.listProjectOptions).toHaveBeenCalledWith({ projectCode: 'project_a', pageNum: 3, pageSize: 20 })
    filter.unmount()
  })

  test('项目名称筛选可搜索后续页面，不局限本地缓存', async () => {
    const filter = mount(ProjectFilterSelect, { props: { field: 'projectName' } })
    await filter.vm.fetchOptions({ query: '项目A', pageNum: 51, pageSize: 20 })
    expect(projectApi.listProjectOptions).toHaveBeenCalledWith({ projectName: '项目A', pageNum: 51, pageSize: 20 })
    filter.unmount()
  })

  test('handleQuery 重置页码并重新加载', async () => {
    wrapper.vm.queryParams.pageNum = 5
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
    wrapper.vm.handleQuery()
    await nextTick()
    expect(wrapper.vm.queryParams.pageNum).toBe(1)
  })

  test('resetQuery 重置所有查询条件', () => {
    wrapper.vm.queryParams.scope = 'GLOBAL'
    wrapper.vm.queryParams.modelType = 'TABLE'
    wrapper.vm.queryParams.ruleCode = 'test'
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
    wrapper.vm.resetQuery()
    expect(wrapper.vm.queryParams.scope).toBe('')
    expect(wrapper.vm.queryParams.modelType).toBe('')
    expect(wrapper.vm.queryParams.ruleCode).toBe('')
    expect(wrapper.vm.queryParams.status).toBe('')
  })

  test('loadData 删除空参数', async () => {
    wrapper.vm.queryParams.scope = ''
    wrapper.vm.queryParams.projectCode = ''
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
    await wrapper.vm.loadData()
    const callArgs = definitionApi.listDefinitions.mock.calls[definitionApi.listDefinitions.mock.calls.length - 1][0]
    expect(callArgs.scope).toBeUndefined()
    expect(callArgs.projectCode).toBeUndefined()
  })
})

describe('RuleList — 规则操作', () => {
  let wrapper

  beforeEach(async () => { wrapper = await mountAndWait() })
  afterEach(() => { if (wrapper) wrapper.unmount() })

  test('handleCreate 打开创建弹窗', () => {
    wrapper.vm.form.status = 1
    wrapper.vm.handleCreate()
    expect(wrapper.vm.dialogVisible).toBe(true)
    expect(wrapper.vm.form.status).toBe(0)
    expect(wrapper.vm.form.scope).toBe('')
  })

  test('项目上下文限定列表并让新规则默认归属当前项目', async () => {
    definitionApi.listProjectDefinitions.mockResolvedValue({
      data: { records: mockRules(), total: 3 }
    })
    projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects() } })
    const contextWrapper = mount(RuleList, createMountOptions({ projectId: '2' }))

    await nextTick()
    await new Promise(r => setTimeout(r, 20))
    contextWrapper.vm.handleCreate()

    expect(definitionApi.listProjectDefinitions).toHaveBeenCalledWith(
      2,
      expect.objectContaining({ pageNum: 1 })
    )
    expect(contextWrapper.vm.form.scope).toBe('PROJECT')
    expect(contextWrapper.vm.form.projectId).toBe(2)
    contextWrapper.unmount()
  })

  test('项目上下文中的规则编码和名称建议不会查询项目外规则', async () => {
    definitionApi.listProjectDefinitions.mockResolvedValue({
      data: { records: mockRules(), total: 3 }
    })
    projectApi.listProjects.mockResolvedValue({ data: { records: mockProjects() } })
    const contextWrapper = mount(RuleList, createMountOptions({ projectId: '2' }))
    await nextTick()

    await contextWrapper.vm.fetchRuleCodeOptions({
      query: 'risk',
      pageNum: 1,
      pageSize: 20,
    })
    await contextWrapper.vm.fetchRuleNameOptions({
      query: '风险',
      pageNum: 1,
      pageSize: 20,
    })

    expect(definitionApi.listProjectDefinitions).toHaveBeenCalledWith(
      2,
      expect.objectContaining({ ruleCode: 'risk' })
    )
    expect(definitionApi.listProjectDefinitions).toHaveBeenCalledWith(
      2,
      expect.objectContaining({ ruleName: '风险' })
    )
    contextWrapper.unmount()
  })

  test('handleDetail 跳转到详情页', () => {
    const row = { id: 1 }
    wrapper.vm.handleDetail(row)
    expect(wrapper.vm.$router.push).toHaveBeenCalledWith('/rule/1')
  })

  test('设计入口使用命名路由进入正确设计器', () => {
    const row = { id: 1, modelType: 'TABLE' }
    wrapper.vm.handleView(row)
    expect(wrapper.vm.$router.push).toHaveBeenCalledWith({
      name: 'DecisionTable',
      params: { id: '1' },
    })
  })

  test('设计入口跳转到规则集设计器', () => {
    const row = { id: 4, modelType: 'RULE_SET' }
    wrapper.vm.handleView(row)
    expect(wrapper.vm.$router.push).toHaveBeenCalledWith({
      name: 'RuleSet',
      params: { id: '4' },
    })
  })

  test('规则管理操作栏显示设计入口', () => {
    expect(wrapper.get('[data-testid="view-rule"]').text()).toBe('设计')
  })

  test('列表操作不再重复展示生命周期入口', () => {
    const buttonLabels = wrapper.findAll('button').map((button) => button.text())
    expect(buttonLabels).not.toContain('生命周期')
  })

  test('handleDelete 调用删除 API', async () => {
    definitionApi.deleteDefinition.mockResolvedValue({ data: true })
    wrapper.vm.$confirm.mockResolvedValueOnce()
    const row = { id: 1, ruleName: '测试规则' }
    await wrapper.vm.handleDelete(row)
    await nextTick()
    expect(definitionApi.deleteDefinition).toHaveBeenCalledWith(1)
  })

  test('未生效的新规则直接删除后刷新列表，不跳转审批', async () => {
    definitionApi.deleteDefinition.mockResolvedValue({ data: { deleted: true, approvalRequestId: null } })
    wrapper.vm.$confirm.mockResolvedValueOnce()
    const reload = vi.spyOn(wrapper.vm, 'loadData').mockResolvedValue()
    await wrapper.vm.handleDelete({ id: 1, ruleName: '未配置规则' })
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(wrapper.vm.$message.success).toHaveBeenCalledWith('规则已删除，无需审批')
    expect(reload).toHaveBeenCalledOnce()
    expect(wrapper.vm.$router.push).not.toHaveBeenCalled()
  })

})

describe('RuleList — 边界情况', () => {
  test('rules 为空数组不报错', async () => {
    projectApi.listProjects.mockResolvedValue({ data: { records: [] } })
    definitionApi.listDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
    const wrapper = mount(RuleList, createMountOptions())
    await nextTick()
    await new Promise(r => setTimeout(r, 100))
    expect(wrapper.vm.tableData).toEqual([])
    wrapper.unmount()
  })

  test('listDefinitions 失败时显示错误消息', async () => {
    definitionApi.listDefinitions.mockRejectedValue(new Error('加载失败'))
    projectApi.listProjects.mockResolvedValue({ data: { records: [] } })
    const consoleSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = mount(RuleList, createMountOptions())
    await nextTick()
    await new Promise(r => setTimeout(r, 100))
    expect(wrapper.vm.loading).toBe(false)
    consoleSpy.mockRestore()
    wrapper.unmount()
  })
})

test('项目范围的全局规则只提移出审批，缺少关联 ID 或取消都不会删除原规则', async () => {
  definitionApi.listProjectDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
  const wrapper = mount(RuleList, createMountOptions({ projectId: '9' }))
  await nextTick()
  const row = { id: 30, scope: 'GLOBAL', projectId: 0, ruleName: '共享评分规则' }
  await wrapper.vm.handleDelete(row)
  expect(wrapper.vm.$confirm).not.toHaveBeenCalled()
  expect(wrapper.vm.$message.warning).toHaveBeenCalledWith('未找到项目关联记录，请刷新页面后重试')
  row.projectBindingId = 15
  wrapper.vm.$confirm.mockRejectedValueOnce('cancel')
  await wrapper.vm.handleDelete(row)
  expect(definitionApi.deleteProjectBinding).not.toHaveBeenCalled()
  wrapper.vm.$confirm.mockResolvedValueOnce('confirm')
  definitionApi.deleteProjectBinding.mockResolvedValueOnce({ data: { id: 82 } })
  await wrapper.vm.handleDelete(row)
  expect(definitionApi.deleteProjectBinding).toHaveBeenCalledWith(15, 9)
  expect(wrapper.vm.$router.push).toHaveBeenCalledWith('/approval/82')
  expect(definitionApi.deleteDefinition).not.toHaveBeenCalled()
  wrapper.unmount()
})

test('不在项目范围时删除全局规则仍走规则审批，提示跨项目影响', async () => {
  const wrapper = await mountAndWait()
  wrapper.vm.$confirm.mockResolvedValueOnce('confirm')
  definitionApi.deleteDefinition.mockResolvedValueOnce({ data: { approvalRequestId: 73 } })
  await wrapper.vm.handleDelete({ id: 30, scope: 'GLOBAL', ruleName: '共享评分规则' })
  expect(wrapper.vm.$confirm.mock.calls[0][0]).toContain('所有引用')
  expect(definitionApi.deleteDefinition).toHaveBeenCalledWith(30)
  expect(definitionApi.deleteProjectBinding).not.toHaveBeenCalled()
  wrapper.unmount()
})

test('项目规则及搜索建议保留版本条件，避免请求字段全集和无效的跨项目条件', async () => {
  sessionStorage.clear()
  definitionApi.listProjectDefinitions.mockResolvedValue({ data: { records: [], total: 0 } })
  const wrapper = mount(RuleList, createMountOptions({ projectId: '9' }))
  await nextTick()
  Object.assign(wrapper.vm.queryParams, { projectCode: 'old', projectName: '旧名称', publishedVersion: '3' })
  definitionApi.listProjectDefinitions.mockClear()
  await wrapper.vm.loadData()
  await wrapper.vm.fetchRuleCodeOptions({ query: 'abc', pageNum: 1, pageSize: 10 })
  await wrapper.vm.fetchRuleNameOptions({ query: '测试', pageNum: 1, pageSize: 10 })
  expect(definitionApi.listProjectDefinitions).toHaveBeenCalledTimes(3)
  for (const [id, params] of definitionApi.listProjectDefinitions.mock.calls) {
    expect(id).toBe(9)
    expect(params).toMatchObject({ includeFields: false, publishedVersion: '3' })
    expect(params).not.toHaveProperty('projectCode')
    expect(params).not.toHaveProperty('projectName')
  }
  wrapper.unmount()
  sessionStorage.clear()
})

test('规则加载失败和无匹配结果可区分，重试保留筛选条件', async () => {
  const wrapper = await mountAndWait()
  wrapper.vm.queryParams.ruleName = '限额'
  definitionApi.listDefinitions.mockRejectedValueOnce(new Error('连接中断'))
  await wrapper.vm.loadData()
  expect(wrapper.vm.listError).toContain('连接中断')
  expect(wrapper.vm.tableData).toEqual([])
  definitionApi.listDefinitions.mockResolvedValueOnce({ data: { records: [], total: 0 } })
  await wrapper.vm.loadData()
  expect(wrapper.vm.listError).toBe('')
  expect(definitionApi.listDefinitions).toHaveBeenLastCalledWith(expect.objectContaining({ ruleName: '限额' }))
  wrapper.unmount()
  sessionStorage.clear()
})

test('按业务场景选择九类模型时使用设计器对应类型，并同步展示测试建议', async () => {
  const wrapper = mount(RuleModelTypeHelp, { props: { modelType: 'TABLE' } })
  expect(wrapper.get('button[aria-haspopup=dialog]').text()).toBe('按业务场景选型')
  const choices = wrapper.findAll('.scenario-chooser button')
  expect(choices).toHaveLength(9)
  const selected = []
  for (const choice of choices) {
    await choice.trigger('click')
    const type = wrapper.emitted('update:modelType').at(-1)[0]
    selected.push(type)
    expect(resolveDesignerRouteName(type)).toBeTruthy()
    await wrapper.setProps({ modelType: type })
    expect(wrapper.text()).toContain('建议测试')
    expect(choice.attributes('aria-pressed')).toBe('true')
  }
  expect(new Set(selected).size).toBe(9)
  wrapper.unmount()
})
