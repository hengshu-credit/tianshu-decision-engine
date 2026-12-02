const { randomBytes } = require('node:crypto')
const { test, expect } = require('@playwright/test')
const { approve, submitRow } = require('./support/optimizationLive.cjs')

const base = process.env.E2E_BASE_URL
test.use({ actionTimeout: 20000, screenshot: 'off', trace: 'off' })

const button = (panel, name) => panel.getByRole('button', { name, exact: true })
const dialog = (page, name) => page.getByRole('dialog', { name, exact: true })
const field = (form, label) => form.locator('.el-form-item').filter({ has: form.page().locator('.el-form-item__label', { hasText: new RegExp('^' + label + '$') }) })
const fillField = (form, label, value) => field(form, label).locator('input').fill(value)
const row = (panel, text) => panel.getByRole('row').filter({ hasText: text })
const secret = () => 'Ae1!' + randomBytes(24).toString('hex')

async function login(page, username, password) {
  await page.goto(base + '/#/project')
  await page.locator('input[autocomplete=username]').fill(username)
  await page.locator('input[autocomplete=current-password]').fill(password)
  await page.locator('button[type=submit]').click()
  await expect(page.locator('.layout-sidebar')).toBeVisible({ timeout: 20000 })
  await page.goto(base + '/#/project')
}

async function publishProject(page, code, name) {
  await page.goto(base + '/#/project')
  await button(page, '新建项目').click()
  const form = dialog(page, '新建项目')
  await fillField(form, '项目编码', code)
  await fillField(form, '项目名称', name)
  await button(form, '确定').click()
  await expect(form).toBeHidden()
  await submitRow(page, name)
  await approve(page, name)
}

async function selectOption(page, form, label, option) {
  const fieldItem = field(form, label)
  await fieldItem.locator('.el-select__wrapper').click()
  const combo = fieldItem.getByRole('combobox')
  const listId = await combo.getAttribute('aria-controls')
  await page.locator('#' + listId).getByRole('option', { name: option, exact: true }).click()
  if (await combo.getAttribute('aria-expanded') === 'true') await combo.press('Escape')
}

async function setEffect(form, code, effect) {
  const permission = form.getByRole('row').filter({ has: form.page().getByText(code, { exact: true }) })
  await permission.locator('.el-radio-button').filter({ hasText: effect }).click()
}

async function createAuth(page, panel, code, name, institution = false) {
  await button(panel, '新增鉴权').click()
  const form = dialog(page, '新增鉴权')
  if (institution) await fillField(form, '新机构名称', '验收机构' + code)
  await fillField(form, '鉴权编码', code)
  await fillField(form, '显示名称', name)
  await selectOption(page, form, '鉴权方式', 'API Key')
  const saved = page.waitForResponse(response => response.request().method() === 'POST' &&
    (institution ? response.url().endsWith('/institution-auth') : /\/project\/\d+\/auth$/.test(response.url())))
  await button(form, '保存').click()
  const result = await saved
  expect(result.ok()).toBe(true)
  const body = await result.json()
  expect(body.code).toBe('000000')
  await expect(form).toBeHidden()
  await expect(row(panel, code)).toBeVisible()
  return new URL(result.url()).pathname + '/' + body.data.id
}

async function assertDenied(page, path, { project = false, canEdit = false } = {}) {
  const operations = [
    ['GET', '/full'], ['POST', '/regenerate'], ['DELETE', '']
  ]
  if (!canEdit) operations.push(['PUT', ''])
  if (project) operations.push(['POST', '/tokens'])
  for (const [method, suffix] of operations) {
    const result = await page.evaluate(async ({ method, endpoint }) => {
      const response = await fetch(endpoint, {
        method, headers: { 'Content-Type': 'application/json' },
        body: method === 'PUT' ? JSON.stringify({ authName: '禁止修改' }) : undefined
      })
      return { status: response.status, code: (await response.json()).code }
    }, { method, endpoint: path + suffix })
    expect(result, method + ' ' + path + suffix).toEqual({ status: 403, code: '301002' })
  }
}

async function deleteAuth(page, panel, code) {
  const target = row(panel, code)
  await button(target, '删除').click()
  await button(dialog(page, '删除鉴权'), '确定').click()
  await expect(target).toHaveCount(0)
}

