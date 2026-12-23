import { billingRequestAllowed } from '@/security/billingPermissions'
import { getCurrentUser, hasPermission } from '@/security/permissionState'
import { resourceActionPermission } from '@/security/pickerAccess'
import { isNewContentRequest } from '@/utils/governanceWorkspace'

export function isPythonPublication(row) {
  if (row?.resourceType !== 'MODEL' || ['DISABLE', 'DELETE'].includes(row.action)) return false
  const snapshot = row.submittedSnapshotJson || row.draftSnapshotJson
  try { return (row.modelFormat || (typeof snapshot === 'string' ? JSON.parse(snapshot) : snapshot)?.modelFormat) === 'PYTHON_PACKAGE' }
  catch { return false }
}

export function canManageDraft(row) {
  if (!row || !billingRequestAllowed(row)) return false
  const user = getCurrentUser()
  return (!user || user.operatorNames.includes(row.applicant)) &&
    hasPermission(resourceActionPermission(row.resourceType, row.action === 'CREATE' ? 'create' : row.action === 'DELETE' ? 'delete' : 'edit'), row)
}

export function cancelLabel(row) {
  if (row.action !== 'CREATE') return '取消申请'
  return row.status === 'EDITING' ? '删除新增草稿' : '撤回新增申请'
}

export function approvalActions(row) {
  const actions = []
  if (row.status === 'EDITING' && canManageDraft(row) &&
    hasPermission('approval:submit', row) && hasPermission(resourceActionPermission(row.resourceType, 'submit'), row)) {
    actions.push({ key: 'submit', label: '提交', title: '提交审批', type: 'primary' })
  }
  if (row.status === 'PENDING' && billingRequestAllowed(row, true) && hasPermission('approval:approve', row) &&
    hasPermission(resourceActionPermission(row.resourceType, 'view'), row) && hasPermission(resourceActionPermission(row.resourceType, 'approve'), row)) {
    actions.push({ key: 'approve', label: '通过', title: row.publishMode === 'NEW_FIXED' ? '通过并发布独立版本'
      : isPythonPublication(row) ? '同意并准备候选版本' : '通过并生效', type: 'success' },
      { key: 'reject', label: '驳回', title: '驳回', type: 'danger' })
  }
  if ((row.status === 'EDITING' || (row.status === 'PENDING' && !isNewContentRequest(row))) && canManageDraft(row)) {
    actions.push({ key: 'cancel', label: '取消', title: cancelLabel(row), type: 'info' })
  }
  return actions
}
