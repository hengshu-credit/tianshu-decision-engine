import { watchSyncEffect } from 'vue'
import {
  clearCurrentUser,
  filterMenus,
  getCurrentUser,
  hasPermission,
  hasUnrestrictedPermissions,
  setPermissionEnforcement,
  setCurrentUser
} from '@/security/permissionState'

test('Python 源码权限要求默认全局授权，并与账户、角色管理权限叠加', () => {
  const codes = ['model:python-code', 'account:manage', 'role:manage']
  try {
    setCurrentUser({ permissions: codes, defaultPermissions: codes.slice(1),
      projectPermissionOverrides: { 7: { 'model:python-code': 'ALLOW' } } })
    expect(hasPermission('model:python-code', { projectId: 7 })).toBe(false)
    setCurrentUser({ permissions: codes, defaultPermissions: codes, projectAccessMode: 'SELECTED', projectIds: [7] })
    expect(hasPermission('model:python-code')).toBe(false)
    setCurrentUser({ permissions: codes.slice(0, 2) })
    expect(hasPermission('model:python-code')).toBe(false)
    setCurrentUser({ permissions: codes })
    expect(hasPermission('model:python-code')).toBe(true)
  } finally { clearCurrentUser() }
})

describe('控制台最终权限状态', () => {
  test('迁移浏览由当前范围的导入、导出或原独立查看派生，覆盖必须与导入同范围', () => {
    setCurrentUser({ permissions: ['transfer:export', 'transfer:import', 'transfer:overwrite'], defaultPermissions: [],
      projectAccessMode: 'SELECTED', projectIds: [2, 3, 4], projectPermissionOverrides: {
        2: { 'transfer:view': 'DENY', 'transfer:import': 'ALLOW', 'transfer:overwrite': 'ALLOW' },
        3: { 'transfer:export': 'ALLOW', 'transfer:overwrite': 'ALLOW' }, 4: { 'transfer:view': 'ALLOW' }
      } })
    expect(hasPermission('transfer:view', { projectId: 2 })).toBe(true)
    expect(hasPermission('transfer:view', { projectId: 3 })).toBe(true)
    expect(hasPermission('transfer:view', { projectId: 4 })).toBe(true)
    expect(hasPermission('transfer:overwrite', { projectId: 2 })).toBe(true)
    expect(hasPermission('transfer:overwrite', { projectId: 3 })).toBe(false)
    expect(hasPermission('transfer:view', { projectId: 5 })).toBe(false)
    expect(hasPermission('transfer:import', { projectId: 4 })).toBe(false)
    expect(hasPermission('transfer:overwrite', { scope: 'GLOBAL' })).toBe(false)
  })

  test('机构鉴权只使用默认全局授权，管理还要求全局可编辑', () => {
    const permissions = ['institution-auth:view', 'institution-auth:manage']
    setCurrentUser({ permissions, defaultPermissions: [], projectPermissionOverrides: { 7: { 'institution-auth:manage': 'ALLOW' } } })
    expect(hasPermission('institution-auth:manage', { projectId: 7 })).toBe(false)
    setCurrentUser({ permissions, globalEditable: false })
    expect(hasPermission('institution-auth:view', { scope: 'GLOBAL' })).toBe(true)
    expect(hasPermission('institution-auth:manage', { scope: 'GLOBAL' })).toBe(false)
    setCurrentUser({ permissions, globalEditable: true })
    expect(hasPermission('institution-auth:manage', { scope: 'GLOBAL' })).toBe(true)
  })
  test('全局禁用与全局只读独立于部分项目的新增修改删除权限', () => {
    const content = ['database:view', 'database:create', 'database:edit', 'database:delete', 'builtin-attachment:upload', 'project-auth:create']
    const permissions = [...content, 'account:view']
    const user = { permissions, projectAccessMode: 'SELECTED', projectIds: [7], globalAccessible: false, globalEditable: true }
    setCurrentUser(user)
    for (const code of content) expect(hasPermission(code, { scope: 'GLOBAL' })).toBe(false)
    for (const code of ['database:create', 'database:delete', 'project-auth:create']) {
      expect(hasPermission(code, { projectId: 7 })).toBe(true)
      expect(hasPermission(code, { projectId: 8 })).toBe(false)
    }
    expect(hasPermission('account:view')).toBe(true)
    setCurrentUser({ ...user, globalAccessible: true, globalEditable: false })
    expect(hasPermission('database:view', { scope: 'GLOBAL' })).toBe(true)
    for (const code of content.slice(1)) expect(hasPermission(code, { scope: 'GLOBAL' })).toBe(false)
  })

  test('项目覆盖不能授予内置服务或原生函数', () => {
    const permissions = ['builtin-attachment:upload', 'function:native']
    setCurrentUser({ permissions, defaultPermissions: [], projectPermissionOverrides: { 7: Object.fromEntries(permissions.map(code => [code, 'ALLOW'])) } })
    for (const code of permissions) expect(hasPermission(code, { projectId: 7 })).toBe(false)
    setCurrentUser({ permissions, globalAccessible: true })
    expect(hasPermission('function:native')).toBe(false)
  })
  test('重复的会话快照不刷新权限控件，同版本的项目授权变化仍立即生效', () => {
    const user = { userId: 2, permissionVersion: 1, permissions: ['field:edit'] }
    setCurrentUser(user)
    const changes = []
    const stop = watchSyncEffect(() => changes.push(hasPermission('field:edit', { projectId: 3 })))
    try {
      setCurrentUser({ ...user, permissions: [...user.permissions] })
      expect(changes).toEqual([true])
      setCurrentUser({ ...user, projectPermissionOverrides: { 3: { 'field:edit': 'DENY' } } })
      expect(changes).toEqual([true, false])
    } finally {
      stop()
      clearCurrentUser()
    }
  })
  test('节点预热要求默认全局及所有项目权限，项目拒绝和全局只读不能绕过', () => {
    const user = { permissions: ['model:view', 'model:edit'], projectAccessMode: 'ALL', globalEditable: true }
    setCurrentUser(user)
    expect(hasUnrestrictedPermissions('model:view', 'model:edit')).toBe(true)
    for (const change of [{ projectAccessMode: 'SELECTED', projectIds: [1] }, { globalEditable: false }, { projectPermissionOverrides: { 2: { 'model:view': 'DENY' } } }]) {
      setCurrentUser({ ...user, ...change })
      expect(hasUnrestrictedPermissions('model:view', 'model:edit')).toBe(false)
    }
  })
  test('同一身份保留恢复内容，切换账号或权限版本时清除旧业务缓存', () => {
    setCurrentUser({ userId: 1, permissionVersion: 1, permissions: ['rule:view'] })
    window.sessionStorage.setItem('tianshu:rule-designer-recovery:9:1', 'private draft')
    window.sessionStorage.setItem('tianshu:layout:workspace-tabs', 'private title')
    setCurrentUser({ userId: 1, permissionVersion: 1, permissions: ['rule:view'] })
    expect(window.sessionStorage.getItem('tianshu:rule-designer-recovery:9:1')).toBe('private draft')
    setCurrentUser({ userId: 2, permissionVersion: 1, permissions: [] })
    expect(window.sessionStorage.getItem('tianshu:rule-designer-recovery:9:1')).toBeNull()
    expect(window.sessionStorage.getItem('tianshu:layout:workspace-tabs')).toBeNull()
    window.sessionStorage.setItem('tianshu:project-context', 'old scope')
    setCurrentUser({ userId: 2, permissionVersion: 2, permissions: [] })
    expect(window.sessionStorage.getItem('tianshu:project-context')).toBeNull()
  })
  test('默认模块权限可被单个项目覆盖，不改变全局权限', () => {
    setCurrentUser({ permissions: ['field:view', 'field:edit'], defaultPermissions: ['field:view', 'field:edit'],
      projectPermissionOverrides: { 2: { 'field:edit': 'DENY' } } })
    expect(hasPermission('field:edit', { projectId: 1, scope: 'PROJECT' })).toBe(true)
    expect(hasPermission('field:edit', { projectId: 2, scope: 'PROJECT' })).toBe(false)
    expect(hasPermission('field:edit', { scope: 'GLOBAL' })).toBe(true)
  })

  test('全局只读和指定项目限制分别生效，项目允许不授予全局权限', () => {
    setCurrentUser({ permissions: ['field:view', 'field:edit'], defaultPermissions: [], projectAccessMode: 'SELECTED', projectIds: [1], globalEditable: false,
      projectPermissionOverrides: { 1: { 'field:view': 'ALLOW', 'field:edit': 'ALLOW' }, 2: { 'field:view': 'ALLOW' } } })
    expect(hasPermission({ code: 'field:edit', projectId: 1, scope: 'PROJECT' })).toBe(true)
    expect(hasPermission('field:view', { projectId: 2 })).toBe(false)
    expect(hasPermission('field:view', { scope: 'GLOBAL' })).toBe(false)
    expect(hasPermission('field:edit', { scope: 'GLOBAL' })).toBe(false)
  })
  afterEach(() => {
    clearCurrentUser()
    setPermissionEnforcement(false)
  })

  test('仅保留当前用户拥有访问权限的菜单', () => {
    setCurrentUser({
      userId: 9,
      username: 'reviewer',
      permissions: ['approval:view', 'account:view']
    })
    const menus = [
      { index: '/approval', permission: 'approval:view' },
      { index: '/account', permission: 'account:view' },
      { index: '/rule', permission: 'rule:view' }
    ]

    expect(filterMenus(menus).map(item => item.index))
      .toEqual(['/approval', '/account'])
    expect(hasPermission('approval:view')).toBe(true)
    expect(hasPermission('approval:approve')).toBe(false)
  })

  test('未加载账户时保持兼容，不隐藏原有菜单', () => {
    const menus = [
      { index: '/project', permission: 'project:view' },
      { index: '/rule', permission: 'rule:view' }
    ]

    expect(filterMenus(menus)).toEqual(menus)
  })

  test('登录鉴权启用后未加载账户时默认拒绝权限与菜单', () => {
    setPermissionEnforcement(true)
    const menus = [
      { index: '/project', permission: 'project:view' },
      { index: '/login' }
    ]

    expect(hasPermission('project:view')).toBe(false)
    expect(filterMenus(menus)).toEqual([{ index: '/login' }])
  })

  test('状态保存不可变副本并可清空', () => {
    const source = { username: 'admin', permissions: ['account:manage'] }
    setCurrentUser(source)
    source.permissions.push('role:manage')

    expect(getCurrentUser().permissions).toEqual(['account:manage'])
    clearCurrentUser()
    expect(getCurrentUser()).toBeNull()
  })
})
