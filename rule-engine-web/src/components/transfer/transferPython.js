const versionId = /^[a-f0-9]{64}$/

// 仅使用预检确认满足整份清单的已发布版本。旧报告只提供一个精确匹配。
export function pythonCandidates(definition) {
  if (!definition?.runtimeEnabled || definition.baseCompatible === false) return []
  const values = definition.candidates ?? (definition.active ? [{ id: definition.availableVersion,
    name: definition.name, projectId: definition.availableOwner, exact: true }] : [])
  return values.filter(item => versionId.test(item.id)
    && (item.projectId == null || String(item.projectId) === String(definition.projectId)))
}

export function pythonSelection(definition, previous) {
  const candidates = pythonCandidates(definition)
  let pending = previous?.pending
  if (pending && candidates.some(item => item.id === pending.id)) pending = null
  if (!pending && !definition.active && versionId.test(definition.availableVersion)) {
    pending = { id: definition.availableVersion, name: definition.name, projectId: definition.availableOwner }
  }
  // 空 ID 表示用户选择了新建，不能用推荐版本补位。已选版本失效也要保留供核对。
  const id = previous?.id ?? definition.availableVersion ?? candidates[0]?.id ?? ''
  return { id, name: previous?.name ?? definition.name, pending }
}

export function matchesPythonBuild(definition, result) {
  if (!versionId.test(result.id) || !versionId.test(result.envDigest) || !versionId.test(definition.baseProfileDigest)
    || result.baseProfileDigest !== definition.baseProfileDigest
    || String(result.projectId ?? '') !== String(definition.projectId ?? '')) return false
  if (result.envDigest === definition.envDigest) return true
  // 同一组包在不同部署的构建摘要可能不同，缺少完整锁定信息时仍要求原摘要。
  if (!definition.pythonVersion || result.pythonVersion !== definition.pythonVersion
    || !definition.profile || result.profile !== definition.profile
    || !definition.dependencies?.length || !Array.isArray(result.dependencies)
    || definition.dependencies.length !== result.dependencies.length) return false
  const installed = [...result.dependencies].sort()
  return [...definition.dependencies].sort().every((pin, index) => pin === installed[index])
}
