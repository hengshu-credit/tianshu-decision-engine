import request from './request'
import { createResourceDraft } from './governance'
import { metadataResponse } from '@/utils/metadataResponse'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'

export function listDatasources(params) {
  return request({ ...metadataResponse, url: '/rule/datasource/list', method: 'get', params })
}

export function getDatasource(id) {
  return request({ ...metadataResponse, url: `/rule/datasource/${id}`, method: 'get' })
}

export function getDatasourceAuthPreview(id, params) {
  return request.get(`/rule/datasource/${id}/auth-preview`, { ...metadataResponse, params, inlineError: true })
}

export function createDatasource(data) {
  return createResourceDraft('EXTERNAL_DATASOURCE', data, 'CREATE', {
    changeSummary: '新建外数数据源'
  })
}

export function updateDatasource(data) {
  return createResourceDraft('EXTERNAL_DATASOURCE', data, 'UPDATE', {
    changeSummary: '修改外数数据源'
  })
}

export function deleteDatasource(id) {
  return createResourceDraft('EXTERNAL_DATASOURCE', null, 'DELETE', {
    resourceId: id,
    changeSummary: '删除外数数据源'
  })
}

export function listApiConfigs(params) {
  return request({ ...metadataResponse, url: '/rule/datasource/api-config/list', method: 'get', params })
}

export function listAvailableApiConfigs(projectId) {
  return request({ ...metadataResponse, url: '/rule/datasource/api-config/available', method: 'get', params: { projectId } })
}

export function getApiConfig(id) {
  return request({ ...metadataResponse, url: `/rule/datasource/api-config/${id}`, method: 'get' })
}

export async function createApiConfig(data) {
  const projectId = await apiProjectId(data)
  return createResourceDraft('EXTERNAL_API', data, 'CREATE', {
    projectId,
    changeSummary: '新建外数 API'
  })
}

export async function updateApiConfig(data) {
  const projectId = await apiProjectId(data)
  return createResourceDraft('EXTERNAL_API', data, 'UPDATE', {
    projectId,
    changeSummary: '修改外数 API'
  })
}

export function deleteApiConfig(id) {
  return createResourceDraft('EXTERNAL_API', null, 'DELETE', {
    resourceId: id,
    changeSummary: '删除外数 API'
  })
}

async function apiProjectId(data) {
  if (!data || !data.datasourceId) return null
  const response = await getDatasource(data.datasourceId)
  return response.data ? response.data.projectId : null
}

export function invokeApiConfig(id, data) {
  return request({ url: `/rule/datasource/api-config/${id}/invoke`, method: 'post', data, timeout: 0, acceptExecutionFailure: true })
}

function testPayload(data, exactResponse = false) {
  return {
    method: 'post', headers: { 'Content-Type': 'application/json' }, data: stringifyExactJson(data),
    ...(exactResponse && { transformResponse: [text => typeof text === 'string' && text ? parseExactJson(text) : text] }),
  }
}

export function invokeApiConfigPreview(id, data) {
  return request({ url: `/rule/datasource/api-config/${id}/invoke-preview`, ...testPayload(data, true), timeout: 0, acceptExecutionFailure: true })
}

export function createApiConfigTrial(data) {
  return request({ url: '/rule/datasource/api-config/trials', ...testPayload(data) })
}

export function listApiConfigTrials() {
  return request({ url: '/rule/datasource/api-config/trials', method: 'get' })
}

export function getApiConfigTrial(trialId) {
  return request({ url: `/rule/datasource/api-config/trials/${trialId}`, method: 'get' })
}

export function resumeApiConfigTrial(trialId) {
  return request({ url: `/rule/datasource/api-config/trials/${trialId}/resume`, method: 'post', data: {} })
}

export function cancelApiConfigTrial(trialId) {
  return request({ url: `/rule/datasource/api-config/trials/${trialId}/cancel`, method: 'post', data: {} })
}

export function previewApiConfigRequest(id, data, exactResponse = false) {
  return request({ url: `/rule/datasource/api-config/${id}/request-preview`, ...testPayload(data, exactResponse) })
}

export function testDatasourceAuth(id, data) {
  return request({ url: `/rule/datasource/${id}/auth-test`, method: 'post', data })
}
