import { metadataResponse } from '@/utils/metadataResponse'
import request from './request'

export function listRuntimeLogs(params) {
  return request({ ...metadataResponse, url: '/rule/runtime-log/list', method: 'get', params })
}

export function getExternalApiStats(params) {
  return request({ url: '/rule/runtime-log/external-api-stats', method: 'get', params })
}

export function getExecutionMetrics() {
  return request({ url: '/rule/ops/execution-metrics', method: 'get' })
}

export function retryRuleWarmup() {
  return request({ url: '/rule/ops/rule-warmup/retry', method: 'post' })
}

export function retryModelWarmup() {
  return request({ url: '/rule/ops/model-warmup/retry', method: 'post', timeout: 180000 })
}

export function getRuntimeCallPayload(id, projectId) {
  return request({
    url: `/rule/runtime-log/${id}/payload`,
    method: 'get',
    params: projectId == null ? undefined : { projectId },
  })
}

export function getRuntimeCallPayloadByCallId(callId) {
  return request({ url: '/rule/runtime-log/payload/by-call-id', method: 'get', params: { callId } })
}

export function getRuntimeCallPayloadsByRootTraceId(rootTraceId) {
  return request({ url: '/rule/runtime-log/payload/by-root-trace-id', method: 'get', params: { rootTraceId } })
}

export function getRuntimeExternalCallPayload(callId) {
  return request({ url: `/rule/runtime/external-calls/${encodeURIComponent(callId)}`, method: 'get' })
}

export function getRuleSetStats(params) {
  return request({ ...metadataResponse, url: '/rule/log/rule-set-stats', method: 'get', params })
}

export function getRuleSetTrace(params, signal) {
  return request({ ...metadataResponse, url: '/rule/log/rule-set-trace', method: 'get', params, signal })
}

export function replayExecutionLog(id) {
  return request({ url: `/rule/log/${id}/replay`, method: 'post' })
}

export function getExecutionLogDetail(id, createTime) {
  return request({ url: `/rule/log/${id}`, method: 'get', params: { createTime: createTime.replace(' ', 'T') } })
}