test('隔离实例跨账户验证全局、指定项目与鉴权增改独立授权', async ({ page, browser }) => {
  test.skip(!base || !process.env.E2E_ISOLATED_ACCOUNT_GRANTS, '显式指定隔离实例后执行')
  test.setTimeout(300000)
  const suffix = Date.now().toString()
  const projectCode = 'GrantA' + suffix
  const projectName = '授权项目' + suffix
  const otherName = '范围外项目' + suffix
  const account = 'reader' + suffix
  const password = secret()
  const admin = process.env.E2E_USERNAME
  const adminPassword = process.env.E2E_PASSWORD
  const option = projectName + ' (' + projectCode + ')'
  const errors = []
  page.on('pageerror', error => errors.push(error.message))

  await test.step('首次初始化超管并通过两个项目的发布审批', async () => {
    await page.goto(base + '/#/register')
    const initialize = button(page, '创建超级管理员')
    const initialized = page.getByText('系统已初始化', { exact: true })
    await expect(initialize.or(initialized)).toBeVisible()
    if (await initialize.isVisible()) {
      await page.locator('input[autocomplete=username]').fill(admin)
      await page.getByPlaceholder('请输入显示名称').fill('验收管理员')
      await page.getByPlaceholder('至少8位').fill(adminPassword)
      await page.getByPlaceholder('再次输入密码').fill(adminPassword)
      await initialize.click()
      await expect(page.getByText('超级管理员已创建')).toBeVisible()
    }
    await login(page, admin, adminPassword)
    await publishProject(page, projectCode, projectName)
    await publishProject(page, 'GrantB' + suffix, otherName)
  })
  await test.step('通过账户页面创建普通账户，限定项目并授予独立操作', async () => {
    await page.goto(base + '/#/account')
    await button(page, '新增账户').click()
    const create = dialog(page, '新增账户')
    await fillField(create, '用户名', account)
    await fillField(create, '显示名称', '专项验收' + suffix)
    await fillField(create, '初始密码', password)
    await create.getByText('指定项目', { exact: true }).click()
    await selectOption(page, create, '可访问项目', option)
    await create.getByText('不可访问', { exact: true }).click()
    await button(create, '保存').click()
    await expect(create).toBeHidden()
    await button(row(page, account), '权限调整').click()
    const adjust = dialog(page, '账户权限调整')
    for (const code of ['project:view', 'institution-auth:view', 'institution-auth:create']) await setEffect(adjust, code, '允许')
    await selectOption(page, adjust, '配置权限范围', option)
    for (const code of ['project-auth:view', 'project-auth:create']) await setEffect(adjust, code, '允许')
    await button(adjust, '保存调整').click()
    await expect(adjust).toBeHidden()
  })

  const context = await browser.newContext()
  const ordinary = await context.newPage()
  ordinary.on('pageerror', error => errors.push(error.message))
  const authCode = 'Auth' + suffix
  let projectAuthPath
  try {
    await test.step('普通账户仅能在授权项目新增鉴权，不能编辑、删除或访问全局', async () => {
      await login(ordinary, account, password)
      const project = row(ordinary, projectName)
      await expect(project).toBeVisible()
      await expect(row(ordinary, otherName)).toHaveCount(0)
      await expect(button(ordinary, '全局项目鉴权')).toHaveCount(0)
      await expect(button(project, '编辑')).toBeHidden()
      await button(project, '鉴权').click()
      const auth = dialog(ordinary, '项目调用鉴权')
      projectAuthPath = await createAuth(ordinary, auth, authCode, '项目调用方' + suffix)
      await assertDenied(ordinary, projectAuthPath, { project: true })
      await expect(button(row(auth, authCode), '编辑')).toBeHidden()
      await expect(button(row(auth, authCode), '删除')).toBeHidden()
    })
    await test.step('管理员撤销项目新增、授予修改，并开放全局内容', async () => {
      await button(row(page, account), '权限调整').click()
      const adjust = dialog(page, '账户权限调整')
      await adjust.getByText('可编辑', { exact: true }).click()
      await selectOption(page, adjust, '配置权限范围', option)
      await setEffect(adjust, 'project-auth:create', '拒绝')
      await setEffect(adjust, 'project-auth:edit', '允许')
      await button(adjust, '保存调整').click()
      await expect(adjust).toBeHidden()
    })
    await test.step('重新登录后只能修改既有项目鉴权，同时可独立新增全局鉴权', async () => {
      await ordinary.reload()
      await expect(ordinary).toHaveURL(/#\/login/)
      await login(ordinary, account, password)
      await button(row(ordinary, projectName), '鉴权').click()
      const auth = dialog(ordinary, '项目调用鉴权')
      await expect(button(auth, '新增鉴权')).toBeHidden()
      await button(row(auth, authCode), '编辑').click()
      const edit = dialog(ordinary, '编辑鉴权')
      await fillField(edit, '显示名称', '修改后的调用方' + suffix)
      await button(edit, '保存').click()
      await expect(edit).toBeHidden()
      await expect(row(auth, authCode)).toContainText('修改后的调用方' + suffix)
      await assertDenied(ordinary, projectAuthPath, { project: true, canEdit: true })
      await expect(button(row(auth, authCode), '删除')).toBeHidden()
      await auth.locator('.el-dialog__headerbtn').first().click()
      await button(ordinary, '全局项目鉴权').click()
      const global = dialog(ordinary, '全局项目鉴权')
      const path = await createAuth(ordinary, global, 'Global' + suffix, '全局调用方' + suffix, true)
      await assertDenied(ordinary, path)
      await expect(button(row(global, 'Global' + suffix), '编辑')).toBeHidden()
      await expect(button(row(global, 'Global' + suffix), '删除')).toBeHidden()
    })
    await test.step('授予独立删除和特殊操作，普通账户执行后重新登录复核', async () => {
      await button(row(page, account), '权限调整').click()
      const adjust = dialog(page, '账户权限调整')
      await setEffect(adjust, 'institution-auth:delete', '允许')
      await selectOption(page, adjust, '配置权限范围', option)
      for (const code of ['project-auth:delete', 'project-auth:reveal', 'project-auth:rotate', 'project-auth:issue']) {
        await setEffect(adjust, code, '允许')
      }
      await button(adjust, '保存调整').click()
      await expect(adjust).toBeHidden()
      await ordinary.reload()
      await expect(ordinary).toHaveURL(/#\/login/)
      await login(ordinary, account, password)
      await button(row(ordinary, projectName), '鉴权').click()
      const auth = dialog(ordinary, '项目调用鉴权')
      const target = row(auth, authCode)
      await button(target, '完整值').click()
      const full = dialog(ordinary, '完整鉴权值')
      // 只核对有值及轮换前后发生变化，不输出凭据或写入测试报告。
      const original = await full.locator('.secret-row').last().locator('code').innerText()
      expect(Boolean(original && original !== '—')).toBe(true)
      await button(full, '关闭').click()
      await button(target, '重置密钥').click()
      await button(dialog(ordinary, '重置鉴权密钥'), '确定').click()
      await expect(full).toBeVisible()
      const rotated = await full.locator('.secret-row').last().locator('code').innerText()
      expect(Boolean(rotated && rotated !== '—' && rotated !== original)).toBe(true)
      await button(full, '关闭').click()
      await button(target, '生成临时 Token').click()
      const issued = dialog(ordinary, '完整临时 Token')
      await expect(issued).toBeVisible()
      expect(Boolean(await issued.locator('.token-code-block code').textContent())).toBe(true)
      await button(issued, '关闭').click()
      await deleteAuth(ordinary, auth, authCode)
      await auth.locator('.el-dialog__headerbtn').first().click()
      await button(ordinary, '全局项目鉴权').click()
      const global = dialog(ordinary, '全局项目鉴权')
      await deleteAuth(ordinary, global, 'Global' + suffix)

      const fresh = await browser.newContext()
      try {
        const check = await fresh.newPage()
        await login(check, account, password)
        const projectList = check.waitForResponse(response => /\/project\/\d+\/auth$/.test(response.url()) && response.request().method() === 'GET')
        await button(row(check, projectName), '鉴权').click()
        const projectAuths = await (await projectList).json()
        expect(projectAuths.code).toBe('000000')
        expect(projectAuths.data.some(item => item.authCode === authCode)).toBe(false)
        const projectPanel = dialog(check, '项目调用鉴权')
        await expect(projectPanel).toBeVisible()
        await expect(row(projectPanel, authCode)).toHaveCount(0)
        await projectPanel.locator('.el-dialog__headerbtn').first().click()
        const list = check.waitForResponse(response => response.url().endsWith('/institution-auth') && response.request().method() === 'GET')
        await button(check, '全局项目鉴权').click()
        const refreshed = await (await list).json()
        expect(refreshed.code).toBe('000000')
        expect(refreshed.data.some(item => item.authCode === 'Global' + suffix)).toBe(false)
        await expect(row(dialog(check, '全局项目鉴权'), 'Global' + suffix)).toHaveCount(0)
      } finally { await fresh.close() }
    })
    expect(errors).toEqual([])
  } finally {
    await context.close()
  }
})
