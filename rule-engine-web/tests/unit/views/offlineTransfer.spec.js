import { shallowMount } from '@test-utils'
import { nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

vi.mock('@/api/transfer', () => ({
  transferProjectSet: vi.fn(),
  exportResourceTransfer: vi.fn(),
  listTransferResources: vi.fn(),
  listTransferVersionCandidates: vi.fn(),
  previewResourceTransfer: vi.fn(),
  importResourceTransfer: vi.fn(),
  listTransferLogs: vi.fn(),
  getTransferLog: vi.fn(),
  getTransferLogLineage: vi.fn(),
}))

vi.mock('@/api/lineage', () => ({
  getLineageGraph: vi.fn(),
}))

vi.mock('@/utils/restoreProjectSet', () => ({ restorePublishedStep: vi.fn() }))
vi.mock('@/api/transferTask', async importOriginal => ({ ...(await importOriginal()), executeTransferTask: vi.fn() }))
import { executeTransferTask } from '@/api/transferTask'
import { restorePublishedStep } from '@/utils/restoreProjectSet'
import * as transferApi from '@/api/transfer'
import * as lineageApi from '@/api/lineage'
import { listProjects } from '@/api/project'
import OfflineTransfer from '@/views/transfer/OfflineTransfer.vue'

describe('OfflineTransfer', () => {
  test('编辑去向保留正在上传的原包，换包后迟到清单不能污染当前目标', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    let resolveFirst, resolveSecond
    executeTransferTask.mockReturnValueOnce(new Promise(resolve => { resolveFirst = resolve }))
      .mockReturnValueOnce(new Promise(resolve => { resolveSecond = resolve }))
    const first = vm.selectFile({ raw: new File(['first'], 'first.zip') })
    const activity = vm.importActivity
    vm.options.createProject = true
    vm.options.projectCode = 'Target'
    expect(activity.controller.signal.aborted).toBe(false)
    expect(vm.importStep).toBe(0)
    const second = vm.selectFile({ raw: new File(['next'], 'next.project-set.zip') })
    expect(activity.controller.signal.aborted).toBe(true)
    resolveFirst({ data: { members: [{ code: 'Old' }] } })
    await first
    expect(vm.inspecting).toBe(true)
    expect(vm.inventory).toEqual([])
    vm.options.skipTestCases = true
    resolveSecond({ data: { members: [{ code: 'New' }] } })
    await second
    expect(vm.importStep).toBe(1)
    expect(vm.setMemberCodes).toEqual(['New'])
    expect(vm.options.skipTestCases).toBe(true)
    wrapper.unmount()
  })

  test('合集更新逐成员显式绑定目标，未选目标、重复目标及过期预检都不能确认', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    const file = new File(['mixed'], 'mixed.project-set.zip')
    vm.selectFile({ raw: file })
    const projects = ['A', 'B'].map(code => ({ code, issues: [], resourceUpdates: ['RULE · base'] }))
    const report = { digest: 'hash', projects, ready: true }
    transferApi.transferProjectSet.mockResolvedValue({ data: report })
    await vm.reviewSet()
    expect(vm.setMemberCodes).toEqual(['A', 'B'])
    vm.setMemberUpdate('A', true)
    await vm.reviewSet()
    expect(transferApi.transferProjectSet).toHaveBeenCalledTimes(1)
    vm.setTargetsDraft.A = '9007199254740993'
    vm.setMemberUpdate('B', true)
    vm.setTargetsDraft.B = '9007199254740993'
    expect(vm.setTargetIssue).toContain('同一个目标项目')
    vm.setMemberUpdate('B', false)
    await vm.submitReview(choices)
    expect(submits()).toHaveLength(0)
    await vm.reviewSet()
    expect(transferApi.transferProjectSet).toHaveBeenLastCalledWith(file, null, expect.anything(), 98, { A: '9007199254740993' }, false)
    executeTransferTask.mockResolvedValueOnce(checked('hash', true))
    await vm.submitReview(choices)
    expect(submits()[0][0].options.setTargets).toEqual({ A: '9007199254740993' })
    expect(vm.planReceipt.approvalRequestId).toBe(8)
    vm.selectFile({ raw: new File(['other'], 'other.project-set.zip') })
    expect(vm.setMemberCodes).toEqual([])
    expect(vm.setTargetsDraft).toEqual({})
    wrapper.unmount()
  })
  test('合集按项目展示同号源资源，导入失败后保留预检血缘并要求重新预检', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    vm.selectFile({ raw: new File(['set'], 'sample.project-set.zip') })
    const projects = ['A', 'B'].map(code => ({
      code, resources: 2, issues: [], lineage: { roots: ['RULE:1'], resources: [
        { key: 'RULE:1', resourceCode: code, resourceType: 'RULE', references: [{ targetKey: 'VARIABLE:1', path: '/varId' }] },
        { key: 'VARIABLE:1', resourceType: 'VARIABLE', resourceCode: code + '_input', references: [] },
      ] },
    }))
    transferApi.transferProjectSet.mockResolvedValueOnce({ data: { digest: 'set', ready: true, projects } })
    await vm.reviewSet()
    expect(vm.offlineLineageGraph?.startNode.label).toBe('A')
    vm.selectLineageProject('B')
    expect(vm.offlineLineageGraph.nodes.map(node => node.label).sort()).toEqual(['B', 'B_input'])
    expect(vm.offlineLineageGraph.edges).toEqual([{ from: 'VARIABLE:1', to: 'RULE:1', label: '/varId' }])
    executeTransferTask.mockRejectedValueOnce(new Error('转换函数参数数量应为 5，实际为 7'))
    await vm.submitReview(choices)
    expect(vm.previewError).toContain('参数数量')
    expect(vm.planReceipt).toBeNull()
    expect(vm.offlineLineageGraph.startNode.label).toBe('B')
    vm.selectFile({ raw: new File(['next'], 'other.project-set.zip') })
    expect(vm.offlineLineageGraph).toBeNull()
    wrapper.unmount()
  })
  test('按合集成员折叠重复预检问题并显示各原因的出现次数', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    vm.selectFile({ raw: new File(['set'], 'credit.project-set.zip') })
    const projects = [{ code: 'Credit', issues: ['同编码资源冲突', '同编码资源冲突', '缺少目标函数库'] }]
    transferApi.transferProjectSet.mockResolvedValueOnce({ data: { digest: 'set', ready: false, projects } })
    await vm.reviewSet()
    const panel = wrapper.find('details.set-issues')
    expect(panel.exists()).toBe(true)
    expect(panel.element.open).toBe(false)
    expect(panel.find('summary').text()).toContain('3 项')
    expect(panel.findAll('li').map(item => item.text())).toEqual(['同编码资源冲突（2 项）', '缺少目标函数库'])
    wrapper.unmount()
  })
  test.each([{ applied: false, digest: 'set' }, { applied: true, digest: 'other' }])('合集必须验证原包摘要并取得审批单：%o', async result => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    vm.selectFile({ raw: new File(['set'], 'sample.project-set.zip') })
    const projects = [{ code: 'Credit', issues: [] }]
    transferApi.transferProjectSet.mockResolvedValueOnce({ data: { digest: 'set', ready: true, projects } })
    await vm.reviewSet()
    executeTransferTask.mockResolvedValueOnce(checked(result.digest, true)).mockResolvedValueOnce({ data: { ...result, projects } })
    await vm.submitReview(choices)
    expect(vm.previewError).toContain('审批申请未创建')
    expect(vm.setResult.applied).not.toBe(true)
    expect(vm.planReceipt).toBeNull()
    expect(vm.setMemberCodes).toEqual(['Credit'])
    wrapper.unmount()
  })
  test('模型扫描预检未通过时保留资源预览，阻止确认导入', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.importFile = new File(['model'], 'models.zip')
    wrapper.vm.previewFile = wrapper.vm.importFile
    wrapper.vm.preview = { packageDigest: 'model-digest', modelScanIssue: '请配置 UPLOAD_ANTIVIRUS_HOST' }
    wrapper.vm.previewOptionsSignature = wrapper.vm.optionsSignature
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    await wrapper.vm.submitReview(choices)
    expect(submits()).toHaveLength(0)
    wrapper.vm.preview = { packageDigest: 'model-digest' }
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    wrapper.unmount()
  })

  test('版本映射未通过或变更后必须重新预检才能导入', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.importFile = new File(['data'], 'versions.zip')
    wrapper.vm.previewFile = wrapper.vm.importFile
    wrapper.vm.preview = { packageDigest: 'digest', versionAssociations: [{ referenceKey: 'RULE:1|/operand', valid: false }] }
    wrapper.vm.previewOptionsSignature = wrapper.vm.optionsSignature
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    wrapper.vm.preview.versionAssociations[0].valid = true
    await nextTick()
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    wrapper.vm.preview.missingFunctionLibraries = ['缺少已部署的函数扩展']
    await nextTick()
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    wrapper.vm.preview.missingFunctionLibraries = []
    await nextTick()
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    // A binding change invalidates the signature even if the earlier response was valid.
    wrapper.vm.versionBindingsDraft['RULE:1|/operand'] = { resourceId: '50', versionId: '80', expectedSnapshotId: '81' }
    await nextTick()
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    expect(wrapper.vm.normalizedOptions().versionBindings['RULE:1|/operand'].expectedSnapshotId).toBe('81')
    wrapper.unmount()
  })
  const choices = [{ key: 'RULE:1', member: '', action: 'NEW_VERSION', latest: false, delivery: 'DRAFT' }]
  const submits = () => executeTransferTask.mock.calls.filter(([task]) => ['PLAN_SUBMIT', 'SET_PLAN_SUBMIT'].includes(task.operation))
  function checked(digest, set = false, extra = {}) {
    return { data: set ? { digest, projects: [], ready: true, ...extra } : { packageDigest: digest, ...extra } }
  }
  beforeEach(() => {
    vi.clearAllMocks()
    executeTransferTask.mockReset().mockImplementation(async ({ operation }) => {
      if (operation.endsWith('INSPECT')) return { data: {} }
      if (operation.endsWith('PLAN_SUBMIT')) return { data: { planId: 7, approvalRequestId: 8, planStatus: 'PENDING' } }
      return checked('digest-1', operation === 'SET_PREVIEW')
    })
    transferApi.listTransferResources.mockReset().mockResolvedValue({ data: { records: [], total: 0 } })
    transferApi.previewResourceTransfer.mockReset().mockResolvedValue({
      data: { packageDigest: 'digest-1', conflictCount: 0, resources: [], roots: [] },
    })
    transferApi.importResourceTransfer.mockReset().mockResolvedValue({ data: { status: 'APPLIED' } })
    transferApi.listTransferLogs.mockReset().mockResolvedValue({ data: { records: [], total: 0 } })
    transferApi.getTransferLog.mockReset().mockResolvedValue({ data: null })
    transferApi.getTransferLogLineage.mockReset().mockResolvedValue({ data: { nodes: [], edges: [] } })
    lineageApi.getLineageGraph.mockReset().mockResolvedValue({ data: { nodes: [], edges: [] } })
    ElMessageBox.confirm.mockReset().mockResolvedValue('confirm')
  })

  test('导出根资源使用名称编码候选并保留稳定 ID', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    transferApi.listTransferResources.mockResolvedValueOnce({ data: { records: [
      { id: 101, code: 'Risk_Mixed', label: '授信判断', displayName: '授信判断 (Risk_Mixed)', scope: 'GLOBAL' },
    ], total: 1 } })
    const result = await wrapper.vm.fetchRootOptions(root, { query: '授信', pageNum: 1, pageSize: 20 })
    expect(transferApi.listTransferResources).toHaveBeenCalledWith({ nodeType: 'RULE', keyword: '授信', pageNum: 1, pageSize: 20 })
    expect(result.records).toEqual([{ id: 101, label: '授信判断 (Risk_Mixed) · 全局' }])
    expect(wrapper.find('input[placeholder="资源 ID"]').exists()).toBe(false)
    const selector = wrapper.findAllComponents({ name: 'RemoteFilterSelect' })[0]
    selector.vm.$emit('update:value', result.records[0].id)
    await nextTick()
    expect(root.resourceId).toBe(101)
    wrapper.unmount()
  })

  test.each([
    ['PROJECT', 'PROJECT'], ['RULE', 'RULE'], ['VARIABLE', 'VARIABLE'], ['DATA_OBJECT', 'DATA_OBJECT'],
    ['FUNCTION', 'FUNCTION'], ['MODEL', 'MODEL'], ['EXPERIMENT', 'EXPERIMENT'],
    ['DATABASE', 'DB'], ['EXTERNAL_DATASOURCE', 'DATASOURCE'], ['EXTERNAL_API', 'API'], ['LIST_LIBRARY', 'LIST'],
  ])('%s 检索转换类型但不转换名称编码，支持翻页并区分项目归属', async (resourceType, nodeType) => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    root.resourceType = resourceType
    transferApi.listTransferResources.mockResolvedValueOnce({ data: { records: [
      { id: 31, displayName: '同名配置 (Mixed_Case)', scope: 'PROJECT', projectId: 3, projectName: '授信项目', projectCode: 'credit' },
    ], total: 41 } })
    const result = await wrapper.vm.fetchRootOptions(root, { query: 'Mixed_Case', pageNum: 2, pageSize: 20 })
    expect(transferApi.listTransferResources).toHaveBeenCalledWith({ nodeType, keyword: 'Mixed_Case', pageNum: 2, pageSize: 20 })
    expect(result.total).toBe(41)
    expect(result.records[0]).toEqual({ id: 31, label: resourceType === 'PROJECT'
      ? '同名配置 (Mixed_Case)' : '同名配置 (Mixed_Case) · 授信项目 / credit' })
    wrapper.unmount()
  })

  test('资源类型切换清除旧 ID 并重建候选选择器', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    root.resourceId = 101
    const oldSelector = wrapper.findAllComponents({ name: 'RemoteFilterSelect' })[0].vm
    wrapper.findComponent('.root-type').vm.$emit('update:modelValue', 'MODEL')
    wrapper.findComponent('.root-type').vm.$emit('change', 'MODEL')
    await nextTick()
    expect(root.resourceType).toBe('MODEL')
    expect(root.resourceId).toBe('')
    expect(wrapper.findAllComponents({ name: 'RemoteFilterSelect' })[0].vm).not.toBe(oldSelector)
    wrapper.unmount()
  })

  test('删除中间根资源后其他行保持身份，新行不复用旧候选', () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.addRoot()
    wrapper.vm.addRoot()
    const keys = wrapper.vm.roots.map(root => root.key)
    expect(new Set(keys).size).toBe(3)
    wrapper.vm.roots[2].resourceId = 23
    wrapper.vm.removeRoot(1)
    wrapper.vm.addRoot()
    expect(wrapper.vm.roots[1]).toMatchObject({ key: keys[2], resourceId: 23 })
    expect(keys).not.toContain(wrapper.vm.roots[2].key)
    wrapper.unmount()
  })

  test('同类型重复选择会清除当前选择，其他类型同 ID 可以保留', () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.roots[0].resourceId = 12
    wrapper.vm.addRoot()
    const second = wrapper.vm.roots[1]
    second.resourceId = 12
    wrapper.vm.onRootSelectionChange(second)
    expect(second.resourceId).toBe('')
    expect(ElMessage.warning).toHaveBeenCalledWith('该资源已添加，请选择其他资源')
    second.resourceType = 'MODEL'
    second.resourceId = 12
    wrapper.vm.onRootSelectionChange(second)
    expect(second.resourceId).toBe(12)
    wrapper.unmount()
  })

  test('候选加载失败可重试，旧类型的迟到错误不污染新类型', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    transferApi.listTransferResources.mockRejectedValueOnce(new Error('服务不可用'))
    await expect(wrapper.vm.fetchRootOptions(root, { query: '', pageNum: 1 })).rejects.toThrow('服务不可用')
    expect(root.loadError).toContain('重新展开')
    await wrapper.vm.fetchRootOptions(root, { query: 'risk', pageNum: 1 })
    expect(root.loadError).toBe('')
    let rejectOld
    transferApi.listTransferResources.mockReturnValueOnce(new Promise((resolve, reject) => { rejectOld = reject }))
    const pending = wrapper.vm.fetchRootOptions(root, { query: 'old', pageNum: 1 })
    root.resourceType = 'MODEL'
    wrapper.vm.onRootTypeChange(root)
    rejectOld(new Error('旧请求失败'))
    await expect(pending).rejects.toThrow('旧请求失败')
    expect(root.loadError).toBe('')
    wrapper.unmount()
  })

  test('未选择候选不能导出，导出失败展示可重试错误且释放忙状态', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    await wrapper.vm.exportPackage()
    expect(transferApi.exportResourceTransfer).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith('请为每一行选择要导出的资源')
    wrapper.vm.roots[0].resourceId = 101
    transferApi.exportResourceTransfer.mockRejectedValueOnce(new Error('配置包生成失败'))
    await wrapper.vm.exportPackage()
    expect(wrapper.vm.exportError).toBe('配置包生成失败')
    expect(wrapper.vm.exporting).toBe(false)
    wrapper.unmount()
  })

  test('关闭上游依赖选项时只导出当前选择的根资源', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.roots[0].resourceId = 101
    wrapper.vm.exportOnlySelected = true
    transferApi.exportResourceTransfer.mockResolvedValueOnce({ data: new Blob(['zip']) })
    await wrapper.vm.exportPackage()
    expect(transferApi.exportResourceTransfer).toHaveBeenCalledWith(
      [{ resourceType: 'RULE', resourceId: 101, versionMode: 'LATEST' }],
      { includeDependencies: false }, expect.objectContaining({ title: '导出配置' }),
    )
    wrapper.unmount()
  })

  test('选择导出根资源后按稳定 ID 请求血缘图', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.roots[0].resourceType = 'RULE'
    wrapper.vm.roots[0].resourceId = 101
    await wrapper.vm.onRootSelectionChange(wrapper.vm.roots[0])
    expect(lineageApi.getLineageGraph).toHaveBeenCalledWith({
      nodeType: 'RULE', nodeId: 101, direction: 'ALL', maxDepth: 2,
    })
    wrapper.unmount()
  })

  test('导出选择保留相邻大整数 ID，迟到的当前图不能覆盖后来选择的资源', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    let finishOld
    lineageApi.getLineageGraph.mockImplementationOnce(() => new Promise(resolve => { finishOld = resolve }))
    root.resourceId = '9007199254740993'
    const old = wrapper.vm.loadExportLineage(root)
    const firstId = lineageApi.getLineageGraph.mock.calls[0][0].nodeId
    root.resourceId = '9007199254740992'
    wrapper.vm.selectedExportRootKey = root.key
    const current = { startNode: { id: 'RULE:' + root.resourceId, versionLabel: 'v3' }, nodes: [], edges: [] }
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: current })
    await wrapper.vm.loadExportLineage(root)
    finishOld({ data: { startNode: { id: 'RULE:9007199254740993' } } })
    await old
    expect(firstId).toBe('9007199254740993')
    expect(wrapper.vm.exportLineageGraph).toEqual(current)
    wrapper.unmount()
  })

  test('选择导出历史版本时，源环境当前血缘节点保留实际版本', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const root = wrapper.vm.roots[0]
    root.resourceId = 101
    root.versionSelection = { versionMode: 'FIXED', versionId: 12 }
    root.versionLabel = '指定 v1'
    wrapper.vm.selectedExportRootKey = root.key
    const startNode = { id: 'RULE:101', versionLabel: 'v3' }
    lineageApi.getLineageGraph.mockResolvedValueOnce({ data: { startNode, nodes: [startNode], edges: [] } })
    await wrapper.vm.loadExportLineage(root)
    expect(wrapper.vm.exportLineageGraph.startNode.versionLabel).toBe('v3')
    expect(root.versionSelection.versionId).toBe(12)
    root.versionSelection.versionId = '9007199254740993'
    transferApi.exportResourceTransfer.mockResolvedValueOnce({ data: new Blob(['fixed']) })
    await wrapper.vm.exportPackage()
    expect(transferApi.exportResourceTransfer.mock.calls[0][0]).toEqual([
      { resourceType: 'RULE', resourceId: 101, versionMode: 'FIXED', versionId: '9007199254740993' },
    ])
    wrapper.unmount()
  })

  async function previewGlobal() {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.selectFile({ raw: new File(['zip'], 'transfer.zip') })
    wrapper.vm.options.targetScope = 'GLOBAL'
    await nextTick()
    await wrapper.vm.previewPackage()
    return wrapper
  }

  test('普通包首次预检使用独立全局去向，切换项目不沿用原项目资源、字段和版本', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    const file = new File(['zip'], 'single.zip')
    await vm.selectFile({ raw: file })
    vm.options.targetProjectId = '11'
    vm.globalMode = 'EXISTING'
    vm.globalTarget = '9007199254740993'
    await vm.previewPackage()
    expect(transferApi.previewResourceTransfer).toHaveBeenCalledWith(file, expect.objectContaining({
      decisions: { projects: {}, global: { mode: 'EXISTING', projectId: '9007199254740993' }, rows: null },
    }), expect.anything())
    vm.resourceBindingsDraft = { 'VARIABLE:7': '55' }
    vm.fieldBindingsDraft = { ref: '90' }
    vm.versionBindingsDraft = { ref: { versionId: '91' } }
    vm.options.targetProjectId = '12'
    expect(vm.preview).toBeNull()
    expect(vm.normalizedOptions()).toMatchObject({ targetProjectId: '12', resourceBindings: {}, fieldBindings: {}, versionBindings: {}, resourceActions: {} })
    await vm.selectFile({ raw: new File(['other'], 'other.zip') })
    expect(vm.scopeDecisions().global).toEqual({ mode: 'GLOBAL' })
    wrapper.unmount()
  })

  test('合集跳过的成员不参与已有项目预检，未指定的全局目标不提交', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    executeTransferTask.mockResolvedValueOnce({ data: { members: [{ code: 'A' }, { code: 'B' }] } })
    await vm.selectFile({ raw: new File(['zip'], 'two.project-set.zip') })
    vm.setMemberUpdate('A', true)
    vm.skipProject('A', true)
    vm.setTargetsDraft.B = '123'
    vm.globalMode = 'EXISTING'
    await vm.reviewSet()
    expect(executeTransferTask).toHaveBeenCalledTimes(1)
    vm.globalTarget = '456'
    await vm.reviewSet()
    const options = executeTransferTask.mock.calls[1][0].options
    expect(options.setTargets).toEqual({ B: '123' })
    expect(options.decisions.projects.A).toEqual({ mode: 'SKIP' })
    wrapper.unmount()
  })

  test('首次预检带回依赖和逐项策略后即可确认导入，手工改选仍需重新预检', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.selectFile({ raw: new File(['zip'], 'transfer.zip') })
    wrapper.vm.options.targetScope = 'GLOBAL'
    const report = { packageDigest: 'project-with-dependencies', roots: ['RULE:1'],
      resources: [{ key: 'VARIABLE:7', resourceType: 'VARIABLE' },
        { key: 'RULE:1', resourceType: 'RULE', selectedAction: 'SUFFIX', reviewable: true }],
      selectedResourceKeys: ['VARIABLE:7', 'RULE:1'] }
    transferApi.previewResourceTransfer.mockResolvedValue({ data: report })
    await wrapper.vm.previewPackage()
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    wrapper.vm.selectedResourceKeysDraft = ['RULE:1']
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    wrapper.vm.selectedResourceKeysDraft = ['VARIABLE:7', 'RULE:1']
    wrapper.vm.versionBindingsDraft = { ref: { resourceId: '40', versionId: '41', expectedSnapshotId: '41' } }
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    wrapper.vm.versionBindingsDraft = {}
    executeTransferTask.mockResolvedValueOnce(checked(report.packageDigest))
    await wrapper.vm.submitReview(choices)
    expect(submits()[0][0].options).toMatchObject({ selectedResourceKeys: ['VARIABLE:7', 'RULE:1'], resourceActions: {}, decisions: { rows: choices } })
    wrapper.unmount()
  })

  test.each([
    ['targetScope', 'PROJECT'], ['targetProjectId', '9'], ['createProject', true],
    ['projectCode', 'changed'], ['projectName', '变更项目'], ['suffix', '_other'], ['publishRules', true],
    ['skipTestCases', true], ['resourcePolicy', 'OVERWRITE'], ['variablePolicy', 'SUFFIX'], ['updateFunctions', true],
  ])('预检后修改 %s 必须重新预检', async (key, value) => {
    const wrapper = await previewGlobal()
    expect(wrapper.vm.preview).not.toBeNull()
    wrapper.vm.options[key] = value
    await nextTick()
    expect(wrapper.vm.preview).toBeNull()
    wrapper.unmount()
  })

  test('没有预检时即使直接调用提交方法也不能导入', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.selectFile({ raw: new File(['zip'], 'transfer.zip') })
    wrapper.vm.options.targetScope = 'GLOBAL'
    await wrapper.vm.submitReview(choices)
    expect(ElMessageBox.confirm).not.toHaveBeenCalled()
    expect(submits()).toHaveLength(0)
    wrapper.unmount()
  })

  test.each(['FUNCTION_UPDATE_REQUIRED', 'FUNCTION_INCOMPATIBLE'])('函数预检返回 %s 时禁止导入', async conflictType => {
    const wrapper = await previewGlobal()
    wrapper.vm.preview.conflicts = [{ conflictType }]
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    await wrapper.vm.submitReview(choices)
    expect(submits()).toHaveLength(0)
    wrapper.unmount()
  })

  test('项目合集切换固定用例选项会丢弃迟到的预检，也不能复用确认弹窗中的旧摘要', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    const file = new File(['set'], 'functions.project-set.zip')
    vm.selectFile({ raw: file })
    const result = { data: { digest: 'digest', ready: true, projects: [] } }
    let finishPreview
    transferApi.transferProjectSet.mockReturnValueOnce(new Promise(resolve => { finishPreview = resolve }))
    const pending = vm.reviewSet()
    expect(transferApi.transferProjectSet).toHaveBeenLastCalledWith(file, null, expect.anything(), 98, {}, false)
    vm.options.skipTestCases = true
    finishPreview(result)
    await pending
    expect(vm.setResult).toBeNull()
    transferApi.transferProjectSet.mockResolvedValueOnce(result)
    await vm.reviewSet()
    expect(transferApi.transferProjectSet).toHaveBeenLastCalledWith(file, null, expect.anything(), 98, {}, true)
    let confirm
    executeTransferTask.mockReturnValueOnce(new Promise(resolve => { confirm = resolve }))
    const applying = vm.submitReview(choices)
    vm.options.skipTestCases = false
    confirm(checked('digest', true))
    await applying
    expect(transferApi.transferProjectSet).toHaveBeenCalledTimes(2)
    expect(vm.applying).toBe(false)
    wrapper.unmount()
  })

  test.each([false, true])('普通包拒绝所有旧覆盖动作，带切换意向的独立版本也不发送覆盖令牌，存在差异=%s', async differences => {
    const candidates = differences ? ['A', 'B'].map((code, index) => ({
      sourceKey: 'RULE:' + (index + 1), targetKey: 'RULE:' + (index + 20), resourceType: 'RULE',
      resourceCode: code, targetProjectId: 0, changedFields: ['ruleName'], token: 'token-' + code,
    })) : []
    transferApi.previewResourceTransfer.mockResolvedValue({ data: { packageDigest: 'checked', overwriteCandidates: candidates } })
    const wrapper = await previewGlobal()
    executeTransferTask.mockResolvedValueOnce(checked('checked', false, { overwriteCandidates: candidates }))
    for (const action of ['OVERWRITE', 'OVERWRITE_FIXED']) {
      await wrapper.vm.submitReview([{ ...choices[0], key: 'RULE:2', action }])
      expect(submits()).toHaveLength(0)
    }
    const selected = [{ ...choices[0], key: 'RULE:2', targetId: '21', targetVersion: null, latest: true, delivery: 'PUBLISH' }]
    await wrapper.vm.submitReview(selected)
    expect(submits()).toHaveLength(1)
    expect(submits()[0][0].options).not.toHaveProperty('overwriteSelection')
    expect(submits()[0][0].options.decisions.rows).toEqual(selected)
    wrapper.unmount()
  })

  test.each([false, true])('更换文件后旧文件的普通包或项目合集不得送审，项目合集=%s', async projectSet => {
    const wrapper = await previewGlobal()
    const vm = wrapper.vm
    if (projectSet) {
      vm.selectFile({ raw: new File(['set'], 'first.project-set.zip') })
      transferApi.transferProjectSet.mockResolvedValueOnce(checked('set', true))
      await vm.reviewSet()
    }
    let finish
    executeTransferTask.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const pending = vm.submitReview(choices)
    vm.selectFile({ raw: new File(['other'], 'other.zip') })
    finish(checked('set', projectSet))
    await pending
    expect(submits()).toHaveLength(0)
    expect(vm.applying).toBe(false)
    wrapper.unmount()
  })
  test('更换文件后丢弃旧预检的迟到响应', async () => {
    let resolvePreview
    const wrapper = await previewGlobal()
    transferApi.previewResourceTransfer.mockReturnValueOnce(new Promise(resolve => { resolvePreview = resolve }))
    const pending = wrapper.vm.previewPackage()
    wrapper.vm.selectFile({ raw: new File(['different'], 'transfer.zip') })
    resolvePreview({ data: { packageDigest: 'old-file' } })
    await pending
    expect(wrapper.vm.preview).toBeNull()
    expect(wrapper.vm.previewing).toBe(false)
    wrapper.unmount()
  })

  test('重新预检失败后不能继续使用上次通过的报告', async () => {
    const wrapper = await previewGlobal()
    transferApi.previewResourceTransfer.mockRejectedValueOnce(new Error('预检服务不可用'))
    await wrapper.vm.previewPackage().catch(() => {})
    expect(wrapper.vm.preview).toBeNull()
    await wrapper.vm.submitReview(choices)
    expect(submits()).toHaveLength(0)
    wrapper.unmount()
  })

  test('提交预检期间修改配置，不以旧摘要送审', async () => {
    const wrapper = await previewGlobal()
    let confirm
    executeTransferTask.mockReturnValueOnce(new Promise(resolve => { confirm = resolve }))
    const pending = wrapper.vm.submitReview(choices)
    wrapper.vm.options.skipTestCases = true
    confirm(checked('digest-1'))
    await pending
    expect(submits()).toHaveLength(0)
    wrapper.unmount()
  })

  test('同一原包再次送审时只展示当次回执，预检及目标改变清除上一笔', async () => {
    const wrapper = await previewGlobal()
    const vm = wrapper.vm
    await vm.submitReview(choices)
    expect(vm.planReceipt.approvalRequestId).toBe(8)
    await vm.previewPackage()
    expect(vm.planReceipt).toBeNull()
    vm.planReceipt = { approvalRequestId: 8 }
    let finish
    executeTransferTask.mockResolvedValueOnce(checked('digest-1')).mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const pending = vm.submitReview(choices)
    expect(vm.planReceipt).toBeNull()
    await nextTick()
    finish({ data: { approvalRequestId: 9, planStatus: 'PENDING' } })
    await pending
    expect(vm.planReceipt.approvalRequestId).toBe(9)
    vm.globalMode = 'EXISTING'
    expect(vm.planReceipt).toBeNull()
    wrapper.unmount()
  })

  test('连续点击只送审一次，成功后旧预检失效', async () => {
    const wrapper = await previewGlobal()
    const original = wrapper.vm.importFile
    let resolve
    executeTransferTask.mockReturnValueOnce(new Promise(done => { resolve = done }))
    const first = wrapper.vm.submitReview(choices)
    const second = wrapper.vm.submitReview(choices)
    resolve(checked('digest-1'))
    await Promise.all([first, second])
    expect(submits()).toHaveLength(1)
    expect(submits()[0][1]).toBe(original)
    expect(submits()[0][0].options).toMatchObject({ targetScope: 'GLOBAL', createProject: false, targetProjectId: null, decisions: { rows: choices } })
    expect(wrapper.vm.planReceipt).toMatchObject({ planStatus: 'PENDING', approvalRequestId: 8 })
    await wrapper.vm.submitReview(choices)
    expect(submits()).toHaveLength(1)
    wrapper.unmount()
  })

  test('固定用例和发布选择随原包送审，待批时不运行浏览器发布步骤', async () => {
    const wrapper = await previewGlobal()
    wrapper.vm.options.publishRules = true
    transferApi.previewResourceTransfer.mockResolvedValueOnce(checked('supplier', false, { ruleCaseCount: 47 }))
    await wrapper.vm.previewPackage()
    executeTransferTask.mockResolvedValueOnce(checked('supplier'))
    const rows = [{ ...choices[0], delivery: 'PUBLISH' }]
    await wrapper.vm.submitReview(rows)
    expect(submits()[0][0].options).toMatchObject({ publishRules: true, skipTestCases: false, decisions: { rows } })
    expect(restorePublishedStep).not.toHaveBeenCalled()
    expect(wrapper.vm.planReceipt.planStatus).toBe('PENDING')
    wrapper.unmount()
  })

  test('清空勾选或取消核对不会提交，预检仍有效', async () => {
    const wrapper = await previewGlobal()
    await wrapper.vm.submitReview([])
    expect(submits()).toHaveLength(0)
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    wrapper.unmount()
  })
  test('两个预检乱序返回时仅展示当前配置报告', async () => {
    const wrapper = await previewGlobal()
    let resolveOld
    let resolveNew
    transferApi.previewResourceTransfer
      .mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve }))
      .mockReturnValueOnce(new Promise(resolve => { resolveNew = resolve }))
    const old = wrapper.vm.previewPackage()
    wrapper.vm.options.suffix = '_new'
    const current = wrapper.vm.previewPackage()
    resolveOld({ data: { packageDigest: 'old' } })
    await old
    expect(wrapper.vm.previewing).toBe(true)
    expect(wrapper.vm.preview).toBeNull()
    resolveNew({ data: { packageDigest: 'new' } })
    await current
    expect(wrapper.vm.preview.packageDigest).toBe('new')
    expect(wrapper.vm.hasCurrentPreview).toBe(true)
    wrapper.unmount()
  })

  test('提交审批网络错误时保留原选择，再次尝试必须重新复核', async () => {
    const wrapper = await previewGlobal()
    executeTransferTask.mockResolvedValueOnce(checked('digest-1')).mockRejectedValueOnce(new Error('连接中断'))
    await wrapper.vm.submitReview(choices)
    expect(wrapper.vm.previewError).toBe('连接中断')
    expect(wrapper.vm.planReceipt).toBeNull()
    await wrapper.vm.submitReview(choices)
    expect(executeTransferTask.mock.calls.map(([task]) => task.operation).slice(-4))
      .toEqual(['PREVIEW', 'PLAN_SUBMIT', 'PREVIEW', 'PLAN_SUBMIT'])
    wrapper.unmount()
  })
  test('无摘要预检不能开启确认导入', async () => {
    const wrapper = await previewGlobal()
    transferApi.previewResourceTransfer.mockResolvedValueOnce({ data: {} })
    await wrapper.vm.previewPackage()
    expect(wrapper.vm.hasCurrentPreview).toBe(false)
    expect(wrapper.vm.previewError).toContain('摘要')
    wrapper.unmount()
  })

  test('项目搜索展示名称与编码而提交稳定 ID', async () => {
    listProjects.mockResolvedValueOnce({ data: {
      records: [{ id: 7, projectCode: 'credit', projectName: '授信项目' }], total: 21,
    } })
    const wrapper = shallowMount(OfflineTransfer)
    const result = await wrapper.vm.fetchTargetProjects({ query: '授信', pageNum: 2, pageSize: 20 })
    expect(listProjects).toHaveBeenCalledWith({ keyword: '授信', pageNum: 2, pageSize: 20 })
    expect(result).toEqual({ records: [{ id: 7, label: '授信项目 / credit' }], total: 21 })
    wrapper.vm.options.targetProjectId = result.records[0].id
    expect(wrapper.vm.normalizedOptions().targetProjectId).toBe(7)
    wrapper.unmount()
  })

  test('预检报告展示外部关联并把手工资源和字段映射放进导入选项', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.selectFile({ raw: new File(['zip'], 'transfer.zip') })
    wrapper.vm.options.targetScope = 'GLOBAL'
    transferApi.previewResourceTransfer.mockResolvedValueOnce({ data: {
      packageDigest: 'digest-association',
      resources: [{ key: 'RULE:1', resourceCode: 'rule', resourceType: 'RULE' }],
      selectedResourceKeys: ['RULE:1'],
      roots: ['RULE:1'],
      associations: [{
        referenceKey: 'RULE:1|/content/@json/field|DATA_OBJECT:7|/fields/0/id',
        targetKey: 'DATA_OBJECT:7',
        targetResourceType: 'DATA_OBJECT',
        childPath: '/fields/0/id',
        candidates: [{ id: 101, fields: [{ id: 501 }] }],
      }],
    } })
    await wrapper.vm.previewPackage()
    wrapper.vm.resourceBindingsDraft = { 'DATA_OBJECT:7': 101 }
    wrapper.vm.fieldBindingsDraft = { 'RULE:1|/content/@json/field|DATA_OBJECT:7|/fields/0/id': 501 }
    const options = wrapper.vm.normalizedOptions()
    expect(options.resourceBindings).toEqual({ 'DATA_OBJECT:7': 101 })
    expect(options.fieldBindings).toEqual({ 'RULE:1|/content/@json/field|DATA_OBJECT:7|/fields/0/id': 501 })
    wrapper.unmount()
  })

  test('旧冲突策略不能覆盖核对表中的逐行选择，发送只读兼容值且移除更新参数', async () => {
    const wrapper = await previewGlobal()
    const vm = wrapper.vm
    Object.assign(vm.options, { resourcePolicy: 'OVERWRITE', variablePolicy: 'SUFFIX', updateFunctions: true,
      resourceActions: { 'VARIABLE:2': 'OVERWRITE_FIXED' } })
    await vm.previewPackage()
    const options = transferApi.previewResourceTransfer.mock.calls.at(-1)[1]
    expect(options).toMatchObject({ variablePolicy: 'REUSE', resourcePolicy: 'REUSE', resourceActions: {} })
    expect(options).not.toHaveProperty('updateFunctions')
    const selected = [{ ...choices[0], action: 'CREATE', targetCode: 'Manual' }]
    await vm.submitReview(selected)
    expect(submits()[0][0].options.decisions.rows).toEqual(selected)
    expect(submits()[0][0].options).not.toHaveProperty('updateFunctions')
    wrapper.unmount()
  })

  test('更换配置包后需补充环境的首次核对全选本包，不沿用前一个包的同名目标', async () => {
    const wrapper = await previewGlobal()
    const vm = wrapper.vm
    const open = vi.fn()
    vm.$refs.resourceReview.open = open
    const row = { key: 'RULE:1', resourceCode: 'Rule', resourceType: 'RULE' }
    transferApi.previewResourceTransfer.mockResolvedValueOnce({ data: { packageDigest: 'first', resources: [row] } })
    await vm.previewPackage()
    expect(open).toHaveBeenCalledWith(expect.any(Array), false)
    vm.openResourceReview(true)
    expect(open).toHaveBeenLastCalledWith(expect.any(Array), true)
    await vm.selectFile({ raw: new File(['next'], 'other.zip') })
    transferApi.previewResourceTransfer.mockResolvedValueOnce({ data: { packageDigest: 'second', resources: [{ ...row, pythonEnvironment: { active: false } }] } })
    await vm.previewPackage()
    expect(open).toHaveBeenCalledTimes(2)
    vm.openResourceReview(true)
    expect(open).toHaveBeenLastCalledWith(expect.any(Array), false)
    wrapper.unmount()
  })

  test.each([false, true])('Python 环境重检与送审锁定同一 ID，失效时不送审，换目标/文件重置（合集 %s）', async set => {
    const wrapper = shallowMount(OfflineTransfer)
    const vm = wrapper.vm
    const reset = vm.$refs.resourceReview.resetPythonSelections = vi.fn()
    const rows = [{ member: set ? 'Credit' : '', key: 'MODEL:8', action: 'CREATE', delivery: 'DRAFT', pythonEnvironmentVersionId: 'e'.repeat(64) }]
    await vm.selectFile({ raw: new File(['zip'], set ? 'python.project-set.zip' : 'python.zip') })
    expect(reset).toHaveBeenCalled()
    reset.mockClear()
    if (set) {
      vm.setTargetsDraft.Credit = '12'
      transferApi.transferProjectSet.mockResolvedValueOnce(checked('digest-1', true, { projects: [{ code: 'Credit', reviewRows: rows }] }))
      await vm.reviewSet()
    } else {
      vm.options.targetScope = 'GLOBAL'
      transferApi.previewResourceTransfer.mockResolvedValueOnce(checked('digest-1', false, { resources: rows }))
      await vm.previewPackage()
    }
    expect(reset).toHaveBeenCalled()
    reset.mockClear()
    const open = vm.$refs.resourceReview.open = vi.fn()
    if (set) {
      transferApi.transferProjectSet.mockRejectedValueOnce(new Error('环境目录暂不可用'))
      await vm.recheckPython()
      expect(vm.pythonError).toBe('环境目录暂不可用')
      transferApi.transferProjectSet.mockResolvedValueOnce(checked('digest-1', true, { projects: [{ code: 'Credit', reviewRows: rows }] }))
      await vm.recheckPython()
    } else {
      transferApi.previewResourceTransfer.mockRejectedValueOnce(new Error('环境目录暂不可用'))
      await vm.recheckPython()
      expect(vm.pythonError).toBe('环境目录暂不可用')
      transferApi.previewResourceTransfer.mockResolvedValueOnce(checked('digest-1', false, { resources: rows }))
      await vm.recheckPython()
    }
    expect(vm.pythonError).toBe('')
    expect(reset).not.toHaveBeenCalled()
    expect(open).toHaveBeenLastCalledWith(expect.any(Array), true)
    executeTransferTask.mockResolvedValueOnce(checked('digest-1', set, set
      ? { ready: false, projects: [{ code: 'Credit', issues: ['环境已失效'] }] } : { missingPythonEnvironments: ['环境已失效'] }))
    await vm.submitReview(rows)
    expect(submits()).toHaveLength(0)
    await vm.submitReview(rows)
    const calls = executeTransferTask.mock.calls.slice(-2).map(([task]) => task)
    expect(calls.map(task => task.operation)).toEqual(set ? ['SET_PREVIEW', 'SET_PLAN_SUBMIT'] : ['PREVIEW', 'PLAN_SUBMIT'])
    expect(calls.map(task => task.options.decisions.rows)).toEqual([rows, rows])
    wrapper.unmount()
  })

  test('旧预检返回的覆盖建议不会回填，变量类型冲突须另行新增或选择其他目标后复核', async () => {
    const row = { key: 'VARIABLE:1', resourceType: 'VARIABLE', targetId: '75', selectedAction: 'OVERWRITE', conflictType: 'TYPE_CONFLICT' }
    transferApi.previewResourceTransfer.mockResolvedValue({ data: { packageDigest: 'type', resources: [row] } })
    const wrapper = await previewGlobal()
    expect(wrapper.vm.normalizedOptions().resourceActions).toEqual({})
    const choice = { ...choices[0], key: row.key, targetId: row.targetId }
    await wrapper.vm.submitReview([choice])
    expect(submits()).toHaveLength(0)
    executeTransferTask.mockResolvedValueOnce(checked('type'))
    await wrapper.vm.submitReview([{ ...choice, targetId: null, action: 'CREATE' }])
    expect(submits()[0][0].options.decisions.rows[0]).toMatchObject({ action: 'CREATE', targetId: null })
    expect(submits()[0][0].options.resourceActions).toEqual({})
    wrapper.unmount()
  })

  test('弹窗逐行选择关联和固定版本取代外层预检自动建议，同一目标可映射多个版本', async () => {
    const refs = { resourceBindings: { 'DATA_OBJECT:1': '9007199254740993' }, fieldBindings: { edge: '55' },
      versionBindings: { ref: { resourceId: '40', versionId: '41', expectedSnapshotId: '41' } } }
    transferApi.previewResourceTransfer.mockResolvedValueOnce({ data: { packageDigest: 'bindings', resources: [
      { key: 'RULE:1', resourceType: 'RULE', associations: [{ targetKey: 'DATA_OBJECT:1', referenceKey: 'edge' }],
        versionAssociations: [{ referenceKey: 'ref' }] },
      { key: 'RULE:2', resourceType: 'RULE' },
    ] } })
    const wrapper = await previewGlobal()
    const vm = wrapper.vm
    vm.resourceBindingsDraft = { 'DATA_OBJECT:1': '9007199254740992' }
    vm.fieldBindingsDraft = { edge: '55a' }
    vm.versionBindingsDraft = { ref: { resourceId: '40', versionId: '99', expectedSnapshotId: '99' } }
    vm.previewOptionsSignature = vm.optionsSignature
    const decisions = [{ ...choices[0], ...refs, targetId: '32', targetVersion: 1 },
      { ...choices[0], key: 'RULE:2', targetId: '32', targetVersion: 2 }]
    executeTransferTask.mockResolvedValueOnce(checked('bindings'))
    await vm.submitReview(decisions)
    const sent = submits()[0][0].options
    expect(sent.decisions.rows).toEqual(decisions)
    expect(sent).toMatchObject({ resourceBindings: {}, fieldBindings: {}, versionBindings: {}, resourceActions: {} })
    wrapper.unmount()
  })

  test('查询回到第一页，迟到的旧响应不能覆盖筛选结果，刷新沿用已提交条件', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    let finishOld
    transferApi.listTransferLogs.mockReturnValueOnce(new Promise(resolve => { finishOld = resolve }))
    wrapper.vm.logPageNum = 3
    const old = wrapper.vm.loadLogs()
    wrapper.vm.logFilters = { keyword: '  资源A  ', operationType: 'IMPORT', status: 'FAILED' }
    transferApi.listTransferLogs.mockResolvedValueOnce({ data: { total: 1, records: [{ id: 5 }] } })
    await wrapper.vm.searchLogs()
    finishOld({ data: { total: 50, records: [{ id: 7 }] } })
    await old
    expect(wrapper.vm.logPageNum).toBe(1)
    expect(wrapper.vm.logs).toEqual([{ id: 5 }])
    expect(wrapper.vm.logTotal).toBe(1)
    wrapper.vm.logFilters.keyword = '尚未查询'
    await wrapper.vm.loadLogs()
    expect(transferApi.listTransferLogs).toHaveBeenLastCalledWith({ keyword: '资源A', operationType: 'IMPORT', status: 'FAILED', pageNum: 1, pageSize: 30, summaryOnly: true })
    wrapper.unmount()
  })

  test('切换日志后忽略迟到的详情，血缘失败不清空成功的日志', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    let done
    transferApi.getTransferLog.mockReturnValueOnce(new Promise(resolve => { done = resolve }))
      .mockResolvedValueOnce({ data: { id: 2, status: 'SUCCESS' } })
    transferApi.getTransferLogLineage.mockResolvedValueOnce({ data: { nodes: [{ id: 'RULE:1' }] } })
      .mockRejectedValueOnce(new Error('血缘暂不可用'))
    const old = wrapper.vm.openLogDetail({ id: 1 })
    await wrapper.vm.openLogDetail({ id: 2 })
    done({ data: { id: 1 } })
    await old
    expect(wrapper.vm.logDetail?.id).toBe(2)
    expect(wrapper.vm.logLineage).toBeNull()
    expect(wrapper.vm.logDetailError).toContain('血缘')
    wrapper.unmount()
  })

  test('查看迁移日志会同时请求实时血缘图', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    transferApi.getTransferLog.mockResolvedValueOnce({ data: { id: 8, status: 'SUCCESS', contentJson: '{}' } })
    transferApi.getTransferLogLineage.mockResolvedValueOnce({ data: { nodes: [{ id: 'RULE:1' }], edges: [] } })
    await wrapper.vm.openLogDetail({ id: 8 })
    expect(transferApi.getTransferLogLineage).toHaveBeenCalledWith(8)
    expect(wrapper.vm.logLineage.nodes).toHaveLength(1)
    wrapper.unmount()
  })

  test('全局请求规范化不会夹带残留新建项目参数', () => {
    const wrapper = shallowMount(OfflineTransfer)
    Object.assign(wrapper.vm.options, { targetScope: 'GLOBAL', createProject: true, projectCode: 'old', projectName: 'old', targetProjectId: '3' })
    expect(wrapper.vm.normalizedOptions()).toMatchObject({
      createProject: false, projectCode: null, projectName: null, targetProjectId: null,
    })
    wrapper.unmount()
  })

  test('项目级导入可选择新建项目并保留冲突与规则发布策略', () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.options = {
      ...wrapper.vm.options,
      targetScope: 'PROJECT',
      targetProjectId: '',
      createProject: true,
      projectCode: 'new_credit',
      projectName: '新授信项目',
      publishRules: true,
      variablePolicy: 'SUFFIX',
      resourcePolicy: 'OVERWRITE',
      suffix: '_staging',
    }

    expect(wrapper.vm.normalizedOptions()).toEqual(expect.objectContaining({
      targetScope: 'PROJECT',
      targetProjectId: null,
      projectCode: 'new_credit',
      projectName: '新授信项目',
      publishRules: true,
      variablePolicy: 'REUSE',
      resourcePolicy: 'REUSE',
      suffix: '_staging',
    }))
    expect(wrapper.vm.validateTargetOptions()).toBe(true)
    wrapper.unmount()
  })

  test('项目级导入未绑定项目且未选择新建时阻止预检', () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.options.targetScope = 'PROJECT'
    wrapper.vm.options.targetProjectId = ''
    wrapper.vm.options.createProject = false

    expect(wrapper.vm.validateTargetOptions()).toBe(false)
    wrapper.unmount()
  })

  test('切换为全局导入时清除隐藏的项目绑定参数', () => {
    const wrapper = shallowMount(OfflineTransfer)
    wrapper.vm.options = {
      ...wrapper.vm.options,
      targetScope: 'PROJECT',
      targetProjectId: '9',
      createProject: true,
      projectCode: 'new_credit',
      projectName: '新授信项目',
    }

    wrapper.vm.options.targetScope = 'GLOBAL'
    wrapper.vm.onTargetScopeChange('GLOBAL')

    expect(wrapper.vm.options).toMatchObject({
      targetScope: 'GLOBAL',
      targetProjectId: '',
      createProject: false,
      projectCode: '',
      projectName: '',
    })
    wrapper.unmount()
  })

  test('新建项目区域保留固定占位，不因切换目标模式重排整个表单', async () => {
    const wrapper = shallowMount(OfflineTransfer)
    const fields = wrapper.find('.project-create-fields')
    expect(fields.exists()).toBe(true)
    expect(fields.classes()).not.toContain('is-enabled')
    expect(fields.find('.project-create-fields__placeholder').exists()).toBe(true)

    wrapper.vm.options.targetScope = 'PROJECT'
    wrapper.vm.options.createProject = true
    await nextTick()
    expect(wrapper.find('.project-create-fields').classes()).toContain('is-enabled')
    expect(wrapper.find('.project-create-fields__inputs').exists()).toBe(true)
    expect(wrapper.find('.project-create-fields__placeholder').isVisible()).toBe(false)
    expect(wrapper.find('.import-options__policies').exists()).toBe(true)
    wrapper.unmount()
  })

  test('预检使用目标作用域和冲突选项发送配置包', async () => {
    transferApi.previewResourceTransfer.mockResolvedValue({
      data: { packageDigest: 'digest-1', conflictCount: 0, resources: [], roots: [] },
    })
    const wrapper = shallowMount(OfflineTransfer)
    const file = new File(['zip'], 'transfer.zip', { type: 'application/zip' })
    wrapper.vm.selectFile({ raw: file })
    wrapper.vm.options.targetScope = 'GLOBAL'

    await wrapper.vm.previewPackage()

    expect(transferApi.previewResourceTransfer).toHaveBeenCalledWith(
      file,
      expect.objectContaining({ targetScope: 'GLOBAL', targetProjectId: null }), expect.objectContaining({ title: '预览冲突' })
    )
    expect(wrapper.vm.preview.packageDigest).toBe('digest-1')
    wrapper.unmount()
  })
})
