export function versionFields(source) {
  if (!source?.versionMode) return {}
  return { versionMode: source.versionMode, versionId: source.versionMode === 'FIXED' ? source.versionId : null,
    version: source.version, versionOwnerId: source.versionOwnerId,
    ...(source.displayVersion != null ? { displayVersion: source.displayVersion } : {}),
    ...(source.versionMode === 'FIXED' && source.versionSource ? { versionSource: source.versionSource } : {}) }
}

export function compactVersion(source) {
  if (!source?.versionMode) return ''
  const display = source.displayVersion ?? source.version
  const record = source.versionSource !== 'BUSINESS_VERSION' && source.version != null && String(display) !== String(source.version) ? `·记录${source.version}` : ''
  const number = display != null ? `v${display}${record}` : ''
  return source.versionMode === 'FIXED' ? `${source.versionSource === 'FUNCTION_HISTORY' ? '旧' : ''}${number}` : `最新${number ? '·' + number : ''}`
}

/** 读取目录所属资源的业务号。引用自身的历史绑定优先于当前目录。 */
export function pickerVersionNumber(item) {
  if (!item) return null
  if (item.versionMode === 'FIXED') return item.displayVersion ?? item.version
  return item.resource?.displayVersion ?? item.function?.displayVersion ?? item.varObj?.displayVersion
    ?? item._ref?.displayVersion ?? item._ref?.objectVersion ?? item._ref?.modelVersion
    ?? item.displayVersion ?? item.resource?.businessVersion ?? item.function?.businessVersion
    ?? item.version ?? item.resource?.version ?? item.function?.version ?? item.varObj?.version
}

export function versionDisplayLabel(version) {
  const number = version.displayVersion ?? version.businessVersion ?? version.versionNo ?? version.version
  const record = version.revisionNo ?? version.version
  return `v${number}${record != null && String(record) !== String(number) ? ` · 记录 ${record}` : ''}`
}

// 兼容仍混有原生历史、旧函数记录和精确快照的目录，不能仅凭同号 ID 猜测版本来源。
export function businessVersionChoices(rows, ownerId) {
  const heads = new Map()
  for (const row of Array.isArray(rows) ? rows : []) {
    if (row?.versionSource !== 'BUSINESS_VERSION' || !/^[1-9]\d*$/.test(String(row.versionId))
      || !/^[1-9]\d*$/.test(String(row.displayVersion)) || row.deleted
      || row.versionOwnerId != null && String(row.versionOwnerId) !== String(ownerId)) continue
    const key = String(row.displayVersion)
    if (!heads.has(key) || Number(row.version) > Number(heads.get(key).version)) heads.set(key, row)
  }
  return [...heads.values()].sort((a, b) => Number(b.displayVersion) - Number(a.displayVersion))
}

export function fieldVersionOptionLabel(entry) {
  if (entry?.versionSource !== 'BUSINESS_VERSION') return '沿用原配置'
  return entry.displayVersion == null ? '指定业务版本' : `v${entry.displayVersion}`
}

export function pickerVersionLabel(item, fallbackVersion) {
  if (item?.pickerVersionLabel) return item.pickerVersionLabel
  if (item?.versionMode === 'FIXED') return fieldVersionOptionLabel(item)
  const version = pickerVersionNumber(item) ?? fallbackVersion
  const frozen = item?.catalogMode === 'FROZEN' || item?.function?.catalogMode === 'FROZEN'
  if (version != null) return frozen ? `v${version}` : `最新 · v${version}`
  return !frozen && (item?.versionMode === 'LATEST' || resourceVersionIdentity(item)) ? '最新' : '—'
}

export function resourceVersionIdentity(item) {
  if (!item || item._operation || item.catalogMode === 'FROZEN' || item.function?.catalogMode === 'FROZEN') return null
  const type = item._function ? 'FUNCTION' : item._refType || item.refType || item._ref?.refType
  const refId = item._function ? item.function?.id ?? item.function?.functionId : item._varId ?? item.refId ?? item.id
  const module = { VARIABLE: 'variable', CONSTANT: 'variable', DATA_OBJECT: 'dataobject', DATA_OBJECT_ROOT: 'dataobject', MODEL: 'model', MODEL_OUTPUT: 'model', FUNCTION: 'function', EXTERNAL_API: 'datasource' }[type]
  const ownerId = item.versionOwnerId ?? (type === 'DATA_OBJECT' ? item._ref?.objectId ?? item.objectId ?? item.varObj?.objectId
    : type === 'MODEL_OUTPUT' ? item._ref?.modelId ?? item.modelId ?? item.varObj?.modelId : refId)
  if (!module || !refId || !ownerId) return null
  return { module, refType: type, refId: String(refId), ownerId: String(ownerId) }
}
