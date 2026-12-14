import { parseBillingSummary } from '@/utils/metadataResponse'
import Approval from '@/views/approval/ApprovalDetail.vue'
import Dashboard from '@/views/dashboard/DashboardHome.vue'
import Database from '@/views/database/DatabaseDetail.vue'
import Log from '@/views/log/ExecutionLog.vue'
import RuleTest from '@/views/test/RuleTest.vue'
import Model from '@/views/model/ModelDetail.vue'
import Experiment from '@/views/experiment/ExperimentDetail.vue'
import Receipt from '@/components/transfer/TransferPlanReceipt.vue'
import Billing from '@/views/billing/BillingList.vue'
import Api from '@/views/datasource/ApiDetail.vue'
import examples from '@/constants/designerAcceptanceExamples'
import { executionDiagnosis } from '@/utils/executionDiagnosis'

test('跨项目变更区分资源归属、当前可见下游和缺失基准', () => {
  const vm = { request: { resourceType: 'RULE', action: 'UPDATE', resourceId: 20, projectId: 7, baseVersionId: 8 },
    requestSnapshot: () => ({}), hasLiveLineage: true, lineageNodeId: 20, lineageNodeType: 'RULE',
    impactGraph: { startNode: { id: 'RULE:20' }, nodes: [{ id: 'RULE:2', projectId: 7 }, { id: 'RULE:3', projectId: 9 }, { id: 'RULE:4', projectId: 5 }],
      edges: [{ from: 'RULE:20', to: 'RULE:2' }, { from: 'RULE:2', to: 'RULE:3' }, { from: 'RULE:3', to: 'RULE:2' }, { from: 'RULE:4', to: 'RULE:20' }] } }
  expect(Approval.computed.ownership.call(vm)).toContain('#7')
  expect(Approval.computed.visibleImpact.call(vm)).toMatchObject({ count: 2, projects: ['7', '9'], other: ['9'] })
  expect(Approval.computed.baseLabel.call(vm)).not.toBe('新资源')
  vm.request = { resourceType: 'RULE_PROJECT_BINDING', projectId: 9, resourceId: 15, action: 'DELETE' }
  expect(Approval.computed.ownership.call(vm)).toContain('关联')
  vm.request = { resourceType: 'RULE', action: 'UPDATE' }
  expect(Approval.computed.ownership.call(vm)).toContain('未确认')
})

test('级联回归只选启用用例，执行成功和校验通过分开统计', () => {
  const vm = { testCases: [{ id: 3, status: 0 }, { id: '4', status: 1 }, { id: 5, status: 1 }], batchTotal: 5,
    batchResults: [{ success: true, validationStatus: 'PASSED' }, { success: true, validationStatus: 'FAILED' },
      { success: false, validationStatus: 'PASSED' }, { success: true, validationStatus: 'NOT_CONFIGURED' }] }
  expect(RuleTest.computed.enabledCaseIds.call(vm)).toEqual(['4', 5])
  expect(RuleTest.computed.batchSummary.call(vm)).toEqual({ passed: 1, failed: 2, unchecked: 1, remaining: 1 })
})

test.each(['TABLE', 'TREE', 'FLOW', 'RULE_SET', 'CROSS', 'CROSS_ADV', 'SCORE', 'SCORE_ADV', 'SCRIPT'])('%s 至少三条互异的可编辑验收样例', type => {
  const rows = examples[type][2]
  expect(new Set(rows.map(row => JSON.stringify(row[1]))).size).toBeGreaterThanOrEqual(3)
  expect(new Set(rows.map(row => JSON.stringify(row[2]))).size).toBeGreaterThan(1)
  expect(rows.every(([name, input, expected]) => name && input && expected !== undefined)).toBe(true)
})

test('试调提示展示重试、缓存与计费，异步多步不推断总费用', () => {
  const vm = { form: { retryCount: 2, requestMode: 'ASYNC', responseCacheSeconds: 60, executionConfig: '{"steps":[{},{}]}' }, billingConfig: { mode: 'HIT' } }
  const hint = Api.computed.trialSummary.call(vm)
  expect(hint).toContain('2 个步骤')
  expect(hint).toContain('60 秒')
  expect(hint).toContain('命中计费')
  vm.form.executionConfig = '{"retryBranches":[{"retryCount":4},{"retryCount":1}]}'
  expect(Api.computed.trialSummary.call(vm)).toContain('单轮最多尝试 5 次')
})

test('连接池最小空闲允许为零且不能超过上限', () => {
  const issue = form => Database.computed.poolIssue.call({ form })
  expect(issue({ minIdle: 0, maxPoolSize: 1 })).toBe('')
  expect(issue({ minIdle: 3, maxPoolSize: 2 })).toContain('最小空闲')
  expect(issue({ connectionTimeoutMs: 150 })).toContain('250')
})

