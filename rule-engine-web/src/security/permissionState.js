import { shallowRef } from 'vue'

var currentUser = shallowRef(null)
var permissionEnforcementEnabled = shallowRef(false)
const IDENTITY_KEY = 'tianshu:security:identity'

function storedIdentity() {
  try { return window.sessionStorage.getItem(IDENTITY_KEY) } catch { return null }
}

function changeIdentity(identity) {
  try {
    const storage = window.sessionStorage
    const prefixes = ['tianshu:layout:workspace-tabs', 'tianshu:rule-designer-recovery:', 'tianshu:project-context', 'tianshu:ai:last-source:', 'qlexpress.pageState.', 'tianshu:dashboard:']
    const keys = Array.from({ length: storage.length }, (_, index) => storage.key(index))
    keys.filter(key => key && prefixes.some(prefix => key.startsWith(prefix))).forEach(key => storage.removeItem(key))
    if (identity) storage.setItem(IDENTITY_KEY, identity)
    else storage.removeItem(IDENTITY_KEY)
  } catch { /* 禁用存储时仍清理当前页面中的业务状态。 */ }
  if (typeof window !== 'undefined') window.dispatchEvent(new Event('tianshu:identity-change'))
}

export function isPermissionEnforced() {
  return permissionEnforcementEnabled.value
}

export function setPermissionEnforcement(enabled) {
  permissionEnforcementEnabled.value = Boolean(enabled)
}

export function setCurrentUser(user) {
  if (!user) {
    clearCurrentUser()
    return
  }
  const identity = `${user.userId ?? user.username ?? ''}:${user.permissionVersion ?? 0}`
  if (storedIdentity() !== identity) changeIdentity(identity)
  const nextUser = {
    ...user,
    operatorNames: Array.isArray(user.operatorNames) ? Array.from(new Set(user.operatorNames)) : [user.operatorName || user.username].filter(Boolean),
    roleCodes: Array.isArray(user.roleCodes) ? user.roleCodes.slice() : [],
    permissions: Array.isArray(user.permissions)
      ? Array.from(new Set(user.permissions))
      : [],
    defaultPermissions: Array.isArray(user.defaultPermissions) ? user.defaultPermissions.slice() : (Array.isArray(user.permissions) ? user.permissions.slice() : []),
    projectIds: Array.isArray(user.projectIds) ? user.projectIds.slice() : [],
    projectAccessMode: user.projectAccessMode === 'SELECTED' ? 'SELECTED' : 'ALL',
    globalAccessible: user.globalAccessible !== false,
    globalEditable: user.globalEditable !== false,
    projectPermissionOverrides: Object.fromEntries(Object.entries(user.projectPermissionOverrides || {}).map(([id, values]) => [id, { ...values }]))
  }
  // 每次导航仍复核服务端完整快照。内容相同时无需唤醒整页的权限指令。
  if (JSON.stringify(currentUser.value) !== JSON.stringify(nextUser)) currentUser.value = nextUser
}

export function clearCurrentUser() {
  if (currentUser.value || storedIdentity()) changeIdentity(null)
  currentUser.value = null
}

export function getCurrentUser() {
  if (!currentUser.value) return null
  return {
    ...currentUser.value,
    operatorNames: currentUser.value.operatorNames.slice(),
    roleCodes: currentUser.value.roleCodes.slice(),
    permissions: currentUser.value.permissions.slice(),
    defaultPermissions: currentUser.value.defaultPermissions.slice(),
    projectIds: currentUser.value.projectIds.slice(),
    projectPermissionOverrides: Object.fromEntries(Object.entries(currentUser.value.projectPermissionOverrides).map(([id, values]) => [id, { ...values }]))
  }
}

export function isProjectPermission(code) {
  if (code.startsWith('builtin-')) return ['builtin-sftp:upload', 'builtin-sftp:download', 'builtin-sftp:logs'].includes(code)
  return !code.startsWith('account:') && !code.startsWith('role:') && !code.startsWith('system:')
    && !code.startsWith('institution-auth:') && !['function:native', 'model:python-code'].includes(code)
}

