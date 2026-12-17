import request from './request'
import { createResourceDraft } from './governance'
import { metadataResponse, publicationRequest } from '@/utils/metadataResponse'

/**
 * 提交当前画布进行检查和编译，服务端最多先等待一秒，超时后按任务 ID 继续查询。
 *
 * @param {string|number} id 规则定义主键
 * @param {object} data 必传 modelJson 字符串，可成对附带 sourceType 和 sourceId
 * @returns {Promise<object>} 平台响应。data.status 表示任务状态，data.result.compileSuccess 表示脚本生成结果
 */
export function compileDesignerModel(id, data) {
  return request({ acceptExecutionFailure: true, url: `/rule/definition/${id}/designer/compile`, method: 'post', headers: { Prefer: 'wait=1' }, timeout: publicationRequest.timeout, data })
}

/** 用原规则主键和提交返回的 taskId 查询状态及报告，不能跨规则复用任务。 */
export function getDesignerCompileTask(id, taskId) {
  return request({ acceptExecutionFailure: true, url: `/rule/definition/${id}/designer/compile/${encodeURIComponent(taskId)}`, method: 'get' })
}

/** 仅等待唤醒提示。响应 data 为布尔值，超时返回 false 也要重新查询任务状态。 */
export function waitForDesignerCompileTask(id, taskId) {
  return request({ url: `/rule/definition/${id}/designer/compile/${encodeURIComponent(taskId)}/completion`, method: 'get' })
}

/**
 * 按一次明确的保存意图写入草稿。组装请求和重试标识请复用 ruleDraftMixin.saveDraftModel。
 *
 * @param {string|number} id 规则定义主键
 * @param {object} data 含 modelJson、requestId、saveMode。OVERWRITE 还须传 revisionId、lockVersion
 * @returns {Promise<object>} data.revision 为保存结果，data.issues 可能仍有阻止发布的错误
 */
export function saveDesignerDraft(id, data) {
  return request({ ...publicationRequest, url: `/rule/definition/${id}/designer/drafts`, method: 'post', data })
}

export function deleteDesignerDraft(id, revisionId, lockVersion) {
  return request({ url: `/rule/definition/${id}/revisions/${revisionId}`, method: 'delete', params: { lockVersion } })
}

/**
 * 读取业务版本与当前快照的对应关系。
 *
 * @param {string|number} id 规则定义主键
 * @param {boolean} [includeFields=true] 只展示选择器时传 false，避免解析字段详情
 * @returns {Promise<object>} data 为版本行数组。id 打开快照，bindingId 和 generation 用于覆盖发布
 */
export function listPublishedVersions(id, includeFields = true) {
  return request({ ...metadataResponse, url: `/rule/definition/${id}/published-versions`, method: 'get', params: { includeFields } })
}

/**
 * 提交发布审批。审批通过并生效前，生产执行仍使用原发布记录。
 *
 * @param {string|number} id 规则定义主键
 * @param {object} data 包含 revisionId、lockVersion、publishMode 和说明。覆盖时传 targetVersionId 和 targetGeneration
 * @returns {Promise<object>} 用 data.approvalRequestId 导航至审批详情
 */
export function publishDesignerDraft(id, data) {
  return request({ ...publicationRequest, url: `/rule/definition/${id}/designer/publish`, method: 'post', data })
}

export function listDefinitions(params) {
  return request({ ...metadataResponse, url: '/rule/definition/list', method: 'get', params })
}

export function listProjectDefinitions(projectId, params) {
  return request({ ...metadataResponse, url: `/rule/definition/project-list/${projectId}`, method: 'get', params })
}

export function getDefinition(id, { inlineError = false } = {}) {
  return request({ ...metadataResponse, inlineError, url: `/rule/definition/${id}`, method: 'get' })
}

/** 按正在查看的修订或快照获取引用目录。source 为来源查询对象，实时目录不传历史来源。 */
export function getRuleReferenceCatalog(id, source) {
  return request({ timeout: publicationRequest.timeout, url: `/rule/definition/${id}/reference-catalog`, method: 'get', params: source })
}

