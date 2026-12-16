import request from './request'
import { executeTransferTask } from './transferTask'
import { metadataResponse } from '@/utils/metadataResponse'

// 含模型原件的迁移请求还需要等待安全扫描、审批及事务提交。
const transferFileTimeoutMs = 30 * 60 * 1000

export function exportPythonDefinition(id) {
  return request({ ...metadataResponse, url: '/rule/transfer/python/' + encodeURIComponent(id), method: 'get', inlineError: true })
}

export function checkPythonDefinition(definition, projectId) {
  return request({ ...metadataResponse, url: '/rule/transfer/python/check', method: 'post',
    params: { projectId: projectId || undefined }, data: definition, inlineError: true })
}

export function listTransferResources(params) {
  return request({ ...metadataResponse, url: '/rule/transfer/resources', method: 'get', params })
}

export function exportResourceTransfer(roots, options = null, activity = null) {
  if (activity) return executeTransferTask({ operation: 'EXPORT', selection: { roots, ...options } }, null, activity)
  return request({
    url: options ? '/rule/transfer/export/options' : '/rule/transfer/export',
    method: 'post',
    data: options ? { roots, ...options } : roots,
    timeout: transferFileTimeoutMs,
    responseType: 'blob'
  })
}

export function listTransferResourceFields(resourceType, resourceId) {
  return request({
    ...metadataResponse,
    url: '/rule/transfer/resource-fields',
    method: 'get',
    params: { resourceType, resourceId },
  })
}

export function listTransferVersionCandidates(refType, resourceId) {
  return request({ ...metadataResponse, url: '/rule/transfer/version-candidates', method: 'get', params: { refType, resourceId } })
}

export function transferProjectSet(file, digest = null, activity = null, serverEnd = 98, updateFunctions = false, setTargets = {}, setOverwriteSelections, skipTestCases = false) {
  const options = { updateFunctions, setTargets }
  if (skipTestCases) options.skipTestCases = true
  if (digest && setOverwriteSelections !== undefined) options.setOverwriteSelections = setOverwriteSelections
  if (activity) return executeTransferTask({ operation: digest ? 'SET_PLAN_SUBMIT' : 'SET_PREVIEW', digest, options }, file, activity, serverEnd)
  const data = new FormData()
  data.append('file', file)
  if (skipTestCases) data.append('skipTestCases', 'true')
  data.append('updateFunctions', String(updateFunctions))
  data.append('setTargets', JSON.stringify(setTargets))
  if (options.setOverwriteSelections) data.append('setOverwriteSelections', JSON.stringify(options.setOverwriteSelections))
  if (digest) data.append('digest', digest)
  return request({ ...metadataResponse, url: '/rule/transfer/project-set/' + (digest ? 'plans/submit' : 'preview'), method: 'post', data, timeout: transferFileTimeoutMs })
}

export function previewResourceTransfer(file, options = null, activity = null) {
  if (activity) return executeTransferTask({ operation: 'PREVIEW', options }, file, activity)
  const form = new FormData()
  form.append('file', file)
  if (options) form.append('options', JSON.stringify(options))
  return request({
    ...metadataResponse,
    url: options ? '/rule/transfer/preview/options' : '/rule/transfer/preview',
    timeout: transferFileTimeoutMs,
    method: 'post',
    data: form,
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}

export function importResourceTransfer(file, options, activity = null, verifyAfterImport = false) {
  if (activity) return executeTransferTask({ operation: 'PLAN_SUBMIT', options },
    file, activity, verifyAfterImport ? 75 : 98)
  const form = new FormData()
  form.append('file', file)
  form.append('options', JSON.stringify(options || {}))
  return request({
    ...metadataResponse,
    url: '/rule/transfer/plans/submit',
    timeout: transferFileTimeoutMs,
    method: 'post',
    data: form,
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}

export function listTransferPlans(params) {
  return request({ ...metadataResponse, url: '/rule/transfer/plans', method: 'get', params })
}

export function listTransferLogs(params) {
  return request({ ...metadataResponse, url: '/rule/transfer/logs', method: 'get', params })
}

export function getTransferLog(id) {
  return request({ ...metadataResponse, url: `/rule/transfer/logs/${id}`, method: 'get' })
}

export function getTransferLogLineage(id) {
  return request({ ...metadataResponse, url: `/rule/transfer/logs/${id}/lineage`, method: 'get' })
}