function isGlobalWrite(code) {
  if (code.startsWith('system:')) return !['system:view', 'system:audit'].includes(code)
  if (code.startsWith('institution-auth:')) return !code.endsWith(':view')
  if (code.startsWith('project-auth:')) return !code.endsWith(':view') && !code.endsWith(':logs')
  return /:(create|edit|delete|upload|submit|approve)$/.test(code)
    || ['billing:fund', 'billing:send', 'rule:deploy', 'model:replace', 'ledger:manage', 'transfer:import', 'transfer:overwrite'].includes(code)
}

export function allowsScope(user, code, resource) {
  if (code === 'transfer:view' && ['transfer:import', 'transfer:export'].some(action => allowsScope(user, action, resource))) return true
  if (code === 'transfer:overwrite' && !allowsScope(user, 'transfer:import', resource)) return false
  const hasDefault = user.defaultPermissions.includes(code)
  if (code.startsWith('account:') || code.startsWith('role:')) return hasDefault
  if (code === 'function:native' || code === 'model:python-code') {
    return hasDefault && user.projectAccessMode === 'ALL' && user.globalAccessible && user.globalEditable
      && user.defaultPermissions.includes('account:manage') && user.defaultPermissions.includes('role:manage')
  }
  const projectId = resource.scope === 'GLOBAL' ? null : resource.projectId
  if (!isProjectPermission(code) || !projectId || Number(projectId) <= 0) {
    return hasDefault && user.globalAccessible && (user.globalEditable || !isGlobalWrite(code))
  }
  if (user.projectAccessMode === 'SELECTED' && !user.projectIds.some(id => String(id) === String(projectId))) return false
  const effect = user.projectPermissionOverrides[String(projectId)]?.[code]
  return effect === 'ALLOW' || (effect !== 'DENY' && hasDefault)
}

export function hasPermission(permissionCode, resource) {
  if (permissionCode && typeof permissionCode === 'object' && !Array.isArray(permissionCode)) {
    if (Array.isArray(permissionCode.anyOf)) return permissionCode.anyOf.some(code => hasPermission(code, permissionCode))
    if (Array.isArray(permissionCode.allOf)) return permissionCode.allOf.every(code => hasPermission(code, permissionCode))
    return Boolean(permissionCode.code) && hasPermission(permissionCode.code, permissionCode)
  }
  if (!permissionCode) return true
  if (Array.isArray(permissionCode)) return permissionCode.some(code => hasPermission(code, resource))
  const user = currentUser.value
  if (!user) return permissionCode !== 'account:ai-use' && !permissionEnforcementEnabled.value && !permissionCode.startsWith('institution-auth:') && !permissionCode.startsWith('system:')
  if (permissionCode === 'account:ai-use' && !user.userId) return false
  if (resource || !isProjectPermission(permissionCode)) {
    return allowsScope(user, permissionCode, resource || { scope: 'GLOBAL' })
  }
  if (permissionCode === 'transfer:view') return ['transfer:view', 'transfer:import', 'transfer:export'].some(code => user.permissions.includes(code))
  return user.permissions.includes(permissionCode)
}

export function filterMenus(menus, options = {}) {
  const source = Array.isArray(menus) ? menus : []
  return source.filter(menu =>
    (!menu.permission
      && !(options.hidePublicWhenEmpty
        && currentUser.value
        && currentUser.value.permissions.length === 0))
      || hasPermission(menu.permission)
  )
}

export function hasUnrestrictedPermissions(...permissions) {
  const user = currentUser.value
  if (!user) return !permissionEnforcementEnabled.value
  return user.projectAccessMode === 'ALL' && permissions.every(permission =>
    hasPermission(permission, { scope: 'GLOBAL' }) && user.defaultPermissions.includes(permission)
    && !Object.values(user.projectPermissionOverrides).some(override => override[permission] === 'DENY'))
}
