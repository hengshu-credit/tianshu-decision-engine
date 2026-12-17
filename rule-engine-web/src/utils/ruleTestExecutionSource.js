/**
 * 从已保存的设计生成测试来源。仅可变草稿附带锁版本，避免误测另一会话的新内容。
 *
 * @param {object} revision 设计器正在查看的修订、发布快照或旧工作区
 * @returns {object|null} 请求中的 executionSource，无法确定来源时返回 null
 */
export function revisionTestSource(revision) {
  if (!revision) return null
  if (revision.state === 'LEGACY' || revision.sourceType === 'LEGACY_CONTENT') return { sourceType: 'WORKSPACE' }
  const sourceId = String((revision.state === 'VERSION' ? revision.sourceId || revision.id : revision.id) || '')
  if (!/^[1-9]\d*$/.test(sourceId)) return null
  if (revision.state === 'VERSION') return { sourceType: 'VERSION', sourceId }
  return {
    sourceType: 'REVISION', sourceId,
    ...(revision.state === 'DRAFT' ? { lockVersion: revision.lockVersion } : {}),
  }
}

/** 把来源、锁版本和预览基础来源一起序列化，供异步响应和页面选择做一致性比较。 */
export function executionSourceKey(source) {
  return JSON.stringify([source?.sourceType || '', source?.sourceId == null ? '' : String(source.sourceId), source?.lockVersion == null ? null : String(source.lockVersion),
    source?.baseSourceType || '', source?.baseSourceId == null ? '' : String(source.baseSourceId)])
}

/**
 * 为未保存画布构造 PREVIEW。请求还需另传 modelJson，供服务端按当前依赖重新编译。
 *
 * @param {object} revision 开始编辑时的来源
 * @param {string|number} definitionId 旧工作区以规则定义主键作为 baseSourceId
 * @returns {object|null} 可验证的预览来源，缺少必要 ID 时返回 null
 */
export function previewTestSource(revision, definitionId) {
  if (!revision) return null
  const base = revisionTestSource(revision)
  if (!base) return null
  const baseSourceId = base.sourceType === 'WORKSPACE' ? String(definitionId || '') : base.sourceId
  if (!/^[1-9]\d*$/.test(baseSourceId)) return null
  return { sourceType: 'PREVIEW', baseSourceType: base.sourceType, baseSourceId }
}

/**
 * 在展示引用目录或试算结果前核对响应归属。只比较请求显式指定的身份字段。
 *
 * @param {object} identity 服务端返回的 executionIdentity
 * @param {string|number} definitionId 发起请求的规则主键
 * @param {object} source 请求时选择的来源。旧调用未指定时跳过校验
 * @throws {Error} 返回来源、修订锁或预览基础来源与请求不一致
 */
export function requireExecutionIdentity(identity, definitionId, source) {
  if (!source) return
  if (!identity || String(identity.definitionId) !== String(definitionId)
    || identity.sourceType !== source.sourceType
    || (source.sourceId != null && String(identity.sourceId) !== String(source.sourceId))
    || (source.lockVersion != null && String(identity.lockVersion) !== String(source.lockVersion))
    || (source.baseSourceType != null && identity.baseSourceType !== source.baseSourceType)
    || (source.baseSourceId != null && String(identity.baseSourceId) !== String(source.baseSourceId))) {
    throw new Error('测试响应与本次选择的规则版本不一致，请重新加载后测试')
  }
}

export function executionSourceLabel(source, identity) {
  if (!source) return '当前设计内容预览'
  if (source.sourceType === 'LATEST') return '最新版（执行时选择当前生产版本）'
  if (source.sourceType === 'BUSINESS_VERSION') return `指定业务版本${identity?.versionNo != null ? ' v' + identity.versionNo : ''}（跟随该版本的覆盖发布）`
  if (source.sourceType === 'PREVIEW') return '当前画布预览（包含未保存修改，按当前依赖执行）'
  if (source.sourceType === 'WORKSPACE') return '旧版工作区测试（当前已保存内容）'
  const selectedLabel = typeof identity === 'string' ? identity : ''
  if (source.sourceType === 'VERSION') return `${selectedLabel || (identity?.versionNo != null ? `发布版本 v${identity.versionNo}` : '所选已发布版本快照')}（按冻结制品执行）`
  const revision = selectedLabel || (identity?.revisionNo != null ? `修订 ${identity.revisionNo}` : '所选修订')
  return source.lockVersion == null
    ? `${revision}（按冻结制品执行）`
    : `${selectedLabel ? '' : '草稿'}${revision}（按已保存配置和当前依赖执行）`
}