test('模型试算后修改输入或输入变得无效时不再把历史结果交给固定用例', () => {
  const vm = { testResult: { success: true }, testedParamsJson: '{"x":0}', readModelTestParams: () => ({ x: 0 }) }
  expect(Model.computed.testResultOutdated.call(vm)).toBe(false)
  vm.readModelTestParams = () => ({ x: 1 })
  expect(Model.computed.testResultOutdated.call(vm)).toBe(true)
  vm.readModelTestParams = () => { throw new Error('invalid') }
  expect(Model.computed.testResultOutdated.call(vm)).toBe(true)
})

test('比例预演独立计算生产与测试组，舍入后总量守恒，不写回分组', () => {
  const groups = [33.33, 33.33, 33.34].map((trafficRatio, i) => ({ groupCode: String(i), trafficRatio, ruleId: i + 1 }))
  const vm = { previewCount: 10, isFallbackGroup: () => false }
  const preview = Experiment.methods.previewGroups.call(vm, groups, 'RATIO')
  expect(preview.map(item => item.count)).toEqual([3, 3, 4])
  expect(groups[0].count).toBeUndefined()
  expect(Experiment.methods.previewGroups.call(vm, groups.slice(0, 2), 'RATIO')).toEqual([])
  expect(Experiment.methods.previewGroups.call(vm, groups, 'CONDITION').every(row => row.count == null)).toBe(true)
})

test('日志按执行时项目 ID 归属，诊断仅从已记录调用中找最慢阶段', () => {
  expect(Log.methods.currentDetailProjectId.call({ detail: { projectId: 8, projectCode: 'Reused' }, projectList: [{ id: 9, projectCode: 'Reused' }] })).toBe(8)
  const event = durationMs => ({ type: 'MODULE_CALL', moduleType: 'API', durationMs })
  const result = executionDiagnosis({ traceInfo: JSON.stringify({ events: [event(4), event(22)], output: event(999) }) })
  expect(result.slowest.durationMs).toBe(22)
  expect(executionDiagnosis({ traceInfo: JSON.stringify([event(null)]) }).slowest).toBeNull()
})

test('看板分区失败重试沿用已查询条件，清空日期不得沿用旧区间', async () => {
  const vm = { sections: { operations: {} }, appliedFilters: { projectId: 1 }, queryParams: () => ({ projectId: 2 }),
    filters: { startTime: '2026-10-01 00:00:00', endTime: '2026-10-01 10:00:00' }, dateRange: null }
  const loader = vi.fn().mockResolvedValue({ data: {} })
  await Dashboard.methods.loadSection.call(vm, 'operations', loader)
  expect(loader).toHaveBeenCalledWith({ projectId: 1 })
  expect(Dashboard.methods.syncDateRange.call(vm)).toBe(false)
})

test('核对本页单币金额、缺失金额与次数差异，不把未知金额当作零', () => {
  const row = { totalCount: 2, successCount: 1, failCount: 1, currency: 'CNY' }
  const summaryList = [{ ...row, totalAmount: '9007199254740993.01' }, { ...row, totalAmount: '0.09' },
    { ...row, currency: 'USD', totalAmount: null, failCount: 0 }]
  const check = Billing.computed.pageReconciliation.call({ summaryList })
  expect(check.totals).toEqual(['CNY 9007199254740993.10'])
  expect(check.missing).toBe(1)
  expect(check.conflicts).toEqual([3])
})

test('迁移整包已完成不代表每条资源落实，缺回执和不同版本分别提示', () => {
  const vm = { statusLabel: '执行完成', plan: { planStatus: 'APPLIED',
    resources: [{ key: 'a', plannedVersion: 1 }, { key: 'b', plannedVersion: 2 }],
    execution: { resources: [{ sourceKey: 'a', targetId: 42, businessVersion: 3, status: 'PUBLISHED' }] } } }
  const rows = Receipt.computed.rows.call(vm)
  expect(rows[0].reviewIssue).toContain('版本')
  expect(rows[1].state).toContain('缺少')
  expect(rows[1].version).not.toBe(2)
})

test('汇总接口保留数据库金额的原始小数和长标识，金额文字不被二次解析', () => {
  const response = parseBillingSummary('{"data":{"records":[{"id":9007199254740993,"totalAmount":999999999999.123456,"billingName":"totalAmount:12"}]}}')
  expect(response.data.records[0]).toEqual({ id: '9007199254740993', totalAmount: '999999999999.123456', billingName: 'totalAmount:12' })
})

test('审批摘要按嵌套字段归纳业务变化，隐藏技术标签并保留原始差异', () => {
  const changedFields = ['$.content.compileTime', '$.content.id', '$.content.scriptMode', '$.content.updateTime',
    '$.inputFieldsJson[0].exampleValue', '$.outputFieldsJson[0].id', '$._ruleRevisionId']
    .map(key => ({ key, label: key.split('.').at(-1) }))
  const summary = Approval.computed.changeHighlights.call({ changedFields })
  expect(summary).toContain('脚本模式')
  expect(summary).toContain('输入字段')
  expect(summary).not.toMatch(/compileTime|scriptMode|updateTime|_ruleRevisionId/)
  expect(changedFields).toHaveLength(7)
})
