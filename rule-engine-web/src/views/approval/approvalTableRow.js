import { getProjectOption } from '@/api/project'
import { getDefinition } from '@/api/definition'
import { normalizeProjectId } from '@/utils/projectContext'
import { parseMetadataResponse } from '@/utils/metadataResponse'

const resourceFields = {
  PROJECT: ['projectCode', 'projectName'],
  RULE: ['ruleCode', 'ruleName'],
  RULE_PROJECT_BINDING: ['ruleCode', 'ruleName'],
  VARIABLE: ['varCode', 'varLabel'],
  DATA_OBJECT: ['objectCode', 'objectLabel'],
  FIELD_VALIDATION: ['validationCode', 'validationName'],
  MODEL: ['modelCode', 'modelName'],
  PYTHON_ENVIRONMENT: ['environmentVersionId', 'name'],
  FUNCTION: ['funcCode', 'funcName'],
  EXTERNAL_API: ['apiCode', 'apiName'],
  EXTERNAL_DATASOURCE: ['datasourceCode', 'datasourceName'],
  DATABASE: ['datasourceCode', 'datasourceName'],
  SFTP: ['datasourceCode', 'datasourceName'],
  LIST_LIBRARY: ['listCode', 'listName'],
  LIST_RECORD_BATCH: ['listCode', 'listName'],
  BILLING_POLICY: ['code', 'name'],
  BILLING_CONFIG: ['billingCode', 'billingName'],
  EXPERIMENT: ['experimentCode', 'experimentName'],
  TRANSFER_PLAN: ['planCode', 'planName'],
  SYSTEM_SETTING: ['group', 'settingName'],
}

function approvalProjectScope(row, snapshot, ownerId) {
  if (row.resourceType === 'SYSTEM_SETTING') return 'GLOBAL'
  if (row.resourceType === 'PROJECT' || row.resourceType === 'RULE_PROJECT_BINDING' || ownerId) return 'PROJECT'
  if (row.projectId === 0 || row.projectId === '0') return 'GLOBAL'
  if (snapshot.scope === 'GLOBAL' || snapshot.scope === 'PROJECT') return snapshot.scope
  if (snapshot.projectId === 0 || snapshot.projectId === '0') return 'GLOBAL'
  return null
}

export function approvalTableRow(row) {
  let snapshot = {}
  const json = row.submittedSnapshotJson || row.draftSnapshotJson
  if (json) {
    try { snapshot = parseMetadataResponse(json) || {} } catch { /* 历史快照不可读时保留审批记录。 */ }
  }
  const [code, name] = Object.hasOwn(resourceFields, row.resourceType) ? resourceFields[row.resourceType] : []
  const projectResource = row.resourceType === 'PROJECT'
  const ownerId = projectResource
    ? normalizeProjectId(row.resourceId) || normalizeProjectId(row.projectId)
    : normalizeProjectId(row.projectId ?? (snapshot.scope === 'GLOBAL' ? null : snapshot.projectId))
  const snapshotOwner = normalizeProjectId(projectResource ? snapshot.id : snapshot.projectId)
  const useProjectFields = (projectResource || ownerId != null) && (!snapshotOwner || !ownerId || snapshotOwner === ownerId)
  return {
    ...row,
    ownerId,
    projectScope: approvalProjectScope(row, snapshot, ownerId),
    boundRuleId: row.resourceType === 'RULE_PROJECT_BINDING' ? normalizeProjectId(snapshot.definitionId) : null,
    projectCode: useProjectFields ? snapshot.projectCode : null,
    projectName: useProjectFields ? snapshot.projectName : null,
    resourceCode: snapshot[code] || row.resourceCode,
    resourceName: snapshot[name] || row.resourceName,
  }
}

async function lookupById(ids, read) {
  const found = new Map()
  await Promise.all([...new Set(ids.filter(Boolean))].map(async id => {
    try {
      const { data } = await read(id, { inlineError: true })
      if (String(data?.id) === String(id)) found.set(id, data)
    } catch { /* 归档或不可见的资源没有可补充的标签。 */ }
  }))
  return found
}

export async function completeApprovalLabels(rows) {
  const [projects, rules] = await Promise.all([
    lookupById(rows.filter(row => !row.projectCode || !row.projectName).map(row => row.ownerId), getProjectOption),
    lookupById(rows.filter(row => !row.resourceCode || !row.resourceName).map(row => row.boundRuleId), getDefinition),
  ])
  return rows.map(row => {
    const project = projects.get(row.ownerId)
    const rule = rules.get(row.boundRuleId)
    const projectCode = row.projectCode || project?.projectCode
    const projectName = row.projectName || project?.projectName
    return { ...row, projectCode, projectName,
      resourceCode: row.resourceCode || (row.resourceType === 'PROJECT' ? projectCode : rule?.ruleCode),
      resourceName: row.resourceName || (row.resourceType === 'PROJECT' ? projectName : rule?.ruleName),
    }
  })
}
