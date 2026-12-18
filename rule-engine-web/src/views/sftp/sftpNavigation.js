import { hasPermission } from '@/security/permissionState'
import { withProjectContext } from '@/utils/projectContext'

export function canBrowseFiles() {
  return hasPermission('builtin-sftp:download') || (hasPermission('sftp:view') && hasPermission('sftp:download'))
}

export function sftpLocation(tab, projectId) {
  const path = tab === 'logs' ? '/sftp/logs' : tab === 'files' ? '/sftp?tab=files' : '/sftp'
  return withProjectContext(path, projectId)
}