export function getContent(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/content/${definitionId}`, method: 'get' })
}

export function createDefinition(data) {
  return request({ ...metadataResponse, url: '/rule/definition', method: 'post', data })
}

export function updateDefinition(data) {
  return request({ url: '/rule/definition', method: 'put', data })
}

export function deleteDefinition(id) {
  return request({ ...metadataResponse, url: `/rule/governance/rules/${id}/delete`, method: 'post' })
}

export function createProjectBinding(definitionId, projectId) {
  return createResourceDraft(
    'RULE_PROJECT_BINDING',
    { definitionId, projectId },
    'CREATE',
    {
      projectId,
      changeSummary: '将全局规则加入项目'
    }
  )
}

export function deleteProjectBinding(bindingId, projectId) {
  return createResourceDraft('RULE_PROJECT_BINDING', null, 'DELETE', {
    resourceId: bindingId,
    projectId,
    changeSummary: '将全局规则移出项目'
  })
}

export function saveContent(data) {
  return request({ ...metadataResponse, url: '/rule/definition/save', method: 'post', data })
}

export function saveTemporaryDraft(definitionId, data) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/temporary-draft`, method: 'post', data })
}

export function refreshFields(definitionId, modelJson) {
  return request({
    url: `/rule/definition/refreshFields/${definitionId}`,
    method: 'post',
    data: modelJson,
    headers: { 'Content-Type': 'text/plain;charset=UTF-8' }
  })
}

export function getDetail(id) {
  return request({ ...metadataResponse, url: `/rule/definition/detail/${id}`, method: 'get' })
}

export function inputFields(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/inputFields/${definitionId}`, method: 'get' })
}

export function outputFields(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/outputFields/${definitionId}`, method: 'get' })
}

export function publish(id) {
  return createResourceDraft('RULE', null, 'ENABLE', {
    resourceId: id,
    changeSummary: '启用规则'
  })
}

export function unpublish(id) {
  return createResourceDraft('RULE', null, 'DISABLE', {
    resourceId: id,
    changeSummary: '下线规则'
  })
}

export function copyRule(id) {
  return request({ url: `/rule/definition/copy/${id}`, method: 'post' })
}

/** 按定义 ID 编译并更新已保存工作区。检查未保存的设计器内容请调用 compileDesignerModel。 */
export function compileRule(id) {
  return request({ acceptExecutionFailure: true, url: `/rule/definition/compile/${id}`, method: 'post' })
}

export function validateCallCycle(definitionId, modelJson) {
  return request({ url: `/rule/definition/validateCallCycle/${definitionId}`, method: 'post', data: modelJson })
}

export function publishRule(id, data) {
  return createResourceDraft('RULE', null, 'ENABLE', {
    resourceId: id,
    changeSummary: data && data.changeLog ? data.changeLog : '启用规则'
  })
}

export function unpublishRule(id) {
  return unpublish(id)
}

export function ensureDraftRevision(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/draft`, method: 'post' })
}

export function createDraftRevision(definitionId, baseRevisionId) {
  return request({
    ...metadataResponse,
    url: `/rule/definition/${definitionId}/revisions/draft`,
    method: 'post',
    data: baseRevisionId ? { baseRevisionId } : {}
  })
}

export function getRuleRevisionRepairPreview(definitionId) {
  return request({
    ...metadataResponse,
    url: `/rule/definition/${definitionId}/revisions/repair-preview`,
    method: 'get'
  })
}

export function repairRuleRevision(definitionId, data) {
  return request({
    ...metadataResponse,
    url: `/rule/definition/${definitionId}/revisions/repair`,
    method: 'post',
    data
  })
}

export function listRuleRevisions(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions`, method: 'get' })
}

export function getRuleRevision(definitionId, revisionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/${revisionId}`, method: 'get' })
}

export function getCurrentDraftRevision(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/current-draft`, method: 'get' })
}

