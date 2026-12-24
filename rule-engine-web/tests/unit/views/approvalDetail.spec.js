vi.mock('@/api/governance', () => ({
  getGovernanceRequest: vi.fn().mockResolvedValue({
    data: {
      request: {
        id: 12,
        requestNo: 'GOV-12',
        resourceType: 'DATABASE',
        resourceId: 7,
        action: 'UPDATE',
        status: 'PENDING',
        applicant: 'same-user',
        baseVersionNo: 2,
        baseVersionId: 3,
        submittedSnapshotJson: '{"host":"db-new","port":3306}'
      },
      diff: {
        summary: '共 2 项变更',
        fields: [
          {
            key: '$.host',
            label: 'host',
            leftValue: 'db-old',
            rightValue: 'db-new',
            changeType: 'MODIFIED',
            sensitive: false,
            changed: true
          },
          {
            key: '$.credentials/password',
            label: '凭据 /password',
            leftValue: '已配置',
            rightValue: '已配置',
            changeType: 'MODIFIED',
            sensitive: true,
            changed: true
          }
        ]
      },
      events: [{
        id: 1,
        action: 'SUBMIT',
        actor: 'same-user',
        toStatus: 'PENDING'
      }],
      dependencies: [],
      versions: [{
        id: 3,
        versionNo: 2,
        snapshotJson: '{"host":"db-old","port":3306}'
      }]
    }
  }),
  preflightGovernanceRequest: vi.fn(),
  submitGovernanceRequest: vi.fn(),
  approveGovernanceRequest: vi.fn(),
  rejectGovernanceRequest: vi.fn(),
  cancelGovernanceRequest: vi.fn(),
  restoreGovernanceVersion: vi.fn()
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: '12' } }),
  useRouter: () => ({ push: vi.fn(), back: vi.fn(), replace: vi.fn() })
}))

import { flushPromises, shallowMount } from '@test-utils'
import { ElMessage } from 'element-plus'
import * as definitionApi from '@/api/definition'
import { approveGovernanceRequest, restoreGovernanceVersion } from '@/api/governance'
import { clearCurrentUser, setCurrentUser } from '@/security/permissionState'
import ApprovalActionDialog from '@/views/approval/ApprovalActionDialog.vue'
import ApprovalDetail from '@/views/approval/ApprovalDetail.vue'

