import { applyEdits, format } from 'jsonc-parser'
import { parseMetadataResponse } from './metadataResponse'

export function formatSnapshotJson(value) {
  if (typeof value !== 'string') return JSON.stringify(value ?? {}, null, 2)
  try {
    JSON.parse(value)
    // Reindent the source tokens so large IDs and decimal literals remain exact.
    return applyEdits(value, format(value, undefined, { tabSize: 2, insertSpaces: true, eol: '\n' }))
  } catch {
    return value
  }
}

// Legacy history APIs store the business configuration inside version-specific envelopes.
export function historicalSnapshot(type, version, modelType) {
  if (!version) return ''
  if (type === 'FUNCTION') return version.functionJson ?? ''
  if (type === 'RULE') {
    const rule = { modelType: version.modelType || modelType, modelJson: version.modelJson }
    if (version.openApiConfigJson) rule.openApiConfigJson = version.openApiConfigJson
    return rule
  }
  if (type === 'EXPERIMENT') {
    try {
      const experiment = parseMetadataResponse(version.experimentJson)
      const groups = parseMetadataResponse(version.groupsJson || '[]')
      if (!experiment || typeof experiment !== 'object' || Array.isArray(experiment) || !Array.isArray(groups)) return ''
      return { ...experiment, groups }
    } catch { return '' }
  }
  if (type === 'MODEL') {
    const { modelFormat, modelFileName, modelFileSize, modelDigest, modelConfig, inputSchemaJson,
      outputSchemaJson, validationReportJson, runtimeConstraintsJson, sampleStatus, status } = version
    return Object.fromEntries(Object.entries({ modelFormat, modelFileName, modelFileSize, modelDigest,
      modelConfig, inputSchemaJson, outputSchemaJson, validationReportJson, runtimeConstraintsJson, sampleStatus, status })
      .filter(([, value]) => value != null))
  }
  return version
}

/** 部分快照将显示元数据与稳定身份一同保存，版本目录缺失时仅使用快照自身的证据。 */
export function historicalBindingReferences(bindings = []) {
  return bindings.filter(binding => binding?.refType && binding.varId != null && binding.refCode
    && (binding.label || binding.varType || binding.valueType || binding.displayVersion != null || binding.version != null)).map(binding => ({
    _varId: binding.varId, _refType: binding.refType, varCode: binding.refCode,
    varLabelText: binding.label, varType: binding.varType || binding.valueType,
    displayVersion: binding.displayVersion ?? binding.version,
    versionMode: binding.versionMode,
  }))
}
