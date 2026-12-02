const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')

async function setup(page, permissions, accountRows = [{ id: 10, username: 'target', displayName: '目标账户', status: 1, roleIds: [2], roleCodes: [], projectIds: [1] }], options = {}) {
  const saved = []
  const profile = { username: 'demo', displayName: '演示账户', email: '', registrationStatus: 'ACTIVE' }
  const fixtures = new Map([
    ['/api/auth/console/config', { loginEnabled: true }],
    ['/api/auth/console/me', { userId: 9, username: 'demo', permissionVersion: 1, permissions }],
    ['/api/auth/console/preferences/theme', null],
    ['POST /api/rule/console/activity', null],
    ['/api/auth/console/profile', profile],
    ['PUT /api/auth/console/profile', ({ request }) => ({ ...profile, ...request.postDataJSON() })],
    ['POST /api/auth/console/password/change', ({ request }) => { saved.push(request.postDataJSON()); return null }],
    ['/api/rule/console/accounts', accountRows],
    ['POST /api/rule/console/accounts', ({ request }) => { saved.push(request.postDataJSON()); return request.postDataJSON() }],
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

test('角色只配置迁移导出和导入，覆盖已有版本开关依赖导入', async ({ page }) => {
  const transferCatalog = ['view', 'export', 'import', 'overwrite'].map((action, index) => ({
    permissionGroup: '离线迁移', permissionCode: 'transfer:' + action,
    permissionName: ['浏览迁移记录', '导出', '导入', '允许覆盖已有版本'][index]
  }))
  const state = await setup(page, ['role:view', 'role:manage'], undefined, { catalog: transferCatalog, roles })
  await page.goto(state.origin + '/#/account')
  await page.getByRole('button', { name: '配置权限' }).click()
  const panel = page.getByRole('dialog', { name: '配置角色' })
  await expect(panel.getByText('浏览迁移记录')).toHaveCount(0)
  const overwrite = panel.getByRole('switch', { name: '允许覆盖已有版本' })
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导出', { exact: true }).click()
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导入', { exact: true }).click()
  await panel.locator('.el-switch').filter({ has: page.getByRole('switch', { name: '允许覆盖已有版本' }) }).click()
  await expect(overwrite).toBeChecked()
  await panel.getByText('导入', { exact: true }).click()
  await expect(overwrite).toHaveCount(0)
  await panel.getByText('导入', { exact: true }).click()
  await panel.getByRole('button', { name: '保存角色' }).click()
  await expect(panel).toBeHidden()
  expect(state.saved[0].permissionCodes).toEqual(['database:view', 'transfer:export', 'transfer:import'])
  state.assertClean()
})
