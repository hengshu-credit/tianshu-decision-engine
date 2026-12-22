import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  checkRuleRegressionReports, executeApiScenarioValidated, getRuleLifecycleTimeline, getRuleRevision, listApiScenarios,
  publishRuleRevision, submitRuleRevision,
} from '@/api/definition'
import { approveGovernanceRequest, getGovernanceRequest } from '@/api/governance'
import { restorePublishedStep } from '@/utils/restoreProjectSet'

vi.mock('@/api/definition', () => ({
  checkRuleRegressionReports: vi.fn(), executeApiScenarioValidated: vi.fn(), getRuleLifecycleTimeline: vi.fn(), getRuleRevision: vi.fn(),
  listApiScenarios: vi.fn(), submitRuleRevision: vi.fn(), publishRuleRevision: vi.fn(),
}))
vi.mock('@/api/governance', () => ({
  approveGovernanceRequest: vi.fn(), getGovernanceRequest: vi.fn(), submitGovernanceRequest: vi.fn(),
}))

const step = { type: 'RULE', targetId: '12', actionId: '20', digest: 'digest', lockVersion: 3 }
const draft = { state: 'DRAFT', contentDigest: 'digest', lockVersion: 3 }
const submitted = { revisionId: 20, action: 'SUBMIT', fromState: 'DRAFT', toState: 'REVIEW',
  comment: '离线迁移：在目标环境回归并发布', contentDigest: 'frozen' }
const review = { state: 'REVIEW', lockVersion: 4, governanceRequestId: 31, contentDigest: 'frozen' }
const approved = { ...review, state: 'APPROVED', lockVersion: 5 }
const cases = [{ id: 45, status: 1, scenarioName: '正常进件' }, { id: 46, status: 0, scenarioName: '手工联调' }]

