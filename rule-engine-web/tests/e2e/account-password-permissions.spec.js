const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')

async function setup(page, permissions, accountRows = [{ id: 10, username: 'target', displayName: '目标账户', status: 1, roleIds: [2], roleCodes: [], projectIds: [1] }], options = {}) {
  const saved = []
  const profile = { username: 'demo', displayName: '演示账户', email: '', registrationStatus: 'ACTIVE', ...options.profile }
  const fixtures = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 9, username: 'demo', permissionVersion: 1, permissions }],
    ['/api/auth/console/preferences/theme', null],
    ['POST /api/rule/console/activity', null],
    ['/api/auth/console/profile', profile],
    ['PUT /api/auth/console/profile', ({ request }) => ({ ...profile, ...request.postDataJSON() })],
    ['POST /api/auth/console/password/change', ({ request }) => { saved.push(request.postDataJSON()); return null }],
    ['/api/rule/console/accounts', accountRows],
    ['POST /api/rule/console/accounts', ({ request }) => {
      const data = request.postDataJSON()
      saved.push(data)
      const row = accountRows.find(account => account.id === data.id)
      if (row && data.sftpAuthMode) row.sftpAuthMode = data.sftpAuthMode
      return { id: data.id }
    }],
    ['PUT /api/rule/console/accounts/10/password', ({ request }) => { saved.push(request.postDataJSON()); return null }],
    ...(options.routes || []),
    ['/api/rule/console/roles', options.roles || []],
    ['/api/rule/console/permissions', options.catalog || []],
    ['PUT /api/rule/console/accounts/10/permissions', ({ request }) => {
      const payload = request.postDataJSON()
      Object.assign(accountRows[0], payload)
      saved.push(payload)
      return null
    }],
    ['POST /api/rule/console/roles', ({ request }) => { saved.push(request.postDataJSON()); return null }],
    ['/api/rule/console/accounts/project-options', [
      { id: 1, projectCode: 'A', projectName: '甲项目' }, { id: 2, projectCode: 'B', projectName: '乙项目' }
    ]],
  ])
  const origin = process.env.E2E_DEV_URL || 'http://tianshu.local'
  const checks = await installDistRoutes(page, { apiData: fixtures, origin, liveStatic: Boolean(process.env.E2E_DEV_URL) })
  return { ...checks, saved, origin }
}

test('demo 无本人改密权限时不可见密码表单，但仍能保存个人资料', async ({ page }) => {
  const state = await setup(page, ['rule:view'])
  await page.goto(`${state.origin}/#/account/profile`)
  await expect(page.getByText('当前账户无修改本人密码权限，请联系管理员。')).toBeVisible()
  await expect(page.getByRole('button', { name: '修改密码', exact: true })).toHaveCount(0)
  await expect(page.locator('input[type="password"]')).toHaveCount(0)
  const field = page.locator('.el-form-item').filter({ hasText: '显示名称' }).locator('input')
  await field.fill('演示账户资料')
  await page.getByRole('button', { name: '保存资料', exact: true }).click()
  await expect(field).toHaveValue('演示账户资料')
  expect(state.requests.some(item => item.url.endsWith('/password/change'))).toBe(false)
  state.assertClean()
})

test('独立授予本人改密后可填写旧密码并提交，成功返回登录页', async ({ page }) => {
  const state = await setup(page, ['account:password-change'])
  await page.goto(`${state.origin}/#/account/profile`)
  for (const [label, value] of [['当前密码', 'OldPass123!'], ['新密码', 'ChangedPass123!'], ['确认新密码', 'ChangedPass123!']]) {
    await page.locator('.el-form-item').filter({ has: page.locator('.el-form-item__label', { hasText: new RegExp(`^${label}$`) }) }).locator('input').fill(value)
  }
  await page.getByRole('button', { name: '修改密码', exact: true }).click()
  await expect(page).toHaveURL(/#\/login/)
  expect(state.saved).toEqual([{ currentPassword: 'OldPass123!', password: 'ChangedPass123!', confirmPassword: 'ChangedPass123!' }])
  state.assertClean()
})

test('仅管理账户不能通过编辑表单重置密码或调整授权', async ({ page }) => {
  const state = await setup(page, ['account:manage'])
  await page.goto(`${state.origin}/#/account`)
  await expect(page.getByRole('button', { name: '重置密码', exact: true })).not.toBeVisible()
  await expect(page.getByRole('button', { name: '权限调整', exact: true })).not.toBeVisible()
  await page.getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '编辑账户' })
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('input[type="password"]')).toHaveCount(0)
  await expect(dialog.getByText('项目范围', { exact: true })).toHaveCount(0)
  await dialog.locator('.el-form-item').filter({ hasText: '显示名称' }).locator('input').fill('更新资料')
  await dialog.getByRole('button', { name: '保存', exact: true }).click()
  await expect(dialog).not.toBeVisible()
  expect(state.saved).toEqual([{ id: 10, username: 'target', displayName: '更新资料', email: '', status: 1 }])
  state.assertClean()
})

