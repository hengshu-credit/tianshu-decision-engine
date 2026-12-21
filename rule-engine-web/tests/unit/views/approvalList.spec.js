vi.mock('@/api/governance', () => ({
  approveGovernanceRequests: vi.fn().mockResolvedValue([]),
  listGovernanceRequests: vi.fn().mockResolvedValue({
    data: {
      records: [{
        id: 12,
        requestNo: 'GOV-12',
        resourceType: 'RULE',
        resourceId: 7,
        action: 'UPDATE',
        status: 'PENDING',
        applicant: 'same-user',
        submittedSnapshotJson: '{"ruleName":"授信规则"}'
      }],
      total: 1
    }
  }),
  getGovernanceSummary: vi.fn().mockResolvedValue({
    data: { pendingCount: 4, myDraftCount: 2, myRequestCount: 7, completedCount: 11 }
  })
}))

import { flushPromises, shallowMount } from '@test-utils'
import ApprovalList from '@/views/approval/ApprovalList.vue'
import { approvalActions } from '@/views/approval/approvalActions'
import { clearCurrentUser, setCurrentUser } from '@/security/permissionState'
import { approvalTableRow, completeApprovalLabels } from '@/views/approval/approvalTableRow'
import { getProjectOption } from '@/api/project'
import { getDefinition } from '@/api/definition'
import router from '@/router'
import * as governanceApi from '@/api/governance'

