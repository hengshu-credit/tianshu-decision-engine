import { parseDesignerModelJson } from './designerModelJson'
import { parseMetadataResponse } from './metadataResponse'
import { normalizeGraph } from './previewGraph'
import { resolveTraceReferences } from './traceReference'

export function readTraceData(value) {
  return resolveTraceReferences(parseMetadataResponse(value))
}

// 只解析执行帧或本次试跑中已有的模型，禁止回查当前规则来补历史快照。
export function readTraceModel(value, modelType) {
  if (!value) return null
  try {
    const model = typeof value === 'string' ? parseDesignerModelJson(value) : value
    if (!model || typeof model !== 'object' || Array.isArray(model)) return null
    return ['TREE', 'FLOW'].includes(modelType) ? normalizeGraph(model) : model
  } catch {
    return null
  }
}
