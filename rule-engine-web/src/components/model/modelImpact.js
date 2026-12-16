import { parseMetadataResponse } from '@/utils/metadataResponse'

const states = { DRAFT: '草稿', REVIEW: '评审中', APPROVED: '已批准', PUBLISHED: '已发布', OFFLINE: '已下线' }
const types = {
  RULE: '规则', MODEL: '模型', VARIABLE: '变量', DATA_OBJECT: '数据对象', DATA_FIELD: '数据字段',
  FUNCTION: '函数', LIST: '名单', API: '接口', DATASOURCE: '外数源', DB: '数据库', SFTP: 'SFTP', PROJECT: '项目',
}

export function modelImpactSummary(analysis, modelId, action) {
  const report = parseMetadataResponse(analysis?.reportJson)
  if (!analysis?.analysisToken || !Array.isArray(report?.revisionReferences) ||
      !Array.isArray(report.frozenArtifactReferences) || !Array.isArray(report.lineage?.nodes)) {
    throw new Error('模型引用分析结果不完整，请重新分析。')
  }
  const { lineage, revisionReferences, frozenArtifactReferences } = report
  const model = lineage.startNode
  if (report.resourceType !== 'MODEL' || String(report.resourceId) !== String(modelId) || report.action !== action ||
      model?.type !== 'MODEL' || String(model.refId) !== String(modelId)) {
    throw new Error('分析结果与当前模型或操作不一致，请重新分析。')
  }

  // 修订记录可能包含同一规则的多个版本。血缘图另含模型输出和间接关联，不能全部计作直接引用。
  const downstream = new Map(lineage.nodes.filter(node => node.id !== model.id).map(node => [node.id, node]))
  const rules = new Map()
  for (const revision of revisionReferences) {
    const id = String(revision.definitionId)
    if (!rules.has(id)) {
      const node = downstream.get('RULE:' + id)
      rules.set(id, { id, name: node?.label || node?.code || '规则 #' + id, revisions: [] })
      downstream.delete('RULE:' + id)
    }
    rules.get(id).revisions.push({
      id: revision.revisionId,
      number: revision.revisionNo,
      state: states[revision.state] || revision.state,
      count: revision.paths?.length,
    })
  }

  // 一个制品可能包含多个模型组件，按制品 ID 统计，按保存的模型版本分组展示。
  const artifacts = new Set()
  const versions = new Map()
  for (const { artifactId, sourceVersion } of frozenArtifactReferences) {
    const version = sourceVersion == null ? '版本未记录' : '模型 v' + sourceVersion
    artifacts.add(String(artifactId))
    if (!versions.has(version)) versions.set(version, new Set())
    versions.get(version).add('#' + artifactId)
  }
  return {
    modelName: model.label || model.code || '模型 #' + modelId,
    modelCode: model.code,
    rules: Array.from(rules.values()),
    revisionCount: revisionReferences.length,
    related: Array.from(downstream.values(), node => ({
      id: node.id, type: types[node.type] || node.type, name: node.label || node.code || '#' + node.refId,
    })),
    artifactCount: artifacts.size,
    versions: Array.from(versions, ([version, ids]) => ({ version, ids: Array.from(ids).join('、') })),
    report,
  }
}
