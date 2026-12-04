import { getRuleReferenceCatalog } from '@/api/definition'
import { appendExternalApiRefs } from './apiContext'
import { parseDesignerModelJson } from './designerModelJson'
import { buildPickerOptions, buildReferenceCatalog, applyFrozenReferenceLabels } from './referenceCatalog'
import { requireExecutionIdentity } from './ruleTestExecutionSource'

export function historicalScriptBindings(modelJson) {
  try {
    const model = typeof modelJson === 'string' ? parseDesignerModelJson(modelJson) : modelJson
    return Array.isArray(model?.scriptVarRefs) ? model.scriptVarRefs : []
  } catch { return [] }
}

export async function loadHistoricalScriptCatalog(version) {
  if (!version?.id || !version.definitionId) return null
  const source = { sourceType: 'VERSION', sourceId: String(version.id) }
  const { data } = await getRuleReferenceCatalog(version.definitionId, source)
  requireExecutionIdentity(data?.executionIdentity, version.definitionId, source)
  if (data.status !== 'AVAILABLE' || data.referenceNamespace !== 'ARTIFACT_SOURCE') return null
  const catalog = buildReferenceCatalog(data.variables, data.objectTree, data.models)
  appendExternalApiRefs(catalog.refs, data.apis)
  applyFrozenReferenceLabels(catalog.refs, data.displayLabels)
  return { references: buildPickerOptions(catalog), functions: data.functions || [], versionReferences: data.versionReferences || [] }
}
