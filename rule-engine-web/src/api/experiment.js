import request from './request'
import { metadataResponse } from '@/utils/metadataResponse'
import { createResourceDraft } from './governance'
import { parseExperimentResponse } from '@/utils/experimentResponse'

export function listExperiments(params) {
  return request({ ...metadataResponse, url: '/rule/experiment/list', method: 'get', params })
}

export function getExperiment(id) {
  return request({ ...metadataResponse, url: `/rule/experiment/${id}`, method: 'get' })
}

export function listExperimentLogs(params) {
  return request({ ...metadataResponse, url: '/rule/experiment/logs', method: 'get', params })
}

export function saveExperiment(data) {
  return createResourceDraft(
    'EXPERIMENT',
    data,
    data.id ? 'UPDATE' : 'CREATE',
    { changeSummary: data.id ? '修改分流实验' : '新建分流实验' }
  )
}

export function deleteExperiment(id) {
  return createResourceDraft('EXPERIMENT', null, 'DELETE', {
    resourceId: id,
    changeSummary: '删除分流实验'
  })
}

export function executeExperiment(experimentCode, data) {
  return request({ acceptExecutionFailure: true, url: `/rule/experiment/execute/${experimentCode}`, method: 'post', data, transformResponse: [parseExperimentResponse] })
}

export function listVersions(experimentId) {
  return request({ ...metadataResponse, url: `/rule/experiment/versions/${experimentId}`, method: 'get' })
}

export function getVersion(experimentId, version) {
  return request({ ...metadataResponse, url: `/rule/experiment/version/${experimentId}/${version}`, method: 'get' })
}

export function compareVersions(experimentId, leftVersion, rightVersion) {
  return request({ ...metadataResponse, url: `/rule/experiment/versionCompare/${experimentId}`, method: 'get', params: { leftVersion, rightVersion } })
}

export function rollbackVersion(experimentId, version, restoreMode = 'NEW') {
  return request({ url: `/rule/experiment/rollback/${experimentId}/${version}`, method: 'post', params: { restoreMode } })
}