describe('统一审批列表', () => {
  test('翻页期间清除旧行，失败后按原筛选与页码重新查询', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    expect(wrapper.vm.records.map(row => row.id)).toEqual([12])
    wrapper.vm.pageNum = 2
    wrapper.vm.filters.resourceType = 'RULE'
    let rejectPage
    governanceApi.listGovernanceRequests.mockImplementationOnce(() => new Promise((_, reject) => { rejectPage = reject }))
    const pending = wrapper.vm.loadRequests()
    try {
      expect(wrapper.vm.records).toEqual([])
    } finally {
      rejectPage(new Error('审批查询暂不可用'))
      await pending.catch(() => {})
    }
    expect(wrapper.vm.loadError).toContain('审批查询暂不可用')
    expect(wrapper.vm.actionsById.size).toBe(0)
    expect(wrapper.vm.total).toBe(0)
    governanceApi.listGovernanceRequests.mockResolvedValueOnce({ data: { records: [{ id: 21 }], total: 21 } })
    await wrapper.vm.loadRequests()
    expect(governanceApi.listGovernanceRequests).toHaveBeenLastCalledWith(expect.objectContaining({ resourceType: 'RULE', pageNum: 2 }))
    expect(wrapper.vm.records.map(row => row.id)).toEqual([21])
    expect(wrapper.vm.loadError).toBe('')
    wrapper.unmount()
  })

  test('过期请求失败不能抹掉新页签已显示的记录', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    let rejectOld
    governanceApi.listGovernanceRequests.mockImplementationOnce(() => new Promise((_, reject) => { rejectOld = reject }))
    const old = wrapper.vm.loadRequests()
    wrapper.vm.activeScope = 'COMPLETED'
    governanceApi.listGovernanceRequests.mockResolvedValueOnce({ data: { records: [{ id: 88 }], total: 1 } })
    await wrapper.vm.loadRequests()
    rejectOld(new Error('旧查询超时'))
    await old
    expect(wrapper.vm.records.map(row => row.id)).toEqual([88])
    expect(wrapper.vm.loadError).toBe('')
    wrapper.unmount()
  })

  test('旧查询晚返回不能覆盖新页签，旧查询结束不能提前清除加载状态', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    let resolveOld, resolveNew
    governanceApi.listGovernanceRequests.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve }))
      .mockImplementationOnce(() => new Promise(resolve => { resolveNew = resolve }))
    const old = wrapper.vm.loadRequests()
    wrapper.vm.activeScope = 'COMPLETED'
    const latest = wrapper.vm.loadRequests()
    resolveOld({ data: { records: [{ id: 'old' }], total: 99 } })
    await old
    expect(wrapper.vm.loading).toBe(true)
    expect(wrapper.vm.records).not.toEqual([{ id: 'old' }])
    resolveNew({ data: { records: [{ id: 'latest' }], total: 1 } })
    await latest
    expect(wrapper.vm.records.map(row => row.id)).toEqual(['latest'])
    expect(wrapper.vm.total).toBe(1)
    expect(wrapper.vm.loading).toBe(false)
    wrapper.unmount()
  })
  test('系统配置审批标题使用配置分组名称', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    expect(approvalTableRow({ resourceType: 'SYSTEM_SETTING', resourceId: 4, submittedSnapshotJson: '{"settingName":"对外结果码"}' }).resourceName).toBe('对外结果码')
    wrapper.unmount()
  })
  test('外数接口审批标题与详情使用接口名称', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    expect(approvalTableRow({ resourceType: 'EXTERNAL_API', resourceId: 7, submittedSnapshotJson: '{"apiName":"评分查询"}' }).resourceName).toBe('评分查询')
    wrapper.unmount()
  })
  test('默认从跨模块待处理任务进入并提供任务视角', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()

    expect(wrapper.vm.taskScopes.map(tab => tab.label)).toEqual([
      '待处理', '我的草稿', '我的申请', '已结束', '全部记录', '生产测试审批'
    ])
    expect(wrapper.vm.activeScope).toBe('PENDING')
    expect(governanceApi.listGovernanceRequests).toHaveBeenCalledWith(
      expect.objectContaining({ taskScope: 'PENDING', tab: undefined })
    )
  })

  test('行内操作同时校验申请归属、项目授权和审批状态', () => {
    const row = { applicant: 'owner', resourceType: 'DATABASE', projectId: 9, status: 'EDITING', action: 'UPDATE' }
    const keys = overrides => approvalActions({ ...row, ...overrides }).map(action => action.key)
    setCurrentUser({ username: 'owner', permissions: ['database:view', 'database:edit', 'approval:submit', 'approval:approve'],
      projectPermissionOverrides: { 9: { 'database:submit': 'ALLOW', 'database:approve': 'ALLOW' }, 10: { 'approval:approve': 'DENY' } } })
    try {
      expect(keys({})).toEqual(['submit', 'cancel'])
      expect(keys({ applicant: 'other' })).toEqual([])
      expect(keys({ projectId: 10 })).toEqual(['cancel'])
      expect(keys({ status: 'PENDING' })).toEqual(['approve', 'reject', 'cancel'])
      expect(keys({ status: 'PENDING', projectId: 10 })).toEqual(['cancel'])
      expect(keys({ status: 'PENDING', projectId: 11 })).toEqual(['cancel'])
      expect(keys({ status: 'PENDING', action: 'CREATE' })).toEqual(['approve', 'reject'])
      expect(keys({ status: 'APPROVED' })).toEqual([])
    } finally {
      clearCurrentUser()
    }
  })

  test('最早的列设置迁移后补入项目范围及项目和资源字段，后续隐藏选择可保留', async () => {
    const oldKey = 'tianshu:table-columns:approval-list'
    const nextKey = oldKey + ':project-resource:scope'
    localStorage.setItem(oldKey, JSON.stringify({ version: 2, visibleKeys: ['type', 'request', 'applicant'] }))
    try {
      const first = shallowMount(ApprovalList)
      await flushPromises()
      expect(JSON.parse(localStorage.getItem(nextKey)).visibleKeys)
        .toEqual(['type', 'projectScope', 'projectCode', 'projectName', 'resourceCode', 'request', 'applicant'])
      first.unmount()
      localStorage.setItem(nextKey, JSON.stringify({ version: 2, visibleKeys: ['projectName', 'request'] }))
      const second = shallowMount(ApprovalList)
      await flushPromises()
      expect(JSON.parse(localStorage.getItem(nextKey)).visibleKeys).toEqual(['projectName', 'request'])
      second.unmount()
    } finally {
      localStorage.removeItem(oldKey)
      localStorage.removeItem(nextKey)
    }
  })

  test('上版自定义列只补入项目范围，保留隐藏字段和原顺序', async () => {
    const previous = 'tianshu:table-columns:approval-list:project-resource'
    const current = previous + ':scope'
    localStorage.setItem(previous, JSON.stringify({ version: 2, visibleKeys: ['request', 'projectCode', 'type'] }))
    const wrapper = shallowMount(ApprovalList)
    try {
      await flushPromises()
      expect(JSON.parse(localStorage.getItem(current)).visibleKeys).toEqual(['request', 'projectScope', 'projectCode', 'type'])
    } finally {
      wrapper.unmount()
      localStorage.removeItem(previous)
      localStorage.removeItem(current)
    }
  })

  test.each([
    ['已有项目归属', { projectId: 17, submittedSnapshotJson: '{"scope":"GLOBAL"}' }, 'PROJECT'],
    ['全局审批单', { projectId: '0', draftSnapshotJson: '{"scope":"PROJECT","projectId":17}' }, 'GLOBAL'],
    ['冻结快照优先', { submittedSnapshotJson: '{"scope":"GLOBAL"}', draftSnapshotJson: '{"scope":"PROJECT"}' }, 'GLOBAL'],
    ['旧草稿项目归属', { draftSnapshotJson: '{"projectId":"17"}' }, 'PROJECT'],
    ['旧草稿全局归属', { draftSnapshotJson: '{"projectId":0}' }, 'GLOBAL'],
    ['显式项目范围', { draftSnapshotJson: '{"scope":"PROJECT"}' }, 'PROJECT'],
    ['待新建项目', { resourceType: 'PROJECT', resourceId: 0 }, 'PROJECT'],
    ['系统配置', { resourceType: 'SYSTEM_SETTING' }, 'GLOBAL'],
    ['规则项目关联', { resourceType: 'RULE_PROJECT_BINDING' }, 'PROJECT'],
    ['历史归属缺失', { projectId: null, submittedSnapshotJson: '{"projectName":"风控项目"}' }, null],
  ])('%s 正确展示项目范围', (_, request, expected) => {
    expect(approvalTableRow(request).projectScope).toBe(expected)
  })

  test('资源筛选覆盖名单和计费等全部审批对象', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()

    expect(wrapper.vm.resourceOptions.map(item => item.value)).toEqual(
      expect.arrayContaining(['LIST_LIBRARY', 'LIST_RECORD_BATCH', 'BILLING_CONFIG'])
    )
  })

  test('点击申请进入统一审批详情', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()

    wrapper.vm.openDetail({ id: 12 })

    expect(router.push).toHaveBeenCalledWith('/approval/12')
  })

  test('项目上下文进入详情时保留项目范围', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    wrapper.vm.contextProjectId = 9

    wrapper.vm.openDetail({ id: 12 })

    expect(router.push).toHaveBeenCalledWith({
      path: '/approval/12',
      query: { projectId: 9 }
    })
  })

  test('项目规则关联分开显示项目和规则，依 ID 补全缺少的编码', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    const request = {
      resourceType: 'RULE_PROJECT_BINDING',
      resourceId: 0,
      action: 'CREATE',
      draftSnapshotJson: '{"definitionId":30,"projectId":9,' +
        '"ruleName":"共享评分规则","projectName":"风控项目"}'
    }

    expect(wrapper.vm.resourceTypeLabel(request.resourceType)).toBe(
      '项目规则关联'
    )
    getProjectOption.mockResolvedValueOnce({ data: { id: 9, projectCode: 'P_9', projectName: '新项目名' } })
    getDefinition.mockResolvedValueOnce({ data: { id: 30, ruleCode: 'RULE_30', ruleName: '新规则名' } })
    const row = approvalTableRow(request)
    const result = await completeApprovalLabels([row, { ...row, id: 31 }])
    expect(result[0]).toMatchObject({ projectCode: 'P_9', projectName: '风控项目', resourceCode: 'RULE_30', resourceName: '共享评分规则' })
    expect(getProjectOption.mock.calls.filter(([id]) => id === 9)).toHaveLength(1)
    expect(getDefinition.mock.calls.filter(([id]) => id === 30)).toHaveLength(1)
  })

  test('按资源类型读取冻结快照，跨项目和缺失的业务字段不会串列', () => {
    const api = approvalTableRow({ projectId: '9223372036854775806', resourceType: 'EXTERNAL_API',
      submittedSnapshotJson: '{"projectId":9223372036854775806,"projectCode":"P_A","datasourceCode":"DS","apiCode":"api_V1","apiName":"评分接口"}',
      draftSnapshotJson: '{"apiCode":"旧草稿"}' })
    expect(api).toMatchObject({ ownerId: '9223372036854775806', projectCode: 'P_A', resourceCode: 'api_V1', resourceName: '评分接口' })
    const mismatched = approvalTableRow({ resourceType: 'FUNCTION', projectId: 42,
      draftSnapshotJson: '{"projectId":9,"projectName":"其他项目","projectCode":"other"}' })
    expect(mismatched.projectName).toBeNull()
    expect(mismatched.resourceName).toBeUndefined()
    expect(mismatched.resourceCode).toBeUndefined()
    expect(approvalTableRow({ resourceType: 'RULE', resourceId: 1, draftSnapshotJson: 'null' }).resourceCode).toBeUndefined()
  })

  test('项目上下文只查询当前项目审批', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    governanceApi.listGovernanceRequests.mockClear()
    wrapper.vm.contextProjectId = 9

    await wrapper.vm.loadRequests()

    expect(governanceApi.listGovernanceRequests).toHaveBeenCalledWith(
      expect.objectContaining({ projectId: 9 })
    )
  })

  test('任务概览与列表使用同一项目范围', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    governanceApi.getGovernanceSummary.mockClear()
    wrapper.vm.contextProjectId = 9

    await wrapper.vm.loadSummary()

    expect(governanceApi.getGovernanceSummary).toHaveBeenCalledWith({
      projectId: 9
    })
  })

  test('切换到已结束任务时清理非终态筛选并只提供终态选项', async() => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    wrapper.vm.activeScope = 'COMPLETED'
    wrapper.vm.filters.status = 'EDITING'

    wrapper.vm.changeScope()

    expect(wrapper.vm.filters.status).toBe('')
    expect(wrapper.vm.visibleStatusOptions.map(item => item.value)).toEqual([
      'APPROVED', 'REJECTED', 'CONFLICT', 'CANCELLED'
    ])
  })

  test('待处理审批翻页保留已选申请并支持调整分页条数', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    wrapper.vm.selectedApprovals = [wrapper.vm.records[0]]
    governanceApi.listGovernanceRequests.mockResolvedValueOnce({
      data: { records: [{ id: 13, status: 'PENDING', resourceType: 'RULE', action: 'UPDATE' }], total: 31 }
    })

    await wrapper.vm.changePage(2)
    expect(wrapper.vm.selectedApprovals.map(row => row.id)).toEqual([12])
    expect(governanceApi.listGovernanceRequests).toHaveBeenLastCalledWith(expect.objectContaining({ pageNum: 2, pageSize: 30 }))

    governanceApi.listGovernanceRequests.mockResolvedValueOnce({ data: { records: [], total: 0 } })
    await wrapper.vm.changePageSize(50)
    expect(wrapper.vm.pageNum).toBe(1)
    expect(wrapper.vm.pageSize).toBe(50)
    expect(wrapper.vm.selectedApprovals).toEqual([])
    wrapper.unmount()
  })

  test('待处理审批支持批量审批通过已勾选申请', async () => {
    const wrapper = shallowMount(ApprovalList)
    await flushPromises()
    const selected = { ...wrapper.vm.records[0], resourceName: '授信规则' }
    wrapper.vm.selectedApprovals = [selected]
    governanceApi.approveGovernanceRequests.mockResolvedValueOnce([])
    governanceApi.listGovernanceRequests.mockResolvedValue({ data: { records: [], total: 0 } })

    await wrapper.vm.batchApproveSelected()
    expect(governanceApi.approveGovernanceRequests).toHaveBeenCalledWith([selected])
    expect(wrapper.vm.$message.success).toHaveBeenCalledWith('已批量审批通过 1 项')
    wrapper.unmount()
  })
})
