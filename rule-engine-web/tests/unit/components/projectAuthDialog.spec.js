import { mount } from '@test-utils'
import { nextTick } from 'vue'
import * as projectApi from '@/api/project'
import ProjectAuthDialog from '@/views/project/ProjectAuthDialog.vue'
import { clearCurrentUser, setCurrentUser } from '@/security/permissionState'



async function mountDialog(permissionValues) {
  projectApi.listProjectAuths.mockResolvedValue({
    code: 200,
    data: [{
      id: 11,
      authCode: 'BASIC_MAIN',
      authName: '主账号',
      authType: 'BASIC',
      identifierMasked: 'part****tner',
      secretMasked: 'secr****cret',
      tokenTtlSeconds: 7200,
      tokenGraceSeconds: 600,
      status: 1
    }]
  })
  projectApi.listProjectAuthAccessLogs.mockResolvedValue({ data: { records: [], total: 0 } })
  const wrapper = mount(ProjectAuthDialog, {
    props: {
      visible: true,
      project: { id: 7, projectCode: 'credit', projectName: '授信决策' }
    },
    stubs: {
      'el-dialog': true, 'el-tabs': true, 'el-tab-pane': true,
      'el-table': true, 'el-table-column': true, 'el-tag': true,
      'el-button': true,
      'el-form': {
        name: 'ElForm',
        methods: { validate: callback => callback(true) },
        template: '<form><slot /></form>'
      },
      'el-form-item': true,
      'el-input': true, 'el-select': true, 'el-option': true,
      'el-switch': true, 'el-input-number': true, 'el-pagination': true,
      'el-alert': true, 'el-empty': true, 'el-date-picker': true,
      'el-row': true, 'el-col': true
    },
    directives: permissionValues ? {
      permission: {
        mounted: (_element, binding) => permissionValues.push(binding.value)
      }
    } : undefined
  })
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 20))
  return wrapper
}

