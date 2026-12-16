import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { hasPermission, hasUnrestrictedPermissions } from '@/security/permissionState'

const ACTION_ROUTES = {
  MANAGE_PROJECT: '/project',
  CONFIGURE_FIELDS: '/variable',
  CONFIGURE_SOURCES: '/datasource',
  CONFIGURE_EXTERNAL_SOURCES: '/datasource',
  CONFIGURE_DATABASE_SOURCES: '/database',
  CONFIGURE_SFTP_SOURCES: '/sftp',
  CONFIGURE_MODELS: '/model',
  CONFIGURE_RULES: '/rule',
  CONFIGURE_TEST_CASES: '/rule',
  TEST_RULES: '/test',
  REVIEW_APPROVALS: '/approval',
  VIEW_LOGS: '/log',
}

export function workbenchActionRoute(actionCode) {
  return ACTION_ROUTES[actionCode] || null
}

export function workbenchActionLocation(item, projectId, uncoveredId) {
  if (item.actionCode === 'CONFIGURE_TEST_CASES' && uncoveredId) {
    return {
      name: 'RuleDetail',
      params: { id: String(uncoveredId) },
      query: { projectId, focus: 'api-scenarios' },
    }
  }
  const path = workbenchActionRoute(item.actionCode)
  if (!path) return null
  const query = { projectId }
  if (item.actionCode === 'VIEW_LOGS' && item.traceId) query.traceId = item.traceId
  return { path, query }
}

export function canUseWorkbenchAction(actionCode, projectId) {
  const resource = projectId ? { scope: 'PROJECT', projectId } : undefined
  if (actionCode === 'CREATE_RULE') return hasPermission('rule:view', resource) && hasPermission('rule:create', resource)
  if (actionCode === 'REFRESH_WORKBENCH') return hasPermission('project:view', resource)
  if (actionCode === 'RETRY_WARMUP') return hasUnrestrictedPermissions('rule:view', 'rule:submit')
  if (actionCode === 'CONFIGURE_SFTP_SOURCES') return hasPermission('sftp:view', resource)
  const menu = SIDEBAR_MENUS.find(item => item.index === workbenchActionRoute(actionCode))
  return Boolean(menu && hasPermission(menu.permission, resource))
}

export function workbenchActionPermissionHint(actionCode) {
  if (actionCode === 'CREATE_RULE') return '创建规则需要当前项目的规则查看和新建权限'
  return actionCode === 'RETRY_WARMUP'
    ? '重新验证影响当前节点所有项目，需要全局及全部项目的规则查看、提交权限'
    : '当前账号没有此模块的访问权限'
}