test('超级管理员隐藏权限调整和停用操作', async ({ page }) => {
  const state = await setup(page, ['account:manage', 'account:role-assign'], [
    { id: 10, username: 'root', displayName: '超级管理员', status: 1, roleIds: [1], roleCodes: ['SUPER_ADMIN'], projectIds: [] }
  ])
  await page.goto(`${state.origin}/#/account`)
  const row = page.getByRole('row').filter({ hasText: '超级管理员' })
  await expect(row.getByRole('button', { name: '权限调整', exact: true })).toHaveCount(0)
  await expect(row.getByRole('button', { name: '停用', exact: true })).toHaveCount(0)
  await expect(row.getByRole('button', { name: '编辑', exact: true })).toBeVisible()
  await row.getByRole('button', { name: '编辑', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '编辑账户' })
  await expect(dialog.getByText('项目范围', { exact: true })).toHaveCount(0)
  await expect(dialog.getByText('角色', { exact: true })).toHaveCount(0)
  state.assertClean()
})

const catalog = [
  { permissionGroup: '数据库管理', permissionCode: 'database:view', permissionName: '查看数据库' },
  { permissionGroup: '数据库管理', permissionCode: 'database:create', permissionName: '新增数据库' },
  { permissionGroup: '全局项目鉴权', permissionCode: 'institution-auth:delete', permissionName: '删除全局鉴权' }
]
const roles = [{ id: 2, roleCode: 'READER', roleName: '数据查看员', status: 1, permissionCodes: ['database:view'] }]

async function choose(page, dialog, label, name) {
  await dialog.locator('.el-select__wrapper').filter({ has: page.getByRole('combobox', { name: label, exact: true }) }).click()
  const listId = await dialog.getByRole('combobox', { name: label, exact: true }).getAttribute('aria-controls')
  await page.locator('#' + listId).getByRole('option', { name, exact: true }).click()
}

test('SFTP 账户在编辑中开通独立密码，管理员重置可改为同步', async ({ page }) => {
  const row = { id: 10, username: 'target', displayName: '目标账户', status: 1 }
  const state = await setup(page, ['account:manage', 'account:password-reset', 'system:sftp-accounts'], [row])
  await page.goto(state.origin + '/#/account')
  await page.getByRole('button', { name: '编辑', exact: true }).click()
  const edit = page.getByRole('dialog', { name: '编辑账户' })
  await choose(page, edit, 'SFTP 上传账户', '开通 SFTP 登录')
  await expect(edit.getByText('跟随控制台密码', { exact: true })).toBeVisible()
  await choose(page, edit, 'SFTP 认证方式', '独立 SFTP 密码')
  await edit.getByPlaceholder('输入独立 SFTP 密码').fill('SftpInitial123!')
  await edit.getByRole('button', { name: '保存', exact: true }).click()
  await expect(edit).toBeHidden()
  expect(state.saved[0]).toMatchObject({ sftpAuthMode: 'INDEPENDENT_PASSWORD', sftpPassword: 'SftpInitial123!' })
  expect(state.saved[0]).not.toHaveProperty('sftpPasswordAction')
  await page.getByRole('button', { name: '确定', exact: true }).click()
  await page.getByRole('button', { name: '重置密码', exact: true }).click()
  const reset = page.getByRole('dialog', { name: '重置密码' })
  await reset.getByLabel('新密码', { exact: true }).fill('ConsoleReset123!')
  await expect(reset.getByText('保留当前 SFTP 密码', { exact: true })).toBeVisible()
  await choose(page, reset, 'SFTP 登录密码', '同步新的控制台密码')
  await reset.getByRole('button', { name: '确认重置' }).click()
  await expect(reset).toBeHidden()
  expect(state.saved[1]).toEqual({ password: 'ConsoleReset123!', sftpPasswordAction: 'FOLLOW' })
  state.assertClean()
})

