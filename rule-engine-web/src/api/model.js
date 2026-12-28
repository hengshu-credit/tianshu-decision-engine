import request from './request'
import { hasPermission } from '@/security/permissionState'
import { createResourceDraft, editableResource, getWorkspaceDraft } from './governance'
import { metadataResponse } from '@/utils/metadataResponse'

/** 健康检查 */
export function checkModelHealth() {
  return request({ url: '/rule/model/health', method: 'get' })
}

/** 查询 ONNX Runtime execution provider 能力 */
export function getRuntimeCapabilities() {
  return request({ url: '/rule/model/runtimeCapabilities', method: 'get' })
}

/** 检查模型编码是否冲突 */
export function checkModelCode(modelCode, scope, projectId, excludeId) {
  return request({
    url: '/rule/model/checkCode',
    method: 'get',
    params: { modelCode, scope, projectId, excludeId }
  })
}

/** 上传模型文件 */
export function uploadModel(formData, onUploadProgress, signal) {
  return request({
    ...metadataResponse,
    url: '/rule/model/upload',
    method: 'post',
    data: formData,
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 30 * 60 * 1000,
    signal,
    onUploadProgress
  })
}

/** 分页查询模型列表 */
export function listModels(params) {
  return request({ ...metadataResponse, url: '/rule/model/list', method: 'get', params })
}

/** 获取模型详情（含字段信息） */
export function getModel(id) {
  return request({ ...metadataResponse, url: `/rule/model/${id}`, method: 'get' })
}

/** 更新模型 */
export async function updateModel(data) {
  const response = await getEditableModel(data.id)
  return createResourceDraft(
    'MODEL',
    { ...(response.data || {}), ...data },
    'UPDATE',
    { changeSummary: '修改模型配置' }
  )
}

/** 删除模型 */
export function deleteModel(id, impactToken) {
  return createResourceDraft('MODEL', null, 'DELETE', {
    resourceId: id,
    changeSummary: impactToken ? '影响分析确认后删除模型' : '删除模型'
  })
}

/** 发布模型 */
export async function publishModel(id, changeLog, expectedDraft) {
  const current = await getWorkspaceDraft('MODEL', id)
  const draft = current.data
  // 详情页传 null 表示打开时没有草稿。禁止将另一窗口新建或改写的草稿直接送审。
  if (expectedDraft !== undefined && (expectedDraft || draft?.id)) {
    if (!expectedDraft?.id || !expectedDraft.snapshotDigest || draft?.status !== 'EDITING'
      || String(draft.id) !== String(expectedDraft.id) || String(draft.resourceId) !== String(id)
      || draft.action !== expectedDraft.action || draft.snapshotDigest !== expectedDraft.snapshotDigest) {
      throw new Error('模型工作区草稿已变化，请刷新并核对后重新发布')
    }
  }
  if (current.data?.id) {
    if (!['CREATE', 'UPDATE', 'RESTORE', 'ENABLE'].includes(current.data.action)) throw new Error('当前模型有删除或停用草稿，请先完成或取消该申请')
    return current
  }
  return createResourceDraft('MODEL', null, 'ENABLE', {
    resourceId: id,
    changeSummary: changeLog || '启用模型'
  })
}

/** 下线模型 */
export function unpublishModel(id, impactToken) {
  return createResourceDraft('MODEL', null, 'DISABLE', {
    resourceId: id,
    changeSummary: impactToken ? '影响分析确认后停用模型' : '停用模型'
  })
}

export function analyzeModelImpact(id, action) {
  return request({ url: `/rule/model/impact/${id}`, method: 'post', params: { action } })
}

export function replaceModel(id, formData, impactToken, onUploadProgress) {
  formData.set('impactToken', impactToken)
  return request({
    url: `/rule/model/replace/${id}`,
    method: 'post',
    data: formData,
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 30 * 60 * 1000,
    onUploadProgress
  })
}

/** 查询项目下所有模型（非分页） */
export function listAllModelsByProject(projectId) {
  if (!hasPermission('model:view')) return Promise.resolve({ data: [] })
  return request({ ...metadataResponse, url: `/rule/model/project/${projectId}/all`, method: 'get' })
}

/** 执行模型测试 */
export function executeModel(id, params, timeoutMs, version) {
  return request({ url: `/rule/model/execute/${id}`, method: 'post', data: params, timeout: timeoutMs,
    ...(typeof params === 'string' ? { headers: { 'Content-Type': 'application/json' } } : {}),
    ...(version == null ? {} : { params: { version } }) })
}

/** 一次读取选定模型版本的冻结字段、样例与执行归因。 */
export function getModelVersionTestContext(id, version) {
  return request({ url: `/rule/model/version/${id}/${version}/test-context`, method: 'get', timeout: 180000 })
}