describe('项目合集恢复源发布状态', () => {
  beforeEach(() => { vi.resetAllMocks() })
  it('默认直接提交已核对的草稿，不执行用例或读取回归报告', async () => {
    getRuleRevision.mockResolvedValueOnce({ data: draft }).mockResolvedValueOnce({ data: { state: 'PUBLISHED' } })
    listApiScenarios.mockResolvedValue({ data: cases })
    await restorePublishedStep(step, vi.fn())
    expect(listApiScenarios).not.toHaveBeenCalled()
    expect(executeApiScenarioValidated).not.toHaveBeenCalled()
    expect(checkRuleRegressionReports).not.toHaveBeenCalled()
    expect(submitRuleRevision).toHaveBeenCalledWith('12', '20', expect.objectContaining({ expectedLockVersion: 3, expectedContentDigest: 'digest' }))
  })
  it('明确要求回归时仅对绑定修订执行启用用例，校验通过后提交和审批', async () => {
    getRuleRevision.mockResolvedValueOnce({ data: draft })
      .mockResolvedValueOnce({ data: { state: 'REVIEW', governanceRequestId: '31' } })
      .mockResolvedValueOnce({ data: { state: 'PUBLISHED' } })
    listApiScenarios.mockResolvedValue({ data: cases })
    executeApiScenarioValidated.mockResolvedValue({ data: { execution: { success: true }, validation: { status: 'PASSED' } } })
    checkRuleRegressionReports.mockResolvedValue({ data: { allowed: true } })
    getGovernanceRequest.mockResolvedValue({ data: { request: { resourceType: 'RULE', resourceId: 12, status: 'PENDING' } } })
    approveGovernanceRequest.mockResolvedValue({ data: { status: 'APPROVED' } })
    await restorePublishedStep(step, vi.fn(), { runRegression: true })
    expect(executeApiScenarioValidated).toHaveBeenCalledTimes(1)
    expect(executeApiScenarioValidated).toHaveBeenCalledWith('12', {
      scenarioId: 45, executionSource: { sourceType: 'REVISION', sourceId: '20', lockVersion: '3' },
    }, 1800000)
    expect(submitRuleRevision).toHaveBeenCalledWith('12', '20', expect.objectContaining({ expectedContentDigest: 'digest', expectedLockVersion: 3 }))
    expect(approveGovernanceRequest).toHaveBeenCalledWith('31', expect.any(String))
  })
  it('失败的用例和导入后被编辑的修订都不能触发提交', async () => {
    getRuleRevision.mockResolvedValueOnce({ data: { ...draft, lockVersion: 4 } }).mockResolvedValueOnce({ data: draft })
    await expect(restorePublishedStep(step, vi.fn())).rejects.toThrow('草稿已被编辑')
    expect(listApiScenarios).not.toHaveBeenCalled()
    listApiScenarios.mockResolvedValue({ data: cases })
    executeApiScenarioValidated.mockResolvedValue({ data: { execution: { success: true }, validation: { status: 'FAILED' } } })
    await expect(restorePublishedStep(step, vi.fn(), { runRegression: true })).rejects.toThrow('正常进件')
    expect(submitRuleRevision).not.toHaveBeenCalled()
    expect(approveGovernanceRequest).not.toHaveBeenCalled()
  })
  it('未启用用例时可以直接送审，已启用用例失败时显示实际执行原因', async () => {
    getRuleRevision.mockResolvedValue({ data: draft })
    listApiScenarios.mockResolvedValueOnce({ data: [] })
    checkRuleRegressionReports.mockResolvedValue({ data: { allowed: true, requiredCount: 0 } })
    submitRuleRevision.mockRejectedValueOnce(new Error('测试提交边界'))
    await expect(restorePublishedStep(step, vi.fn(), { runRegression: true })).rejects.toThrow('测试提交边界')
    expect(executeApiScenarioValidated).not.toHaveBeenCalled()
    expect(submitRuleRevision).toHaveBeenCalledTimes(1)
    listApiScenarios.mockResolvedValueOnce({ data: [{ id: 8, status: 1, scenarioName: '查询' }] })
    executeApiScenarioValidated.mockResolvedValueOnce({ data: { execution: { success: false, errorMessage: '数据库连接失败' },
      validation: { status: 'FAILED', message: '与JSON预期快照不同' } } })
    await expect(restorePublishedStep(step, vi.fn(), { runRegression: true })).rejects.toThrow('规则 12 的固定用例「查询」未通过：数据库连接失败')
    expect(submitRuleRevision).toHaveBeenCalledTimes(1)
  })
  it.each([review, approved])('提交或审批中断后续跑 $state，核对冻结摘要并完成发布', async revision => {
    getRuleRevision.mockResolvedValueOnce({ data: revision })
    if (revision.state === 'REVIEW') getRuleRevision.mockResolvedValueOnce({ data: approved })
    getRuleRevision.mockResolvedValueOnce({ data: { state: 'PUBLISHED' } })
    getRuleLifecycleTimeline.mockResolvedValue({ data: [submitted] })
    getGovernanceRequest.mockResolvedValue({ data: { request: { resourceType: 'RULE', resourceId: 12, status: 'PENDING' } } })
    approveGovernanceRequest.mockResolvedValue({ data: { status: 'APPROVED' } })
    await restorePublishedStep(step, vi.fn())
    expect(submitRuleRevision).not.toHaveBeenCalled()
    expect(approveGovernanceRequest).toHaveBeenCalledTimes(revision.state === 'REVIEW' ? 1 : 0)
    expect(publishRuleRevision).toHaveBeenCalledWith('12', '20', expect.any(Object))
  })
  it.each([
    [{ ...review, lockVersion: 5 }, submitted],
    [review, { ...submitted, revisionId: 21 }],
    [review, { ...submitted, contentDigest: 'other' }],
    [approved, { ...submitted, comment: '人工提交' }],
  ])('编辑过草稿或提交记录不匹配时拒绝续跑', async (revision, event) => {
    getRuleRevision.mockResolvedValue({ data: revision })
    getRuleLifecycleTimeline.mockResolvedValue({ data: [event] })
    await expect(restorePublishedStep(step, vi.fn())).rejects.toThrow('复核')
    expect(approveGovernanceRequest).not.toHaveBeenCalled()
    expect(publishRuleRevision).not.toHaveBeenCalled()
  })
})