export function preflightRuleRevision(definitionId, revisionId) {
  return request({ ...publicationRequest, url: `/rule/definition/${definitionId}/revisions/${revisionId}/preflight`, method: 'post' })
}

export function submitRuleRevision(definitionId, revisionId, data) {
  return lifecycleAction(definitionId, revisionId, 'submit', data)
}

export function rejectRuleRevision(definitionId, revisionId, data) {
  return lifecycleAction(definitionId, revisionId, 'reject', data)
}

export function approveRuleRevision(definitionId, revisionId, data) {
  return lifecycleAction(definitionId, revisionId, 'approve', data)
}

export function publishRuleRevision(definitionId, revisionId, data) {
  return lifecycleAction(definitionId, revisionId, 'publish', data)
}

export function offlineRuleRevision(definitionId, _revisionId, data) {
  return createResourceDraft('RULE', null, 'DISABLE', {
    resourceId: definitionId,
    changeSummary: data && data.comment ? data.comment : '下线规则'
  })
}

export function getRuleLifecycleTimeline(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/timeline`, method: 'get' })
}

function lifecycleAction(definitionId, revisionId, action, data) {
  return request({
    ...(['submit', 'approve', 'publish'].includes(action) ? publicationRequest : metadataResponse),
    url: `/rule/definition/${definitionId}/revisions/${revisionId}/${action}`,
    method: 'post',
    data
  })
}

export function listVersions(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/versions/${definitionId}`, method: 'get' })
}

export function getVersion(definitionId, version) {
  return request({ ...metadataResponse, url: `/rule/definition/version/${definitionId}/${version}`, method: 'get' })
}

/** 按快照主键取版本。设计器打开时传 design=true，versionId 不传展示用的版本号。 */
export function getVersionById(definitionId, versionId, design = false) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/versions/${versionId}`, method: 'get', ...(design ? { params: { design: true } } : {}) })
}

export function createDraftFromSource(definitionId, data) {
  return request({
    ...metadataResponse,
    url: `/rule/definition/${definitionId}/revisions/draft/from-source`,
    method: 'post',
    data,
  })
}

export function compareVersions(definitionId, leftVersion, rightVersion) {
  return request({ ...metadataResponse, url: `/rule/definition/versionCompare/${definitionId}`, method: 'get', params: { leftVersion, rightVersion } })
}

export function rollbackVersion(definitionId, version) {
  return request({ url: `/rule/definition/rollback/${definitionId}/${version}`, method: 'post' })
}

export function scanReferenceIntegrity(definitionId) {
  return request({ url: `/rule/definition/reference-integrity/scan/${definitionId}`, method: 'get' })
}

export function scanAllReferenceIntegrity() {
  return request({ url: '/rule/definition/reference-integrity/scan-all', method: 'get' })
}

export function migrateReferences(data) {
  return request({ url: '/rule/definition/reference-integrity/migrate', method: 'post', data })
}

export const DEFAULT_RULE_REQUEST_TIMEOUT_MS = 180000

/**
 * 控制台试算。executionSource 指定 REVISION 或 VERSION 时不可混入当前画布，
 * PREVIEW 需要同时给出画布文本和可验证的编辑来源。
 *
 * @param {object|string} data 含 definitionId、params 等字段的请求体，精确数值场景可传完整 JSON 文本
 * @param {number} [timeoutMs] HTTP 等待毫秒数，默认 180000
 * @returns {Promise<object>} 响应可能包含失败轨迹，按执行状态判断并核对 executionIdentity
 */
export function executeRule(data, timeoutMs = DEFAULT_RULE_REQUEST_TIMEOUT_MS) {
  return request({ acceptExecutionFailure: true, url: '/rule/definition/execute', method: 'post', data, timeout: timeoutMs,
    ...(typeof data === 'string' ? { headers: { 'Content-Type': 'application/json' } } : {}) })
}

export function getRuleTestSchema(data) {
  return request({ url: '/rule/test-schema', method: 'post', data })
}

/** 技术人员直接保存脚本（脚本模式），跳过可视化编译器 */
export function saveScript(definitionId, script) {
  return request({ url: `/rule/definition/script/${definitionId}`, method: 'post', data: { script } })
}

/** 更新编辑模式（visual/script） */
export function updateScriptMode(definitionId, scriptMode) {
  return request({ url: `/rule/definition/scriptMode/${definitionId}`, method: 'post', data: { scriptMode } })
}

/** 脚本模式下验证脚本语法（不覆盖可视化模型） */
export function validateScript(definitionId, script) {
  return request({ url: `/rule/definition/validateScript/${definitionId}`, method: 'post', data: { script } })
}

/** 获取规则详情（含输入输出字段） */
export function getDefinitionDetail(id) {
  return request({ ...metadataResponse, url: `/rule/definition/detail/${id}`, method: 'get' })
}

export function getRuleRevisionFieldView(definitionId, revisionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/revisions/${revisionId}/fields`, method: 'get' })
}