export function getModelDraftTestContext(id, draftId) {
  return request({ url: `/rule/model/draft/${id}/${draftId}/test-context`, method: 'get', timeout: 180000 })
}

export function executeModelDraft(id, draftId, configurationDigest, paramsJson, timeout) {
  return request({
    url: `/rule/model/draft/${id}/${draftId}/execute`, method: 'post',
    params: { configurationDigest }, data: paramsJson, timeout,
    headers: { 'Content-Type': 'application/json' }
  })
}

export function saveModelDraftTestParams(id, draftId, expectedSnapshotDigest, testParams) {
  return request({
    ...metadataResponse,
    url: `/rule/model/draft/${id}/${draftId}/testParams`, method: 'post',
    data: { expectedSnapshotDigest, testParams }
  })
}

/** 保存模型测试参数（JSON） */
export async function saveTestParams(id, testParams, version) {
  if (version != null) {
    return request({ url: `/rule/model/version/${id}/${version}/testParams`, method: 'post', data: { testParams } })
  }
  const response = await getEditableModel(id)
  const model = { ...(response.data || {}) }
  let modelConfig = {}
  if (model.modelConfig) {
    try {
      modelConfig =
        typeof model.modelConfig === 'string'
          ? JSON.parse(model.modelConfig)
          : { ...model.modelConfig }
    } catch (error) {
      throw new Error('模型配置格式异常，无法安全保存测试参数')
    }
  }
  if (!modelConfig || typeof modelConfig !== 'object' || Array.isArray(modelConfig)) {
    throw new Error('模型配置格式异常，无法安全保存测试参数')
  }
  delete model.testParams
  model.modelConfig = JSON.stringify({
    ...modelConfig,
    testParams,
    testParamsSource: 'SAVED',
  })
  return createResourceDraft(
    'MODEL',
    model,
    'UPDATE',
    { changeSummary: '修改模型测试参数' }
  )
}

/** 获取模型测试参数（JSON） */
export function getTestParams(id) {
  return request({ url: `/rule/model/testParams/${id}`, method: 'get' })
}

/** 更新模型输入字段（关联变量映射） */
function updateDraftField(fields, id, changes, draftRow) {
  const index = id == null ? draftRow?.index : fields.findIndex(field => String(field.id) === String(id))
  const current = fields[index]
  if (!current || (id == null && (current.id != null || !draftRow?.fieldName || current.fieldName !== draftRow.fieldName))) {
    throw new Error('模型字段已变更，请刷新字段后重试')
  }
  return fields.map((field, i) => i === index ? { ...field, ...changes } : field)
}

export async function updateModelInputField(id, data, modelId, draftRow) {
  const response = await getEditableModel(modelId)
  const model = response.data || {}
  model.inputFields = updateDraftField(model.inputFields || [], id, data, draftRow)
  return createResourceDraft('MODEL', model, 'UPDATE', {
    changeSummary: '修改模型输入字段'
  })
}

/** 更新模型输出字段（关联变量映射） */
export async function updateModelOutputField(id, data, modelId, draftRow) {
  const response = await getEditableModel(modelId)
  const model = response.data || {}
  model.outputFields = updateDraftField(model.outputFields || [], id, data, draftRow)
  return createResourceDraft('MODEL', model, 'UPDATE', {
    changeSummary: '修改模型输出字段'
  })
}

/** 将项目级模型转为全局模型 */
export async function toGlobalModel(id, modelCode) {
  const response = await getEditableModel(id)
  return createResourceDraft(
    'MODEL',
    {
      ...(response.data || {}),
      modelCode,
      scope: 'GLOBAL',
      projectId: 0
    },
    'UPDATE',
    { changeSummary: '将模型转为全局资源' }
  )
}

export function listVersions(modelId) {
  return request({ ...metadataResponse, url: `/rule/model/versions/${modelId}`, method: 'get' })
}

export function getVersion(modelId, version) {
  return request({ ...metadataResponse, url: `/rule/model/version/${modelId}/${version}`, method: 'get' })
}

export function compareVersions(modelId, leftVersion, rightVersion) {
  return request({ ...metadataResponse, url: `/rule/model/versionCompare/${modelId}`, method: 'get', params: { leftVersion, rightVersion } })
}

export function rollbackVersion(modelId, version, restoreMode = 'NEW') {
  return request({ url: `/rule/model/rollback/${modelId}/${version}`, method: 'post', params: { restoreMode } })
}

async function getEditableModel(id) {
  const response = await getModel(id)
  return { ...response, data: await editableResource('MODEL', id, response.data) }
}