describe('统一审批详情', () => {
  test.each(['RULE_PROJECT_BINDING', 'LIST_RECORD_BATCH', 'TRANSFER_PLAN'])('%s 的审批快照不能发起版本恢复', async resourceType => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.setData({ detail: { request: { id: 12, resourceType, status: 'APPROVED' }, versions: [] } })
    expect(wrapper.vm.historyOnly).toBe(true)
    vi.mocked(restoreGovernanceVersion).mockClear()
    await wrapper.vm.restoreVersion({ id: 9 })
    expect(restoreGovernanceVersion).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  test('新建资源使用空配置基准，报告缺失不能显示预检通过', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.setData({ detail: { request: { id: 12, resourceType: 'RULE', action: 'CREATE', status: 'EDITING', baseVersionId: null, submittedSnapshotJson: null, draftSnapshotJson: '{"ruleName":"新规则"}' }, versions: [] }, compareLeftKey: 'EMPTY' })
    expect(wrapper.vm.compareOriginal).toBe('{}')
    expect(wrapper.vm.compareStatusLabel).toBe('内容有差异')
    expect(wrapper.vm.compareLeftLabel).toBe('空配置（新资源）')
    expect(wrapper.vm.preflightStatusLabel).toBe('尚未预检')
    expect(wrapper.vm.releaseExplanation[2].detail).not.toContain('通过')
    wrapper.unmount()
  })
  test('审批选择器和预览标题标识历史修订，报告状态区分失败与通过', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    const versions = [{ id: 1, versionNo: 1, revisionNo: 1 }, { id: 2, versionNo: 1, revisionNo: 2 }]
    await wrapper.setData({ detail: { ...wrapper.vm.detail, versions } })
    expect(new Set(wrapper.vm.compareOptions.map(row => row.label)).size).toBe(wrapper.vm.compareOptions.length)
    wrapper.vm.viewGovernanceVersion(versions[1])
    expect(wrapper.vm.versionPreviewTitle).toBe('历史生效 V1 · 修订 2')
    await wrapper.setData({ detail: { request: { validationReportJson: '{"valid":false,"errors":[]}' } } })
    expect(wrapper.vm.preflightStatusLabel).toBe('预检未通过')
    await wrapper.setData({ detail: { request: { validationReportJson: '{"valid":true,"errors":[]}' } } })
    expect(wrapper.vm.preflightStatusLabel).toBe('上次预检通过')
    wrapper.unmount()
  })
  test('合并超管后可管理保留历史归属名的草稿，普通账号不能认领', async () => {
    setCurrentUser({ username: 'primary', operatorName: 'primary', operatorNames: ['primary', 'same-user'], permissions: ['database:edit'] })
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    try {
      await flushPromises()
      expect(wrapper.vm.canManageDraft).toBe(true)
      setCurrentUser({ username: 'ordinary', operatorName: 'ordinary', operatorNames: ['ordinary'], permissions: ['database:edit'] })
      await wrapper.vm.$nextTick()
      expect(wrapper.vm.canManageDraft).toBe(false)
    } finally { wrapper.unmount(); clearCurrentUser() }
  })

  test('超管恢复改名后仍能管理原归属标识的草稿', async () => {
    setCurrentUser({ username: 'renamed-admin', operatorName: 'same-user', permissions: ['database:edit'] })
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    try {
      await flushPromises()
      expect(wrapper.vm.canManageDraft).toBe(true)
      setCurrentUser({ username: 'same-user', operatorName: 'another-owner', permissions: ['database:edit'] })
      await wrapper.vm.$nextTick()
      expect(wrapper.vm.canManageDraft).toBe(false)
    } finally { wrapper.unmount(); clearCurrentUser() }
  })

  test('引用位置解析内嵌 JSON、条件名称和脚本行列，不只显示技术偏移', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    wrapper.vm.detail = {
      ...wrapper.vm.detail,
      request: {
        ...wrapper.vm.detail.request,
        submittedSnapshotJson: JSON.stringify({ content: { modelJson: JSON.stringify({
          rules: [{ name: '高风险客户', conditions: [{ label: '年龄条件', leftOperand: { kind: 'REFERENCE', refId: 7 } }] }],
          script: '\nreturn resourceVersionValue("VARIABLE",7,"BUSINESS_VERSION:81", "");',
        }) } })
      }
    }
    await wrapper.vm.$nextTick()
    expect(wrapper.vm.dependencyReferenceLabel({ referencePath: '$.content.modelJson[json].rules[0].conditions[0].leftOperand.refId' })).toContain('高风险客户')
    expect(wrapper.vm.dependencyReferenceLabel({ referencePath: '$.content.modelJson[json].rules[0].conditions[0].leftOperand.refId' })).toContain('年龄条件')
    expect(wrapper.vm.dependencyReferenceLabel({ referencePath: '$.content.modelJson[json].script@8' })).toContain('第 2 行')
    wrapper.unmount()
  })
  test('依赖问题优先显示业务状态和处理建议，技术路径只作辅助定位', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    expect(wrapper.vm.resourceTypeLabel('VARIABLE')).toBe('字段')
    expect(wrapper.vm.dependencyStatusLabel('INACTIVE')).toBe('未发布/已停用')
    expect(wrapper.vm.dependencyNextAction({ resolutionStatus: 'INACTIVE' })).toContain('先发布并启用')
    expect(wrapper.vm.dependencyStatusType('RESOLVED')).toBe('success')
    wrapper.unmount()
  })

  test('已删除历史版本不能从审批页面发起恢复', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.vm.restoreVersion({ id: 18, versionNo: 1, deleted: true })
    expect(restoreGovernanceVersion).not.toHaveBeenCalled()
    wrapper.unmount()
  })
  test('系统配置审批显示分组名称，历史快照只能查看和对比', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.setData({ detail: { ...wrapper.vm.detail, request: {
      id: 80, resourceType: 'SYSTEM_SETTING', resourceId: 4, status: 'APPROVED',
      submittedSnapshotJson: '{"settingName":"对外结果码"}'
    } } })
    expect(wrapper.vm.resourceTitle).toBe('系统配置 · 对外结果码')
    expect(wrapper.text()).toContain('调整配置请在系统配置页提交新审批')
    expect(wrapper.text()).not.toContain('可新增或复用版本号')
    await wrapper.vm.restoreVersion({ id: 3, versionNo: 2 })
    expect(restoreGovernanceVersion).not.toHaveBeenCalled()
    wrapper.unmount()
  })
  test('新增草稿未送审可删除，待审批时必须先驳回且不显示撤回入口', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.setData({ detail: { request: { id: 80, resourceType: 'VARIABLE', resourceId: 8, action: 'CREATE', status: 'EDITING', draftSnapshotJson: '{}' }, diff: { fields: [] }, versions: [] } })
    expect(wrapper.vm.pendingNewContent).toBe(false)
    expect(wrapper.vm.availableActions.find(action => action.key === 'cancel').title).toBe('删除新增草稿')
    await wrapper.setData({ detail: { ...wrapper.vm.detail, request: { ...wrapper.vm.detail.request, status: 'PENDING' } } })
    expect(wrapper.vm.pendingNewContent).toBe(true)
    expect(wrapper.text()).not.toContain('撤回新增申请')
    expect(wrapper.html()).toContain('须先由审批人驳回')
    wrapper.unmount()
  })
  test('万字段 API 审批按页显示差异，可按路径搜索并显示接口名称', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    await wrapper.setData({ detail: { request: { id: 80, resourceType: 'EXTERNAL_API', resourceId: 0, status: 'EDITING', submittedSnapshotJson: null, draftSnapshotJson: '{"apiName":"华融三步查询"}' }, diff: { fields: Array.from({ length: 10001 }, (_, index) => ({ key: `$.sample.QY_${index}`, changed: true, changeType: 'ADDED', rightValue: 0 })) }, versions: [] } })
    expect(wrapper.vm.resourceTitle).toBe('华融三步查询')
    expect(wrapper.findAll('.diff-row')).toHaveLength(0)
    await wrapper.setData({ fieldPanels: ['fields'], compareLeftKey: 'EMPTY' })
    expect(wrapper.findAll('.diff-row')).toHaveLength(30)
    await wrapper.setData({ fieldQuery: 'QY_9999' })
    expect(wrapper.findAll('.diff-row')).toHaveLength(1)
    expect(wrapper.find('.diff-row').text()).toContain('QY_9999')
    wrapper.unmount()
  })
  test('审批请求失败保留意见和对话框，不产生未处理拒绝', async () => {
    const wrapper = shallowMount(ApprovalActionDialog)
    wrapper.vm.open({ id: 12 }, 'approve')
    wrapper.vm.comment = '审查意见'
    approveGovernanceRequest.mockRejectedValueOnce(Object.assign(new Error('发布写入失败'), { requestErrorNotified: true }))
    await expect(wrapper.vm.confirm()).resolves.toBeUndefined()
    expect(wrapper.vm.visible).toBe(true)
    expect(wrapper.vm.comment).toBe('审查意见')
    expect(wrapper.vm.loading).toBe(false)
    expect(wrapper.emitted('completed')).toBeUndefined()
    expect(ElMessage.success).not.toHaveBeenCalled()
    wrapper.unmount()
  })
  beforeEach(() => {
    vi.clearAllMocks()
  })

  afterEach(() => {
    clearCurrentUser()
  })

  test('左右展示基准和当前审批版本差异', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()

    expect(wrapper.text()).toContain('基准版本')
    expect(wrapper.vm.compareLeftLabel).toBe('历史生效 V2')
    expect(wrapper.vm.compareRightLabel).toBe('当前审批（冻结快照）')
    await wrapper.setData({ fieldPanels: ['fields'] })
    expect(wrapper.text()).toContain('db-old')
    expect(wrapper.text()).toContain('db-new')
  })

  test('敏感字段只显示配置状态且审批历史保留', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()

    await wrapper.setData({ fieldPanels: ['fields'] })
    expect(wrapper.text()).toContain('敏感内容受保护')
    expect(wrapper.text()).toContain('same-user')
    expect(wrapper.text()).not.toContain('top-secret')
  })

  test('非申请人不显示草稿预检提交和撤回操作', async() => {
    setCurrentUser({
      username: 'other-user',
      permissions: ['approval:submit', 'approval:approve']
    })
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    wrapper.vm.detail = {
      ...wrapper.vm.detail,
      request: {
        ...wrapper.vm.detail.request,
        status: 'EDITING'
      }
    }
    await wrapper.vm.$nextTick()
    const buttonLabels = wrapper.findAll('el-button-stub')
      .map(button => button.text().trim())

    expect(buttonLabels).not.toContain('依赖预检')
    expect(buttonLabels).not.toContain('提交审批')
    expect(buttonLabels).not.toContain('取消申请')
  })

  test('关联删除审批以移出项目描述且不显示资源 0', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    wrapper.vm.detail = {
      request: {
        id: 18,
        resourceType: 'RULE_PROJECT_BINDING',
        resourceId: 15,
        action: 'DELETE',
        status: 'EDITING',
        draftSnapshotJson: '{"id":15,"definitionId":30,"projectId":9,' +
          '"ruleName":"共享评分规则","projectName":"风控项目"}'
      },
      diff: { fields: [] }
    }
    await wrapper.vm.$nextTick()

    expect(wrapper.vm.resourceTypeLabel('RULE_PROJECT_BINDING')).toBe(
      '项目规则关联'
    )
    expect(wrapper.vm.resourceTitle).toBe(
      '将规则“共享评分规则”移出项目“风控项目”'
    )
    expect(wrapper.text()).not.toContain('项目规则关联 #0')
  })

  test('返回审批详情来源页而不是固定跳审批管理页', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    const original = window.history.state
    window.history.replaceState({ back: '/project?projectId=9' }, '')
    try {
      wrapper.vm.actionCompleted('approve', { id: 12, status: 'APPROVED' })
    } finally {
      window.history.replaceState(original, '')
    }

    expect(wrapper.vm.navigation.back).toHaveBeenCalledTimes(1)
    expect(wrapper.vm.navigation.push).not.toHaveBeenCalled()
  })

  test('直接打开的审批详情完成后回到对应项目的审批列表', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    wrapper.vm.route.query = { projectId: '9' }
    wrapper.vm.actionCompleted('cancel', { id: 12, status: 'CANCELLED' })
    expect(wrapper.vm.navigation.replace).toHaveBeenCalledWith({ path: '/approval', query: { projectId: 9 } })
    wrapper.unmount()
  })

  test('配置差异可选择历史生效版本与当前审批版本比较', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()

    wrapper.vm.compareGovernanceVersion(wrapper.vm.detail.versions[0])

    expect(wrapper.vm.compareLeftKey).toBe('VERSION:3')
    expect(wrapper.vm.compareRightKey).toBe('CURRENT')
    expect(wrapper.vm.compareOriginal).toBe('{"host":"db-old","port":3306}')
    expect(wrapper.vm.compareModified).toBe('{"host":"db-new","port":3306}')
  })

  test('规则审批将评分卡按业务配置并排渲染并保留技术差异', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} }, stubs: { VersionSnapshotPanel: false } }
    })
    await flushPromises()
    const oldModel = {
      initialScore: 100,
      resultVar: { varCode: 'totalScore' },
      scoreItems: [{ id: 'age', conditionLabel: '年龄', varCode: 'age', operator: '>=', value: 18, score: 10, weight: 1 }],
      thresholds: []
    }
    const newModel = {
      ...oldModel,
      scoreItems: [{ ...oldModel.scoreItems[0], score: 20 }]
    }
    wrapper.vm.detail = {
      request: {
        id: 20,
        resourceType: 'RULE',
        resourceId: 8,
        status: 'PENDING',
        baseVersionNo: 2,
        submittedSnapshotJson: JSON.stringify({
          modelType: 'SCORE',
          content: { modelJson: JSON.stringify(newModel) }
        })
      },
      versions: [{
        id: 3,
        versionNo: 2,
        snapshotJson: JSON.stringify({
          modelType: 'SCORE',
          content: { modelJson: JSON.stringify(oldModel) }
        })
      }],
      diff: { fields: [] }
    }
    await wrapper.vm.$nextTick()

    expect(wrapper.findComponent({ name: 'ResourceVersionPreview' }).props('comparing')).toBe(true)
    expect(wrapper.findComponent({ name: 'JsonVersionDiff' }).exists()).toBe(false)
    const controls = wrapper.findComponent({ name: 'VersionSnapshotPanel' }).findComponent({ name: 'ElCollapse' })
    controls.vm.$emit('update:modelValue', ['detail', 'raw'])
    await wrapper.vm.$nextTick()
    const businessDiff = wrapper.findComponent({ name: 'RuleVersionDiff' })
    expect(businessDiff.exists()).toBe(true)
    expect(businessDiff.props('modelType')).toBe('SCORE')
    expect(JSON.parse(businessDiff.props('leftVersion').modelJson).scoreItems[0].score).toBe(10)
    expect(JSON.parse(businessDiff.props('rightVersion').modelJson).scoreItems[0].score).toBe(20)
    expect(wrapper.find('[data-testid="business-config-diff"]').exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'JsonVersionDiff' }).exists()).toBe(true)
  })

  test('配置差异不重复渲染左右版本标题条', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} }, stubs: { VersionSnapshotPanel: false } }
    })
    await flushPromises()

    expect(wrapper.find('.diff-columns-head').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'JsonVersionDiff' }).exists()).toBe(false)
    wrapper.findComponent({ name: 'VersionSnapshotPanel' }).findComponent({ name: 'ElCollapse' }).vm.$emit('update:modelValue', ['raw'])
    await wrapper.vm.$nextTick()
    expect(wrapper.findComponent({ name: 'JsonVersionDiff' }).exists()).toBe(true)
  })

  test('版本选择器分列展示且差异总结紧跟配置差异标题', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()

    expect(wrapper.find('h2 .diff-summary').exists()).toBe(true)
    expect(wrapper.find('.section-heading > .diff-summary').exists()).toBe(false)
    expect(wrapper.vm.compareStatusLabel).toBe('内容有差异')
    expect(wrapper.find('.version-selector-left').exists()).toBe(true)
    expect(wrapper.find('.version-selector-right').exists()).toBe(true)
  })

  test('血缘依赖区复用统一血缘图组件并启用完整画布能力', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    wrapper.vm.detail = {
      ...wrapper.vm.detail,
      request: {
        ...wrapper.vm.detail.request,
        resourceType: 'RULE',
        resourceId: 27
      }
    }
    await wrapper.vm.$nextTick()

    const graph = wrapper.findComponent({ name: 'LineageGraph' })
    expect(graph.exists()).toBe(true)
    expect(graph.props()).toMatchObject({
      embedded: true,
      initialNodeType: 'RULE',
      initialNodeId: 27,
      initialDirection: 'ALL'
    })
  })

  test('数据对象审批复用血缘图并将引用路径解析为具体内容', async() => {
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    wrapper.vm.detail = {
      ...wrapper.vm.detail,
      request: {
        ...wrapper.vm.detail.request,
        resourceType: 'DATA_OBJECT',
        resourceId: 3,
        submittedSnapshotJson: JSON.stringify({
          fields: [{ projectId: 3, varLabel: '项目归属' }]
        })
      },
      dependencies: [{
        targetResourceType: 'PROJECT',
        targetResourceId: 3,
        targetVersionNo: 1,
        referencePath: '$.fields[0].projectId'
      }]
    }
    await wrapper.vm.$nextTick()

    expect(wrapper.vm.lineageNodeType).toBe('DATA_OBJECT')
    expect(wrapper.vm.lineageNodeId).toBe(3)
    expect(wrapper.vm.dependencyReferenceLabel(wrapper.vm.detail.dependencies[0]))
      .toBe('字段 1（项目归属） · 项目 ID = 3')
    expect(wrapper.findComponent({ name: 'LineageGraph' }).props()).toMatchObject({
      embedded: true,
      initialNodeType: 'DATA_OBJECT',
      initialNodeId: 3,
      initialDirection: 'ALL'
    })
  })

  test('已生效的函数审批以函数 ID 打开血缘图', async () => {
    const wrapper = shallowMount(ApprovalDetail, { global: { directives: { permission: {} } } })
    await flushPromises()
    wrapper.vm.detail = { ...wrapper.vm.detail, request: { ...wrapper.vm.detail.request, resourceType: 'FUNCTION', resourceId: 17, status: 'APPROVED' } }
    await wrapper.vm.$nextTick()
    expect(wrapper.getComponent({ name: 'LineageGraph' }).props()).toMatchObject({
      embedded: true, initialNodeType: 'FUNCTION', initialNodeId: 17,
    })
  })

  test('规则审批可直接打开对应冻结修订设计', async() => {
    definitionApi.listRuleRevisions.mockResolvedValueOnce({
      data: [{
        id: 21,
        definitionId: 29,
        state: 'REVIEW',
        governanceRequestId: 12
      }]
    })
    const wrapper = shallowMount(ApprovalDetail, {
      global: { directives: { permission: {} } }
    })
    await flushPromises()
    wrapper.vm.detail = {
      ...wrapper.vm.detail,
      request: {
        ...wrapper.vm.detail.request,
        resourceType: 'RULE',
        resourceId: 29,
        submittedSnapshotJson: JSON.stringify({
          id: 29,
          modelType: 'RULE_SET'
        })
      }
    }
    await wrapper.vm.$nextTick()

    const button = wrapper.findAll('el-button-stub')
      .find(item => item.text().trim() === '打开规则设计')
    expect(button).toBeDefined()
    await button.trigger('click')
    await flushPromises()

    expect(wrapper.vm.navigation.push).toHaveBeenCalledWith({
      name: 'RuleSet',
      params: { id: '29' },
      query: { sourceType: 'REVISION', sourceId: '21' }
    })
  })

  test('审批时发现内容漂移提示已生成可编辑草稿', async() => {
    approveGovernanceRequest.mockResolvedValueOnce({
      data: { status: 'CONFLICT' }
    })
    const wrapper = shallowMount(ApprovalActionDialog)
    wrapper.vm.open({ id: 12 }, 'approve')
    await wrapper.vm.confirm()

    expect(wrapper.emitted('completed')).toBeUndefined()
    expect(wrapper.emitted('refresh')).toHaveLength(1)
    expect(ElMessage.warning).toHaveBeenCalledWith(
      '审批内容或依赖已变化，已生成可编辑草稿，请重新提交审批'
    )
    expect(ElMessage.success).not.toHaveBeenCalled()
  })
})
