import { getCurrentUser, hasPermission, hasUnrestrictedPermissions } from './permissionState'
import { parseMetadataResponse } from '@/utils/metadataResponse'

export function canReadWallet(account) {
  if (!account || !hasPermission('account:cross-record-view')) return false
  return String(account.projectId) === '0'
    ? hasUnrestrictedPermissions('billing:view')
    : hasPermission('billing:view',account)
}

export function canPreviewStatement(account, projectId) {
  return !!account && hasPermission({ allOf: ['billing:view','billing:send','account:cross-record-view'], projectId })
    && (String(account.projectId) === '0'
      ? hasUnrestrictedPermissions('billing:view') && hasPermission('institution-auth:view')
      : hasPermission('project-auth:view',account))
}

export function billingAuthority(kind, projectId) {
  const global = String(projectId) === '0'
  if (kind === 'FUND') return global ? hasUnrestrictedPermissions('billing:fund') : hasPermission('billing:fund',{ projectId })
  if (kind === 'ACCOUNT') return global
    ? hasPermission('institution-auth:edit') && hasUnrestrictedPermissions('billing:view')
    : hasPermission('project-auth:edit',{ projectId })
  return kind === 'PLAN' || kind === 'POLICY'
}

// 机构账户影响当前授权的全部项目。取消清单也要覆盖原来受限的项目。
export function accountScopeAllowed(account, action, draft = null) {
  if (!account || String(account.projectId) !== '0') return true
  const changed = draft && (Boolean(account.restricted) !== Boolean(draft.restricted)
    || (draft.restricted && JSON.stringify(account.grants || []) !== JSON.stringify(draft.grants || [])))
  const codes = ['billing:' + action]
  if (changed) codes.push('project-auth:grant')
  if (account.allProjects) return hasUnrestrictedPermissions(...codes)
  const ids = new Set([...(account.accessProjectIds || []),
    ...(account.grants || []).map(g => g.projectId), ...(draft?.grants || []).map(g => g.projectId)])
  return [...ids].every(projectId => String(projectId) === '0' || hasPermission({ allOf: codes, projectId }))
}

export function billingRequestAllowed(request, review = false) {
  if (request.resourceType !== 'BILLING_POLICY') return true
  try {
    const source = parseMetadataResponse(request.submittedSnapshotJson || request.draftSnapshotJson)
    if (!source || !billingAuthority(source.kind,source.projectId)) return false
    const user = getCurrentUser()
    return source.kind !== 'FUND' || !review || !user?.operatorNames.includes(request.applicant)
  } catch { return false }
}
