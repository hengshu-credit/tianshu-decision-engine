import request from './request'
import { metadataResponse } from '@/utils/metadataResponse'
import { parseExactJson } from '@/utils/exactJson'

const environments = '/rule/python-environment'

export function listPythonEnvironments(projectId, includeCandidates = false) {
  return request.get(environments + '/list', { ...metadataResponse, params: { projectId: projectId || undefined, ...(includeCandidates && { includeCandidates: true }) } })
}

export function getPythonEnvironment(id, projectId) {
  return request.get(environments + '/' + encodeURIComponent(id), { ...metadataResponse, inlineError: true, params: { projectId: projectId || undefined } })
}

export function listPythonEnvironmentModels(sourceId, params) {
  return request.get(environments + '/' + encodeURIComponent(sourceId) + '/models', { ...metadataResponse, params, inlineError: true })
}

export function createEnvironmentMigrationDrafts(sourceId, data) {
  return request.post(environments + '/' + encodeURIComponent(sourceId) + '/migration-drafts', data,
    { ...metadataResponse, timeout: 1800000, inlineError: true })
}

export function buildPythonEnvironment(data) {
  return request.post(environments + '/build', data, metadataResponse)
}

export function changePythonDependency(id, data) {
  return request.post(environments + '/' + encodeURIComponent(id) + '/dependencies', data,
    { ...metadataResponse, inlineError: true })
}

export function getPythonDownloadSources(id, projectId) {
  return request.get(environments + '/' + encodeURIComponent(id) + '/sources',
    { ...metadataResponse, inlineError: true, params: { projectId: projectId || undefined } })
}

export function savePythonDownloadSources(id, projectId, data) {
  return request.post(environments + '/' + encodeURIComponent(id) + '/sources', data,
    { ...metadataResponse, inlineError: true, params: { projectId: projectId || undefined } })
}

export function getPythonPackageVersions(projectId, name, newerThan = '', sourceId) {
  return request.get(environments + '/package-versions', {
    ...metadataResponse, inlineError: true, params: { projectId: projectId || undefined, name, newerThan: newerThan || undefined, sourceId: sourceId || undefined },
  })
}

export function getPythonProfiles() {
  return request.get(environments + '/profiles', { ...metadataResponse, inlineError: true })
}

export function createPythonEnvironmentPublication(id, projectId, retire = false) {
  const action = retire ? 'retirement' : 'publication'
  return request.post(environments + '/' + encodeURIComponent(id) + '/' + action, undefined,
    { ...metadataResponse, params: { projectId: projectId || undefined } })
}

export function getPythonEnvironmentJob(id, projectId) {
  return request.get(environments + '/jobs/' + encodeURIComponent(id), { ...metadataResponse, params: { projectId: projectId || undefined } })
}

const revisionPath = (id, draftId, version) => draftId ? `/rule/model/draft/${id}/${draftId}` : `/rule/model/version/${id}/${version}`

export function readPythonModelFile(id, draftId, version, path) {
  return request.get(revisionPath(id, draftId, version) + '/python-file', { ...metadataResponse, params: { path } })
}

export function readPythonModelControls(id, draftId, version) {
  return request.get(revisionPath(id, draftId, version) + '/python-controls',
    { transformResponse: [body => typeof body === 'string' && body ? parseExactJson(body) : body], inlineError: true })
}

export function savePythonModelFiles(id, draftId, data) {
  return request.post(`/rule/model/draft/${id}/${draftId}/python-files`, data, { ...metadataResponse, timeout: 180000,
    ...(typeof data === 'string' ? { headers: { 'Content-Type': 'application/json' } } : {}) })
}

export function stagePythonModelFile(id, draftId, formData, onUploadProgress) {
  return request.post(`/rule/model/draft/${id}/${draftId}/python-uploads`, formData,
    { ...metadataResponse, timeout: 1800000, onUploadProgress })
}

export function downloadPythonModelFile(id, draftId, version, path) {
  return request.get(revisionPath(id, draftId, version) + '/python-file', { params: { path, download: true }, responseType: 'blob', timeout: 1800000 })
}

export function getPythonRuntimeStatus(id) {
  return request.get(`/rule/model/${id}/runtime-status`, { ...metadataResponse, inlineError: true })
}

export function beginPythonModelDraft(id, version, sourceVersionId) {
  return request.post(`/rule/model/${id}/python-draft`, sourceVersionId ? { sourceVersionId } : { version }, metadataResponse)
}

export function getPythonRollout(modelId, requestId) {
  return request.get(`/rule/model/rollout/${modelId}/${requestId}`, { ...metadataResponse, inlineError: true })
}

export function inspectPythonPackage(form, onUploadProgress, signal) {
  return request.post('/rule/model/python-inspect', form, { ...metadataResponse, timeout: 1800000, onUploadProgress, signal })
}

const snippets = '/rule/python-snippets'
export function listPythonSnippets(projectId) {
  return request.get(snippets, { ...metadataResponse, params: { projectId: projectId || undefined }, inlineError: true })
}

export function writePythonSnippet(id, data) {
  return id == null ? request.post(snippets, data, metadataResponse) : request.patch(snippets + '/' + encodeURIComponent(id), data, metadataResponse)
}

export function deletePythonSnippet(id, revision) {
  return request.delete(snippets + '/' + encodeURIComponent(id), { ...metadataResponse, params: { revision } })
}
