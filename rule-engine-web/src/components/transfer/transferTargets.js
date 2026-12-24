import { getResourceVersions } from '@/api/resourceVersions'
import { hasPermission } from '@/security/permissionState'

export function canManageProduction(projectId) {
  return hasPermission({ allOf: ['transfer:import', 'transfer:overwrite', 'approval:submit', 'approval:approve'], projectId })
}

export function canMapTarget(row) {
  return row.builtin !== '是' && !['PROJECT', 'RULE_VERSION', 'LIST_RECORD_BATCH'].includes(row.resourceType)
    && !(row.destinationProjectId == null && row.destinationCode && row.targetId == null)
}

export function reviewActions(row, target) {
  if (row.builtin === '是') return [['REUSE', '复用内置资源']]
  if (row.resourceType === 'PROJECT') return row.targetId != null ? [['REUSE', '绑定已有项目']] : [['CREATE', '新建项目']]
  const actions = []
  const conflict = ['RULE_CODE_CONFLICT', 'TYPE_CONFLICT'].includes(row.conflictType) && !target.manual
  if (!row.pythonDraftOnly && !conflict) actions.push(['NEW_VERSION', '自动比对'])
  if (!conflict && target.id && canMapTarget(row) && (!row.draftOnlyTarget || target.manual)) actions.push(['REUSE', '仅复用一致版'])
  actions.push(['CREATE', '另行新增'])
  return actions
}

export function reviewTarget(row, candidate) {
  const head = row.targetSnapshotId == null ? null : {
    version: row.baselineVersion,
    snapshot: String(row.targetSnapshotId),
    digest: row.targetDigest,
  }
  return {
    id: candidate ? String(candidate.id) : row.targetId == null ? null : String(row.targetId),
    code: candidate ? candidate.code : row.targetCode || row.resourceCode,
    name: candidate ? candidate.name : row.targetName || row.resourceName,
    manual: !!candidate,
    current: candidate ? null : head,
    versions: [],
    loading: false,
    error: '',
  }
}

// 同一业务版本可能有多次修订，只用版本目录中的当前修订关联治理摘要。
export async function publishedVersions(type, target) {
  const { data } = await getResourceVersions(type, target.id)
  const digests = new Map((data.history || []).map(item => [String(item.id), item.snapshotDigest]))
  const versions = (data.versions || [])
    .filter(item => !item.deleted && ['ACTIVE', 'PUBLISHED', 'ENABLED', '1'].includes(String(item.status)))
    .map(item => ({
      version: item.version, revision: item.revision, snapshot: String(item.versionId),
      digest: digests.get(String(item.versionId)), latest: String(data.latestVersionId) === String(item.versionId),
    }))
  const current = versions.find(item => item.latest)
  if (!current?.digest) throw new Error('目标缺少已发布的生产版本或快照摘要，请重新选择')
  if (target.current && (target.current.snapshot !== current.snapshot || target.current.digest !== current.digest))
    throw new Error('当前生产版本已变化，请重新预检')
  target.current = current
  target.versions = versions
}

export function applyBaseline(choice, target, selected) {
  const version = selected || target.current
  choice.targetVersion = selected?.version ?? null
  choice.expectedTargetSnapshot = version?.snapshot ?? null
  choice.expectedTargetDigest = version?.digest ?? null
}

export function applyTarget(row, choice, target, action) {
  const create = action === 'CREATE'
  choice.action = action
  choice.targetId = create ? null : target.id
  choice.targetCode = create ? row.createCode || row.resourceCode : target.code
  choice.targetName = create ? row.createName || row.resourceName : target.name
  choice.latest = action !== 'REUSE' && !choice.targetId
  const baseline = create ? {} : target
  applyBaseline(choice, baseline, action === 'REUSE' ? baseline.current : null)
}

export function initialChoice(row, target) {
  const choice = {
    member: row.member, key: row.key,
    resourceBindings: {}, fieldBindings: {}, versionBindings: {},
    delivery: row.resourceType === 'PROJECT' ? 'PUBLISH' : row.pythonDraftOnly ? 'DRAFT' : row.defaultDelivery || 'DRAFT',
  }
  for (const edge of row.associations || []) {
    const id = row.bindings?.resourceBindings?.[edge.targetKey] ?? edge.selectedTargetId
      ?? (edge.sameCodeCandidateCount === 1 && edge.suggestedTargetId)
    if (id) choice.resourceBindings[edge.targetKey] = String(id)
    const field = row.bindings?.fieldBindings?.[edge.referenceKey] ?? edge.selectedFieldId
    if (field) choice.fieldBindings[edge.referenceKey] = String(field)
  }
  for (const ref of row.versionAssociations || []) {
    const value = row.bindings?.versionBindings?.[ref.referenceKey] ?? ref.binding
    if (value && !ref.includedLatest && !ref.includedModel) choice.versionBindings[ref.referenceKey] = { ...value }
  }
  applyTarget(row, choice, target, reviewActions(row, target)[0][0])
  return choice
}
