function validations(value) {
  try {
    const rows = typeof value === 'string' ? JSON.parse(value) : value
    return Array.isArray(rows) ? rows : []
  } catch { return [] }
}

export function validationIds(value) {
  return validations(value).map(item => item?.refId ?? item)
}

export function validationSelections(value) {
  return validations(value).filter(item => item?.refType === 'FIELD_VALIDATION')
}

export function packValidations(ids, choices) {
  return (ids || []).map(id => choices?.find(choice => String(choice.refId) === String(id)) || id)
}

/** 资源换绑或移除时清理旧选择。未指定的来源跟随最新版。 */
export function sourceSelections(rows, type, ids) {
  const selected = new Set((ids || []).map(String))
  return (Array.isArray(rows) ? rows : []).filter(row =>
    row?.refType === type && selected.has(String(row.refId)) && row.versionMode === 'FIXED')
}

export function withSourceVersions(rows, type, ids) {
  const sourceVersions = sourceSelections(rows, type, ids)
  return sourceVersions.length ? { sourceVersions } : {}
}