describe('ProjectAuthDialog', () => {
  afterEach(() => vi.clearAllMocks())

  test('全局项目凭据的旧配置默认仅全局，指定项目要求真实 ID 且管理归属不参与授权', async () => {
    const wrapper = await mountDialog()
    await wrapper.setProps({ institution: true })
    const form = wrapper.vm.emptyAuthForm()
    expect(form).toMatchObject({ projectAccessMode: 'GLOBAL_ONLY', accessProjectIds: [] })
    wrapper.vm.authForm = { ...form, institutionId: 9, managementProjectId: 7 }
    expect(wrapper.vm.buildAuthPayload().accessProjectIds).toEqual([])
    wrapper.vm.authForm.projectAccessMode = 'SELECTED'
    expect(() => wrapper.vm.buildAuthPayload()).toThrow('项目')
    wrapper.vm.authForm.accessProjectIds = [8, '9007199254740993']
    expect(wrapper.vm.buildAuthPayload().accessProjectIds).toEqual([8, '9007199254740993'])
    wrapper.vm.authForm.projectAccessMode = 'ALL'
    expect(wrapper.vm.buildAuthPayload().accessProjectIds).toEqual([])
    await wrapper.setProps({ institution: false })
    expect(wrapper.vm.emptyAuthForm()).not.toHaveProperty('projectAccessMode')
    wrapper.unmount()
  })

  test('仅拥有部分项目编辑权限的管理员不能操作其他项目或全部项目的既有凭据', async () => {
    const wrapper = await mountDialog()
    await wrapper.setProps({ institution: true })
    setCurrentUser({ permissions: ['institution-auth:edit', 'project-auth:grant'], projectAccessMode: 'SELECTED', projectIds: [2] })
    try {
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'ALL' })).toBe(false)
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'SELECTED', accessProjectIds: [2, 3] })).toBe(false)
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'SELECTED', accessProjectIds: [2], managementProjectId: 3 })).toBe(true)
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'SELECTED', accessProjectIds: [] })).toBe(true)
      expect(wrapper.vm.accessSummary({ projectAccessMode: 'SELECTED', accessProjectIds: [] })).toBe('仅全局（指定项目已清空）')
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'SELECTED' })).toBe(false)
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: 'INVALID', accessProjectIds: [] })).toBe(false)
      expect(wrapper.vm.mayManageAccess({ projectAccessMode: '', accessProjectIds: [] })).toBe(false)
      expect(wrapper.vm.mayManageAccess({ managementProjectId: 3 })).toBe(true)
    } finally {
      clearCurrentUser()
      wrapper.unmount()
    }
  })

  test('打开时按项目加载脱敏鉴权配置', async () => {
    const wrapper = await mountDialog()

    expect(projectApi.listProjectAuths).toHaveBeenCalledWith(7)
    expect(wrapper.vm.authList).toHaveLength(1)
    expect(wrapper.vm.authList[0].secret).toBeUndefined()
    expect(wrapper.vm.authList[0].secretMasked).toBe('secr****cret')
    wrapper.unmount()
  })

  test('新增鉴权入口单独检查所属项目的新增权限', async () => {
    const permissions = []
    const wrapper = await mountDialog(permissions)

    expect(permissions).not.toContainEqual({ code: 'project:edit', projectId: 7, scope: 'PROJECT' })
    expect(permissions).toContainEqual({ code: 'project-auth:create', projectId: 7, scope: 'PROJECT' })
    wrapper.unmount()
  })

  test('新建 API Key 时允许服务端自动生成密钥', async () => {
    const wrapper = await mountDialog()
    projectApi.createProjectAuth.mockResolvedValue({ code: 200, data: { id: 12 } })
    wrapper.vm.openCreateAuth()
    wrapper.vm.authForm = {
      ...wrapper.vm.authForm,
      authCode: 'PARTNER_API',
      authName: '合作方',
      authType: 'API_KEY',
      placement: 'HEADER',
      parameterName: 'X-Partner-Key',
      secret: ''
    }
    wrapper.vm.submitAuth()
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(projectApi.createProjectAuth).toHaveBeenCalledWith(7, expect.objectContaining({
      authCode: 'PARTNER_API',
      authType: 'API_KEY',
      secret: '',
      asyncAccessLogEnabled: 1,
      accessPolicyJson: expect.any(String)
    }))
    expect(JSON.parse(projectApi.createProjectAuth.mock.calls[0][1].accessPolicyJson)).toEqual({
      ipWhitelist: [], hostWhitelist: [], qps: 0, burst: 0, maxConcurrent: 0, requestTimeoutMs: 0
    })
    wrapper.unmount()
  })

  test('鉴权访问策略按 authId 保存白名单和执行保护参数', async () => {
    const wrapper = await mountDialog()
    wrapper.vm.authForm = { ...wrapper.vm.emptyAuthForm(), authCode: 'PARTNER', authName: '合作方' }
    wrapper.vm.authPolicy = {
      ipWhitelistText: '10.0.0.0/8\n192.168.1.8',
      hostWhitelistText: 'api.example.com, *.partner.example.com',
      qps: 20,
      burst: 40,
      maxConcurrent: 12,
      requestTimeoutMs: 5000
    }

    const payload = wrapper.vm.buildAuthPayload()
    const policy = JSON.parse(payload.accessPolicyJson)

    expect(policy.ipWhitelist).toEqual(['10.0.0.0/8', '192.168.1.8'])
    expect(policy.hostWhitelist).toEqual(['api.example.com', '*.partner.example.com'])
    expect(policy.qps).toBe(20)
    expect(policy.maxConcurrent).toBe(12)
    expect(payload.asyncAccessLogEnabled).toBe(1)
    wrapper.unmount()
  })

  test('保存前拒绝非法 IP、Host 和突发容量配置', async () => {
    const wrapper = await mountDialog()
    wrapper.vm.authPolicy.ipWhitelistText = '999.1.1.1'
    expect(() => wrapper.vm.buildAuthPayload()).toThrow('IP')

    wrapper.vm.authPolicy.ipWhitelistText = '10.0.0.0/8'
    wrapper.vm.authPolicy.hostWhitelistText = 'https://api.example.com/path'
    expect(() => wrapper.vm.buildAuthPayload()).toThrow('Host')

    wrapper.vm.authPolicy.hostWhitelistText = 'api.example.com'
    wrapper.vm.authPolicy.qps = 20
    wrapper.vm.authPolicy.burst = 10
    expect(() => wrapper.vm.buildAuthPayload()).toThrow('突发容量')
    wrapper.unmount()
  })

  test('按鉴权方式动态校验必填凭证', async () => {
    const wrapper = await mountDialog()
    wrapper.vm.authForm.authType = 'BASIC'
    let error
    wrapper.vm.authRules.identifier[0].validator({ field: 'identifier' }, '', value => { error = value })
    expect(error).toBeInstanceOf(Error)

    wrapper.vm.authForm.authType = 'HMAC_SHA256'
    error = 'pending'
    wrapper.vm.authRules.identifier[0].validator({ field: 'identifier' }, '', value => { error = value })
    expect(error).toBeUndefined()

    wrapper.vm.authForm.authType = 'API_KEY'
    wrapper.vm.authRules.parameterName[0].validator({ field: 'parameterName' }, '', value => { error = value })
    expect(error).toBeInstanceOf(Error)
    wrapper.unmount()
  })

  test('访问审计支持鉴权方式和日期筛选', async () => {
    const wrapper = await mountDialog()
    wrapper.vm.logQuery.authType = 'BASIC'
    wrapper.vm.logDateRange = ['2026-07-01', '2026-07-15']

    await wrapper.vm.onTabClick({ paneName: 'logs' })

    expect(projectApi.listProjectAuthAccessLogs).toHaveBeenLastCalledWith(7, expect.objectContaining({
      authType: 'BASIC', beginTime: '2026-07-01', endTime: '2026-07-15'
    }))
    wrapper.unmount()
  })

  test('可再次获取并展示完整账号密码', async () => {
    const wrapper = await mountDialog()
    projectApi.getProjectAuthFull.mockResolvedValue({
      code: 200,
      data: { id: 11, identifier: 'partner', secret: 'secret' }
    })

    await wrapper.vm.viewFullAuth({ id: 11 })

    expect(projectApi.getProjectAuthFull).toHaveBeenCalledWith(7, 11)
    expect(wrapper.vm.fullCredential.identifier).toBe('partner')
    expect(wrapper.vm.fullCredential.secret).toBe('secret')
    expect(wrapper.vm.fullDialogVisible).toBe(true)
    wrapper.unmount()
  })

  test('编辑已有 Basic 凭据保留空白账号密码，只有明确查看时才读取明文', async () => {
    const wrapper = await mountDialog()
    await wrapper.vm.openEditAuth(wrapper.vm.authList[0])
    expect(projectApi.getProjectAuthFull).not.toHaveBeenCalled()
    expect(wrapper.vm.authForm).toMatchObject({ id: 11, identifier: '', secret: '' })
    for (const field of ['identifier', 'secret']) {
      let error
      wrapper.vm.authRules[field][0].validator({ field }, '', value => { error = value })
      expect(error).toBeUndefined()
    }
    wrapper.unmount()
  })

  test('HMAC 一步登录 SFTP 复用 Access Key 与 Secret', async () => {
    const wrapper = await mountDialog()
    Object.assign(wrapper.vm.authForm, { authType: 'HMAC_SHA256', sftpEnabled: true, identifier: 'caller-key', secret: 'test-only-secret' })
    const payload = wrapper.vm.buildAuthPayload()
    expect(payload).toMatchObject({ authType: 'HMAC_SHA256', sftpEnabled: true, identifier: 'caller-key', secret: 'test-only-secret' })
    expect(payload).not.toHaveProperty('sftpPublicKey')
    expect(wrapper.vm.sftpHelp).toContain('Access Key')
    wrapper.unmount()
  })

  test('可重置 API Key 并立即展示新完整值', async () => {
    const wrapper = await mountDialog()
    projectApi.regenerateProjectAuthSecret.mockResolvedValue({
      data: { id: 12, authType: 'API_KEY', secret: 'new-api-key' }
    })

    await wrapper.vm.regenerateAuth({ id: 12, authType: 'API_KEY' })

    expect(projectApi.regenerateProjectAuthSecret).toHaveBeenCalledWith(7, 12)
    expect(wrapper.vm.fullCredential.secret).toBe('new-api-key')
    expect(wrapper.vm.fullDialogVisible).toBe(true)
    wrapper.unmount()
  })

  test('兼容令牌在鉴权弹窗内完成重置', async () => {
    const wrapper = await mountDialog()
    projectApi.regenerateToken.mockResolvedValue({ data: 'new-legacy-token' })

    await wrapper.vm.regenerateLegacyToken({ authType: 'LEGACY_TOKEN' })

    expect(projectApi.regenerateToken).toHaveBeenCalledWith(7)
    expect(wrapper.vm.fullCredential.secret).toBe('new-legacy-token')
    expect(wrapper.vm.fullDialogVisible).toBe(true)
    wrapper.unmount()
  })

  test('从鉴权配置生成临时 Token 并在关闭后清除完整值', async () => {
    const wrapper = await mountDialog()
    const auth = wrapper.vm.authList[0]
    let finish
    projectApi.issueProjectAuthToken.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))

    const pending = wrapper.vm.issueToken(auth)
    await wrapper.vm.issueToken(auth)
    expect(projectApi.issueProjectAuthToken).toHaveBeenCalledTimes(1)
    expect(projectApi.issueProjectAuthToken).toHaveBeenCalledWith(7, 11)
    finish({ data: { accessToken: 'temporary-value', expireTime: '2026-11-24 15:00:00' } })
    await pending
    expect(wrapper.vm.activeTab).toBe('auth')
    expect(wrapper.vm.fullTokenDialogVisible).toBe(true)
    expect(wrapper.vm.fullToken).toMatchObject({ authCode: 'BASIC_MAIN', accessToken: 'temporary-value' })

    wrapper.vm.fullTokenDialogVisible = false
    await nextTick()
    expect(wrapper.vm.fullToken).toBeNull()
    wrapper.unmount()
  })

  test('Token 列表和撤销操作都绑定当前鉴权', async () => {
    const wrapper = await mountDialog()
    projectApi.listProjectAuthTokens.mockResolvedValue({
      data: { records: [{ id: 21, tokenCode: 'TOKEN_A', status: 1 }], total: 1 }
    })
    projectApi.revokeProjectAuthToken.mockResolvedValue({ code: 200 })

    await wrapper.vm.openTokens({ id: 11, authCode: 'BASIC_MAIN' })
    await wrapper.vm.revokeToken({ id: 21 })

    expect(projectApi.listProjectAuthTokens).toHaveBeenCalledWith(7, 11, expect.objectContaining({ pageNum: 1 }))
    expect(projectApi.revokeProjectAuthToken).toHaveBeenCalledWith(7, 11, 21)
    wrapper.unmount()
  })
})
