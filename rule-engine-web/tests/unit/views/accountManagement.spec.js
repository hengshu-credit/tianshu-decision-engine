vi.mock('@/api/consoleAccount', () => ({
  listConsoleProjectOptions: vi.fn().mockResolvedValue({ data: [{ id: 1, projectCode: 'A', projectName: '项目A' }, { id: 2, projectCode: 'B', projectName: '项目B' }] }),
  listConsoleAccounts: vi.fn().mockResolvedValue({
    data: [{
      id: 9,
      username: 'reviewer',
      displayName: '审批员',
      status: 1,
      roleIds: [2],
      roleCodes: ['REVIEWER'],
      inheritedPermissions: ['approval:view', 'approval:approve'],
      permissionOverrides: { 'approval:approve': 'DENY' },
      effectivePermissions: ['approval:view']
    }]
  }),
  listConsoleRoles: vi.fn().mockResolvedValue({
    data: [{
      id: 2,
      roleCode: 'REVIEWER',
      roleName: '审批员',
      status: 1,
      permissionCodes: ['approval:view', 'approval:approve'],
      memberCount: 1
    }]
  }),
  listConsolePermissions: vi.fn().mockResolvedValue({
    data: [
      {
        id: 1,
        permissionCode: 'approval:view',
        permissionName: '查看审批',
        permissionGroup: '审批管理',
        permissionType: 'MENU'
      },
      {
        id: 2,
        permissionCode: 'approval:approve',
        permissionName: '审批处理',
        permissionGroup: '审批管理',
        permissionType: 'ACTION'
      }
    ]
  }),
  saveConsoleAccount: vi.fn(),
  saveConsoleAccountPermissions: vi.fn(),
  changeConsoleAccountStatus: vi.fn(),
  resetConsoleAccountPassword: vi.fn(),
  saveConsoleRole: vi.fn(),
  changeConsoleRoleStatus: vi.fn()
}))

import { flushPromises, shallowMount } from '@test-utils'
import * as accountApi from '@/api/consoleAccount'
import AccountManagement from '@/views/account/AccountManagement.vue'
import { setCurrentUser, clearCurrentUser } from '@/security/permissionState'

function mountPage() {
  return shallowMount(AccountManagement, {
    global: {
      directives: {
        permission: {}
      }
    }
  })
}