/** 获取规则输入字段列表 */
export function listInputFields(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/inputFields/${definitionId}`, method: 'get' })
}

/** 获取规则输出字段列表 */
export function listOutputFields(definitionId) {
  return request({ ...metadataResponse, url: `/rule/definition/outputFields/${definitionId}`, method: 'get' })
}

/** 更新规则输入字段 */
export function updateInputField(fieldId, data) {
  return request({ url: `/rule/definition/inputField/${fieldId}`, method: 'put', data })
}

/** 更新规则输出字段 */
export function updateOutputField(fieldId, data) {
  return request({ url: `/rule/definition/outputField/${fieldId}`, method: 'put', data })
}

export function listApiScenarios(definitionId) {
  return request({ url: `/rule/definition/${definitionId}/api-scenarios`, method: 'get' })
}

export function createApiScenario(definitionId, data) {
  return request({ url: `/rule/definition/${definitionId}/api-scenarios`, method: 'post', data })
}

export function updateApiScenario(definitionId, scenarioId, data) {
  return request({ url: `/rule/definition/${definitionId}/api-scenarios/${scenarioId}`, method: 'put', data })
}

export function deleteApiScenario(definitionId, scenarioId) {
  return request({ url: `/rule/definition/${definitionId}/api-scenarios/${scenarioId}`, method: 'delete' })
}

export function copyApiScenario(definitionId, scenarioId, scenarioName) {
  return request({
    url: `/rule/definition/${definitionId}/api-scenarios/${scenarioId}/copy`,
    method: 'post',
    data: { scenarioName }
  })
}

export function sortApiScenarios(definitionId, scenarioIds) {
  return request({
    url: `/rule/definition/${definitionId}/api-scenarios/sort`,
    method: 'put',
    data: { scenarioIds }
  })
}

export function executeApiScenario(definitionId, data, timeout = DEFAULT_RULE_REQUEST_TIMEOUT_MS) {
  return request({
    acceptExecutionFailure: true,
    url: `/rule/definition/${definitionId}/api-scenarios/execute`,
    method: 'post',
    data,
    timeout
  })
}

/** 测试专用精确JSON执行与预期校验；requestJson/expectationJson始终以字符串传递。 */
export function executeApiScenarioValidated(definitionId, data, timeout = DEFAULT_RULE_REQUEST_TIMEOUT_MS) {
  return request({
    url: `/rule/definition/${definitionId}/api-scenarios/execute-validated`,
    method: 'post',
    data,
    timeout
  })
}

export function listRuleRegressionReports(definitionId, params) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/api-scenarios/reports`, method: 'get', params })
}

export function getRuleRegressionReport(definitionId, reportId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/api-scenarios/reports/${reportId}`, method: 'get' })
}

export function checkRuleRegressionReports(definitionId, revisionId) {
  return request({ ...metadataResponse, url: `/rule/definition/${definitionId}/api-scenarios/reports/check`, method: 'post', data: { revisionId } })
}
