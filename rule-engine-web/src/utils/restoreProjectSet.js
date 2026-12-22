import {
  checkRuleRegressionReports, executeApiScenarioValidated, getRuleLifecycleTimeline, getRuleRevision, listApiScenarios,
  publishRuleRevision, submitRuleRevision,
} from '@/api/definition'
import { approveGovernanceRequest, getGovernanceRequest, submitGovernanceRequest } from '@/api/governance'

const comment = '离线迁移：在目标环境发布'
const legacyComment = '离线迁移：在目标环境回归并发布'

function validationFailure(data) {
  if (data?.execution?.success === false && data.execution.errorMessage) return data.execution.errorMessage
  const validation = data?.validation
  const paths = [...new Set((validation?.diffs || []).map(diff => diff.path).filter(Boolean))]
  const checks = (validation?.checks || []).filter(check => check.status === 'FAILED').map(check => check.label || check.path).filter(Boolean)
  const locations = [...paths, ...checks].slice(0, 6)
  const cause = validation?.message || '请查看规则测试记录'
  return locations.length ? cause + '（' + locations.join('、') + '）' : cause
}

async function verifyCases(step, progress) {
  const source = { sourceType: 'REVISION', sourceId: String(step.actionId), lockVersion: String(step.lockVersion) }
  const cases = ((await listApiScenarios(step.targetId)).data || []).filter(row => Number(row.status) === 1)
  for (const item of cases) {
    progress(`执行固定用例 · ${item.scenarioName}`)
    const response = await executeApiScenarioValidated(step.targetId, { scenarioId: item.id, executionSource: source }, 1800000)
    if (!response.data?.execution?.success || response.data?.validation?.status !== 'PASSED') {
      throw new Error(`规则 ${step.code || step.targetId} 的固定用例「${item.scenarioName}」未通过：${validationFailure(response.data)}`)
    }
  }
  progress('核对固定用例回归结果')
  const gate = (await checkRuleRegressionReports(step.targetId, step.actionId)).data
  if (!gate?.allowed) throw new Error(gate?.message || '当前修订的固定用例回归未通过')
}

async function approve(id, type, owner, digest, progress) {
  progress('核对审批单和目标资源')
  let request = (await getGovernanceRequest(id)).data?.request
  if (!request || request.resourceType !== type || String(request.resourceId) !== String(owner)
      || (digest && request.snapshotDigest !== digest)) throw new Error('待发布配置在导入后已变更，请在审批管理中复核')
  if (request.status === 'EDITING') {
    progress('提交审批单')
    await submitGovernanceRequest(id, comment, request.snapshotDigest)
    request = (await getGovernanceRequest(id)).data?.request
  }
  if (request?.status === 'PENDING') {
    progress('审批并使配置生效')
    const approved = await approveGovernanceRequest(id, comment)
    if (approved.data?.status !== 'APPROVED') throw new Error('审批未生效，请查看审批意见')
  } else if (request?.status !== 'APPROVED') throw new Error('审批单已变更，请在审批管理中复核')
}

export async function restorePublishedStep(step, progress, { runRegression = false } = {}) {
  if (step.type === 'EXPERIMENT') {
    await approve(step.actionId, step.type, step.targetId, step.digest, progress)
    return
  }
  let revision = (await getRuleRevision(step.targetId, step.actionId)).data
  if (revision?.state === 'PUBLISHED') return
  if (revision?.state === 'REVIEW' || revision?.state === 'APPROVED') {
    // 提交会把草稿摘要替换为含依赖的预检摘要。每次保存、提交、审批都使锁版本递增。
    const transitions = revision.state === 'REVIEW' ? 1 : 2
    if (!revision.governanceRequestId || !revision.contentDigest || !Number.isInteger(step.lockVersion)
        || Number(revision.lockVersion) !== step.lockVersion + transitions) {
      throw new Error('导入的规则修订已变更，请重新复核')
    }
    const events = (await getRuleLifecycleTimeline(step.targetId)).data || []
    if (!events.some(event => String(event.revisionId) === String(step.actionId)
        && event.action === 'SUBMIT' && event.fromState === 'DRAFT' && event.toState === 'REVIEW'
        && [comment, legacyComment].includes(event.comment) && event.contentDigest === revision.contentDigest)) {
      throw new Error('未找到与本次迁移修订一致的提交记录，请重新复核')
    }
  } else if (!revision || revision.contentDigest !== step.digest) throw new Error('导入的规则修订已变更，请重新复核')
  if (revision.state === 'DRAFT') {
    if (Number(revision.lockVersion) !== step.lockVersion) throw new Error('导入的草稿已被编辑，请在规则工作台复核')
    if (runRegression) await verifyCases(step, progress)
    progress('提交审批')
    await submitRuleRevision(step.targetId, step.actionId, { comment, expectedLockVersion: step.lockVersion, expectedContentDigest: step.digest })
    revision = (await getRuleRevision(step.targetId, step.actionId)).data
  }
  if (revision?.state === 'REVIEW' && revision.governanceRequestId) {
    await approve(revision.governanceRequestId, 'RULE', step.targetId, null, progress)
    revision = (await getRuleRevision(step.targetId, step.actionId)).data
  }
  if (revision?.state === 'APPROVED') {
    progress('发布已审批的规则修订')
    await publishRuleRevision(step.targetId, step.actionId, { comment })
    revision = (await getRuleRevision(step.targetId, step.actionId)).data
  }
  if (revision?.state !== 'PUBLISHED') throw new Error('规则尚未发布，请在规则工作台复核')
}