describe('账户与角色管理页面', () => {
  afterEach(() => clearCurrentUser())

  test('重置他人密码权限不能绕过本人改密禁用', async() => {
    vi.clearAllMocks()
    setCurrentUser({ userId: 9, permissions: ['account:manage', 'account:password-reset'] })
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.vm.canResetAccountPassword({ id: 10 })).toBe(true)
    expect(wrapper.vm.canResetAccountPassword({ id: 9 })).toBe(false)
    wrapper.vm.openAccountDialog(wrapper.vm.accounts[0])
    wrapper.vm.accountForm.password = 'must-not-submit'
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount.mock.calls[0][0]).not.toHaveProperty('password')
    wrapper.unmount()
  })

  test('账户管理不继承授权和重置密码能力，普通保存不提交受限字段', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:manage'] })
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.vm.canAssignPermissions).toBe(false)
    expect(wrapper.vm.canResetPassword).toBe(false)
    wrapper.vm.openAccountDialog(wrapper.vm.accounts[0])
    wrapper.vm.accountForm.password = 'must-not-submit'
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount).toHaveBeenCalledWith({
      id: 9, username: 'reviewer', displayName: '审批员', email: '', status: 1
    })
    wrapper.unmount()
  })

  test('开户初始密码仍可提交，授权字段必须单独获准', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:manage'] })
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.openAccountDialog()
    wrapper.vm.accountForm.username = 'new-user'
    wrapper.vm.accountForm.password = 'InitialPass123!'
    await wrapper.vm.saveAccount()
    const payload = accountApi.saveConsoleAccount.mock.calls[0][0]
    expect(payload.password).toBe('InitialPass123!')
    expect(payload).not.toHaveProperty('roleIds')
    expect(payload).not.toHaveProperty('projectAccessMode')
    wrapper.unmount()
  })

  test('获得独立权限后保留授权配置与新密码', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:manage', 'account:role-assign', 'account:password-reset'] })
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.openAccountDialog(wrapper.vm.accounts[0])
    wrapper.vm.accountForm.password = 'ChangedPass123!'
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount).toHaveBeenCalledWith(expect.objectContaining({
      password: 'ChangedPass123!', roleIds: [2], projectIds: [], projectAccessMode: 'ALL', globalEditable: true
    }))
    wrapper.unmount()
  })

  test.each([
    ['INDEPENDENT_PASSWORD', ['account:manage', 'account:password-reset', 'system:sftp-accounts'], 'KEEP'],
    ['CONSOLE_PASSWORD', ['account:manage', 'account:password-reset', 'system:sftp-accounts'], 'FOLLOW'],
    ['PUBLIC_KEY', ['account:manage', 'account:password-reset', 'system:sftp-accounts'], undefined],
    ['CONSOLE_PASSWORD', ['account:manage', 'account:password-reset'], undefined],
    [null, ['account:manage', 'account:password-reset', 'system:sftp-accounts'], undefined],
  ])('编辑其他账户控制台密码按原认证方式 %s 和授权 %j 选择策略', async (sftpAuthMode, permissions, action) => {
    vi.clearAllMocks()
    setCurrentUser({ userId: 10, permissions })
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.openAccountDialog({ ...wrapper.vm.accounts[0], sftpAuthMode })
    wrapper.vm.accountForm.password = 'EditedPass123!'
    expect(!!wrapper.vm.showEditPasswordChoice).toBe(Boolean(action))
    await wrapper.vm.saveAccount()
    const [data] = accountApi.saveConsoleAccount.mock.calls[0]
    expect(data.sftpPasswordAction).toBe(action)
    expect(data).not.toHaveProperty('sftpPassword')
    expect(data).not.toHaveProperty('sftpAuthMode')
    wrapper.unmount()
  })

  test('编辑本人密码能单设 SFTP 密码，校验失败时不提交', async () => {
    vi.clearAllMocks()
    setCurrentUser({ userId: 9, permissions: ['account:manage', 'account:password-reset', 'account:password-change'] })
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.openAccountDialog({ ...wrapper.vm.accounts[0], sftpAuthMode: 'CONSOLE_PASSWORD' })
    wrapper.vm.accountForm.password = 'ChangedPass123!'
    wrapper.vm.editPasswordChoice = { action: 'INDEPENDENT', password: 'short' }
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount).not.toHaveBeenCalled()
    wrapper.vm.editPasswordChoice.password = 'SftpOnly123!'
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount).toHaveBeenCalledWith(expect.objectContaining({
      password: 'ChangedPass123!', sftpPasswordAction: 'INDEPENDENT', sftpPassword: 'SftpOnly123!',
    }))
    wrapper.unmount()
  })

  test('只有账户查看权限时不请求无权查看的角色和权限目录', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:view'] })
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.vm.accounts[0].username).toBe('reviewer')
    expect(accountApi.listConsoleRoles).not.toHaveBeenCalled()
    expect(accountApi.listConsolePermissions).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  test('仅日志审计权限可进入日志标签，不读取账户和角色目录', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:audit'] })
    const wrapper = mountPage()
    await flushPromises()
    expect(wrapper.vm.activeTab).toBe('logs')
    expect(wrapper.vm.canViewAccounts).toBe(false)
    expect(accountApi.listConsoleAccounts).not.toHaveBeenCalled()
    expect(accountApi.listConsoleRoles).not.toHaveBeenCalled()
    wrapper.unmount()
  })
  test('进入页面同时加载账户、角色和权限目录', async() => {
    const wrapper = mountPage()
    await flushPromises()

    expect(accountApi.listConsoleAccounts).toHaveBeenCalled()
    expect(accountApi.listConsoleRoles).toHaveBeenCalled()
    expect(accountApi.listConsolePermissions).toHaveBeenCalled()
    expect(wrapper.vm.accounts[0].displayName).toBe('审批员')
    expect(wrapper.vm.roles[0].memberCount).toBe(1)
  })

  test('用户明确拒绝覆盖角色继承授权', async() => {
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.openPermissionDialog(wrapper.vm.accounts[0])

    const approve = wrapper.vm.permissionRows.find(
      item => item.permissionCode === 'approval:approve'
    )
    const view = wrapper.vm.permissionRows.find(
      item => item.permissionCode === 'approval:view'
    )
    expect(approve.inherited).toBe(true)
    expect(approve.override).toBe('DENY')
    expect(approve.effective).toBe(false)
    expect(view.override).toBe('INHERIT')
    expect(view.effective).toBe(true)
  })

  test('批量授权仅对已允许导入的项目显示并应用覆盖，不为其余项目保存潜在允许', async () => {
    const wrapper = mountPage()
    await flushPromises()
    const vm = wrapper.vm
    vm.permissionCatalog = ['view', 'export', 'import', 'overwrite'].map(action => ({
      permissionGroup: '离线迁移', permissionCode: 'transfer:' + action
    }))
    vm.openPermissionDialog({ ...vm.accounts[0], roleIds: [], projectPermissionOverrides: { 2: { 'transfer:import': 'ALLOW' } } })
    expect(vm.filteredPermissionRows.map(row => row.permissionCode)).toEqual(['transfer:export', 'transfer:import'])
    vm.permissionScope = 'BATCH'
    vm.batchProjectIds = ['1', '2']
    expect(vm.filteredPermissionRows.find(row => row.permissionCode === 'transfer:overwrite').effective).toBe(false)
    vm.setOverride('transfer:overwrite', 'ALLOW')
    expect(vm.projectOverrideDraft[1]).toBeUndefined()
    expect(vm.projectOverrideDraft[2]).toEqual({ 'transfer:import': 'ALLOW', 'transfer:overwrite': 'ALLOW' })
    vm.setOverride('transfer:import', 'DENY')
    expect(vm.filteredPermissionRows.some(row => row.permissionCode === 'transfer:overwrite')).toBe(false)
    expect(vm.projectOverrideDraft[2]).toEqual({ 'transfer:import': 'DENY' })
    wrapper.unmount()
  })

  test('批量调整一个操作时保留各项目其他差异，目录限定全局操作不能下放', async() => {
    const wrapper = mountPage()
    await flushPromises()
    const vm = wrapper.vm
    const globalOnly = { permissionGroup: '内置服务', permissionCode: 'custom:manage', permissionName: '全局操作', projectAssignable: false }
    vm.permissionCatalog = [...vm.permissionCatalog, globalOnly]
    vm.openPermissionDialog({ ...vm.accounts[0], projectPermissionOverrides: { 1: { 'approval:approve': 'ALLOW', 'approval:view': 'DENY' } } })
    vm.permissionScope = 'BATCH'
    vm.batchProjectIds = ['1', '2']
    expect(vm.permissionRows.find(row => row.permissionCode === 'approval:view').override).toBe('MIXED')
    expect(vm.permissionRows.some(row => row.permissionCode === 'custom:manage')).toBe(false)
    vm.setOverride('custom:manage', 'ALLOW')
    vm.setOverride('approval:view', 'ALLOW')
    vm.previewScope = '2'
    expect(vm.previewRows.find(row => row.permissionCode === 'approval:view')).toMatchObject({ effective: true, reason: '项目单独调整' })
    expect(vm.projectOverrideDraft).toEqual({ 1: { 'approval:approve': 'ALLOW', 'approval:view': 'ALLOW' }, 2: { 'approval:view': 'ALLOW' } })
    vm.permissionProjectAccessMode = 'SELECTED'
    vm.permissionProjectIds = [1]
    await wrapper.vm.$nextTick()
    expect(vm.previewRows.find(row => row.permissionCode === 'approval:view')).toMatchObject({ effective: false, reason: '项目不在授权范围' })
    await vm.savePermissions()
    expect(accountApi.saveConsoleAccountPermissions).toHaveBeenCalledWith(9, expect.objectContaining({
      projectPermissionOverrides: { 1: { 'approval:approve': 'ALLOW', 'approval:view': 'ALLOW' } }
    }))
    wrapper.unmount()
  })

  test('页面提供账户和角色两个业务标签页', () => {
    const wrapper = mountPage()
    expect(wrapper.text()).toContain('账户')
    expect(wrapper.text()).toContain('角色')
  })

  test('超级管理员不显示权限调整和停用操作，也不提交授权字段', async() => {
    vi.clearAllMocks()
    setCurrentUser({ permissions: ['account:manage', 'account:role-assign'] })
    const wrapper = mountPage()
    await flushPromises()
    wrapper.vm.accounts[0].roleCodes = ['SUPER_ADMIN']
    wrapper.vm.accounts[0].roleIds = [1]
    await wrapper.vm.$nextTick()
    expect(wrapper.vm.isSuperAdmin(wrapper.vm.accounts[0])).toBe(true)
    wrapper.vm.openAccountDialog(wrapper.vm.accounts[0])
    expect(wrapper.vm.canEditAccountPermissions).toBe(false)
    await wrapper.vm.saveAccount()
    expect(accountApi.saveConsoleAccount.mock.calls[0][0]).not.toHaveProperty('roleIds')
    expect(accountApi.saveConsoleAccount.mock.calls[0][0]).not.toHaveProperty('projectIds')
    wrapper.unmount()
  })

  test('编辑账户时用户名保持为稳定身份不可修改', async() => {
    const wrapper = mountPage()
    await flushPromises()

    wrapper.vm.openAccountDialog(wrapper.vm.accounts[0])
    await wrapper.vm.$nextTick()

    const input = wrapper.find('[data-testid="account-username-input"]')
    expect(input.exists()).toBe(true)
    expect(input.attributes('disabled')).toBeDefined()
  })
})