test('本人改密可保留原 SFTP 密码', async ({ page }) => {
  const state = await setup(page, ['account:password-change'], [], { profile: { sftpAuthMode: 'CONSOLE_PASSWORD' } })
  await page.goto(state.origin + '/#/account/profile')
  for (const [label, value] of [['当前密码', 'OldPass123!'], ['新密码', 'ChangedPass123!'], ['确认新密码', 'ChangedPass123!']]) {
    await page.getByLabel(label, { exact: true }).fill(value)
  }
  await expect(page.locator('.profile-grid').getByText('同步新的控制台密码', { exact: true })).toBeVisible()
  await choose(page, page.locator('.profile-grid'), 'SFTP 登录密码', '保留当前 SFTP 密码')
  await page.getByRole('button', { name: '修改密码', exact: true }).click()
  await expect(page).toHaveURL(/#\/login/)
  expect(state.saved[0].sftpPasswordAction).toBe('KEEP')
  expect(state.saved[0]).not.toHaveProperty('sftpPassword')
  state.assertClean()
})

for (const emergency of [true, false]) test(`${emergency ? '超管恢复' : '邮件找回'}验证恢复凭证后可单独设置 SFTP 密码`, async ({ page }) => {
  const changes = [], lookup = []
  const state = await setup(page, [], [], { routes: [
    ['POST /api/auth/console/password-recovery/options', ({ request }) => {
      lookup.push(request.postDataJSON())
      return { sftpAuthMode: 'INDEPENDENT_PASSWORD' }
    }],
    ['POST /api/auth/console/' + (emergency ? 'emergency-password-reset' : 'password-recovery/confirm'), ({ request }) => {
      changes.push(request.postDataJSON())
      return null
    }],
  ] })
  await page.goto(state.origin + (emergency ? '/#/admin-recovery' : '/#/password-reset?token=test-mail-token'))
  if (emergency) {
    await page.getByLabel('一次性恢复码').fill('test-recovery-code')
    await page.getByLabel('新的超级管理员用户名').fill('new-admin')
  }
  await page.getByLabel('新密码', { exact: true }).fill('ConsoleReset123!')
  await page.getByLabel(emergency ? '确认新密码' : '确认密码', { exact: true }).fill('ConsoleReset123!')
  await expect(page.locator('.auth-form').getByText('保留当前 SFTP 密码', { exact: true })).toBeVisible()
  expect(lookup).toEqual([emergency ? { recoveryKey: 'test-recovery-code' } : { token: 'test-mail-token' }])
  await choose(page, page.locator('.auth-form'), 'SFTP 登录密码', '单独设置 SFTP 密码')
  await page.getByLabel('新的 SFTP 密码').fill('SftpReset123!')
  await page.getByRole('button', { name: emergency ? '重置超级管理员账号和密码' : '确认修改密码' }).click()
  await expect.poll(() => changes.length).toBe(1)
  expect(changes[0]).toMatchObject({ password: 'ConsoleReset123!', sftpPasswordAction: 'INDEPENDENT', sftpPassword: 'SftpReset123!' })
  state.assertClean()
})

test('配置指定项目批量授权后预览项目与全局，保存再打开保留授权', async ({ page }) => {
  const state = await setup(page, ['account:role-assign'], undefined, { catalog, roles })
  await page.goto(`${state.origin}/#/account`)
  const adjust = page.getByRole('button', { name: '权限调整', exact: true })
  await adjust.click()
  const dialog = page.getByRole('dialog', { name: '账户权限调整' })
  await dialog.getByText('不可访问', { exact: true }).click()
  await dialog.getByText('指定项目', { exact: true }).click()
  const projects = dialog.locator('.el-form-item').filter({ has: page.getByText('可访问项目', { exact: true }) }).getByRole('combobox')
  await dialog.locator('.el-form-item').filter({ has: page.getByText('可访问项目', { exact: true }) }).locator('.el-select__wrapper').click()
  await page.getByRole('option', { name: '乙项目 (B)' }).click()
  await projects.press('Escape')
  await choose(page, dialog, '配置权限范围', '批量配置项目')
  const batch = dialog.getByRole('combobox', { name: '批量配置的项目', exact: true })
  await dialog.locator('.el-select__wrapper').filter({ has: page.getByRole('combobox', { name: '批量配置的项目', exact: true }) }).click()
  const batchList = page.locator('#' + await batch.getAttribute('aria-controls'))
  for (const project of ['甲项目 (A)', '乙项目 (B)']) await batchList.getByRole('option', { name: project }).click()
  await batch.press('Escape')
  const editPane = dialog.getByRole('tabpanel', { name: '配置授权' })
  await expect(editPane.getByText('删除全局鉴权')).toHaveCount(0)
  await choose(page, dialog, '配置权限模块', '数据库管理')
  await editPane.getByRole('row').filter({ hasText: '新增数据库' }).getByText('允许', { exact: true }).first().click()
  await dialog.getByRole('tab', { name: '实际权限预览' }).click()
  const preview = dialog.getByRole('tabpanel', { name: '实际权限预览' })
  await expect(preview.getByRole('row').filter({ hasText: '查看数据库' })).toContainText('全局不可访问')
  for (const project of ['甲项目 (A)', '乙项目 (B)']) {
    await choose(page, dialog, '预览范围', project)
    await expect(preview.getByRole('row').filter({ hasText: '新增数据库' })).toContainText('项目单独调整允许')
  }
  await dialog.getByRole('button', { name: '保存调整' }).click()
  await expect(dialog).not.toBeVisible()
  expect(state.saved).toEqual([{
    roleIds: [2], projectIds: [1, 2], projectAccessMode: 'SELECTED', globalAccessible: false, globalEditable: false,
    projectPermissionOverrides: { 1: { 'database:create': 'ALLOW' }, 2: { 'database:create': 'ALLOW' } }, permissionOverrides: {}
  }])
  await adjust.click()
  await expect(dialog.getByRole('radio', { name: '不可访问' })).toBeChecked()
  await choose(page, dialog, '配置权限范围', '乙项目 (B)')
  await expect(dialog.getByRole('row').filter({ hasText: '新增数据库' }).getByRole('radio', { name: '允许' })).toBeChecked()
  await page.setViewportSize({ width: 390, height: 844 })
  const metrics = await dialog.evaluate(element => ({
    dialog: element.getBoundingClientRect().width,
    body: element.querySelector('.el-dialog__body').clientWidth,
    scroll: element.querySelector('.el-dialog__body').scrollWidth,
    viewport: document.documentElement.clientWidth
  }))
  expect(metrics.dialog).toBeLessThanOrEqual(metrics.viewport)
  expect(metrics.scroll).toBeLessThanOrEqual(metrics.body + 1)
  state.assertClean()
})

test('按模块筛选角色权限时保留其他模块原有操作', async ({ page }) => {
  const state = await setup(page, ['role:view', 'role:manage'], undefined, { catalog, roles })
  await page.goto(`${state.origin}/#/account`)
  await page.getByRole('button', { name: '配置权限' }).click()
  const dialog = page.getByRole('dialog', { name: '配置角色' })
  await choose(page, dialog, '角色权限模块', '全局项目鉴权')
  await expect(dialog.getByRole('checkbox', { name: '查看数据库' })).toHaveCount(0)
  await dialog.getByText('删除全局鉴权', { exact: true }).click()
  await dialog.getByRole('button', { name: '保存角色' }).click()
  await expect(dialog).not.toBeVisible()
  expect(state.saved[0].permissionCodes).toEqual(['database:view', 'institution-auth:delete'])
  state.assertClean()
})

test('角色只配置迁移导出和导入，迁移后切换生产版本开关依赖导入', async ({ page }) => {
  const transferCatalog = ['view', 'export', 'import', 'overwrite'].map((action, index) => ({
    permissionGroup: '离线迁移', permissionCode: 'transfer:' + action,
    permissionName: ['浏览迁移记录', '导出', '导入', '允许迁移后切换生产版本'][index]
  }))
  const state = await setup(page, ['role:view', 'role:manage'], undefined, { catalog: transferCatalog, roles })
  await page.goto(state.origin + '/#/account')
  await page.getByRole('button', { name: '配置权限' }).click()
  const panel = page.getByRole('dialog', { name: '配置角色' })
  await expect(panel.getByText('浏览迁移记录')).toHaveCount(0)
  const overwrite = panel.getByRole('switch', { name: '允许迁移后切换生产版本' })
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导出', { exact: true }).click()
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导入', { exact: true }).click()
  await panel.locator('.el-switch').filter({ has: page.getByRole('switch', { name: '允许迁移后切换生产版本' }) }).click()
  await expect(overwrite).toBeChecked()
  await expect(panel.getByText('允许覆盖已有版本')).toHaveCount(0)
  await panel.getByText('导入', { exact: true }).click()
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导入', { exact: true }).click()
  await panel.getByRole('button', { name: '保存角色' }).click()
  await expect(panel).toBeHidden()
  expect(state.saved[0].permissionCodes).toEqual(['database:view', 'transfer:export', 'transfer:import'])
  state.assertClean()
})
