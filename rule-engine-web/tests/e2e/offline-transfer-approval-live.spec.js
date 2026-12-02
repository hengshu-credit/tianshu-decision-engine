const path = require('node:path')
const { createHash, randomBytes } = require('node:crypto')
const { readFile } = require('node:fs/promises')
const { test, expect } = require('@playwright/test')
const { login, submitRow, approve } = require('./support/optimizationLive.cjs')

test.use({ actionTimeout: 15000, screenshot: 'off', trace: 'off' })
const base = process.env.E2E_BASE_URL
const button = (within, name) => within.getByRole('button', { name, exact: true })
const dialog = (page, name) => page.getByRole('dialog', { name, exact: true })

async function createSourceProject(page, code, name) {
  await button(page, '新建项目').click()
  const form = dialog(page, '新建项目')
  await form.getByRole('textbox', { name: '项目编码' }).fill(code)
  await form.getByRole('textbox', { name: '项目名称' }).fill(name)
  await button(form, '确定').click()
  await expect(form).toBeHidden()
  await submitRow(page, name)
  await approve(page, name)
}

async function exportProject(page, code, filename) {
  await page.goto(base + '/#/transfer')
  await page.locator('.root-type').click()
  await page.getByRole('option', { name: '项目', exact: true }).click()
  await page.getByRole('combobox', { name: '第 1 项导出资源' }).fill(code)
  await page.getByRole('option').filter({ hasText: '(' + code + ')' }).first().click()
  const download = page.waitForEvent('download')
  await button(page, '生成并下载配置包').click()
  await (await download).saveAs(filename)
}

async function submitArchive(page, filename, targetCode) {
  await page.goto(base + '/#/transfer')
  await page.getByRole('tab', { name: '配置迁移', exact: true }).click()
  await page.locator('input[type=file]').setInputFiles(filename)
  if (!await page.getByRole('checkbox', { name: '导入时新建项目' }).isChecked()) {
    await page.getByText('导入时新建项目', { exact: true }).click()
  }
  await page.getByPlaceholder('新项目编码（可覆盖源编码）').fill(targetCode)
  await page.getByPlaceholder('新项目名称（可覆盖源名称）').fill(targetCode)
  await button(page, '预览冲突').click()
  const review = dialog(page, '核对导入资源')
  const submit = review.getByRole('button', { name: /提交迁移审批/ })
  await expect(submit).toBeEnabled()
  const submitted = page.waitForRequest(r => r.method() === 'POST' && r.url().endsWith('/transfer/tasks')
    && r.postDataJSON().operation === 'PLAN_SUBMIT')
  await submit.click()
  const ticket = await submitted
  const taskId = ticket.postDataJSON().taskId
  const completed = await page.waitForResponse(async r => {
    if (!r.url().endsWith('/transfer/tasks/' + taskId) && !r.url().includes('/transfer/tasks/' + taskId + '?')) return false
    return ['SUCCESS', 'FAILED'].includes((await r.json()).data?.status)
  }, { timeout: 30000 })
  const { data: task } = await completed.json()
  expect(task.status, task.result?.message).toBe('SUCCESS')
  expect(task.result).toMatchObject({ applied: false, planStatus: 'PENDING' })
  await expect(button(page, '查看送审清单')).toBeVisible()
  return String(task.result.approvalRequestId)
}

// 显式查询，以服务端返回及页面显示共同确认实际生产状态。
async function expectTargetProject(page, code, present) {
  await page.goto(base + '/#/project')
  await expect(button(page, '查询')).toBeVisible()
  const loaded = page.waitForResponse(r => new URL(r.url()).pathname === '/api/rule/project/list' && r.ok())
  await button(page, '查询').click()
  const rows = (await (await loaded).json()).data.records
  expect(rows.some(row => row.projectCode === code)).toBe(present)
  const cell = page.getByRole('cell', { name: code, exact: true }).first()
  if (present) await expect(cell).toBeVisible()
  else await expect(cell).toHaveCount(0)
}

async function createImporter(page, name, password) {
  await page.goto(base + '/#/account')
  await button(page, '新增账户').click()
  const form = dialog(page, '新增账户')
  for (const [label, value] of [['用户名', name], ['显示名称', name], ['初始密码', password]]) {
    await form.locator('.el-form-item').filter({ has: page.locator('.el-form-item__label', { hasText: new RegExp('^' + label + '$') }) }).locator('input').fill(value)
  }
  await button(form, '保存').click()
  await expect(form).toBeHidden()
  await button(page.getByRole('row').filter({ hasText: name }), '权限调整').click()
  const grant = dialog(page, '账户权限调整')
  for (const code of ['transfer:import', 'project:view', 'project:create', 'project:upload', 'project:submit', 'approval:submit']) {
    const row = grant.getByRole('row').filter({ has: page.getByText(code, { exact: true }) })
    await row.locator('.el-radio-button').filter({ hasText: '允许' }).click()
  }
  await button(grant, '保存调整').click()
  await expect(grant).toBeHidden()
}

test('整包审批前不写入生产，驳回可重看原包，另一次批准后才创建项目', async ({ page, browser }, info) => {
  test.skip(!base || !process.env.E2E_ISOLATED_TRANSFER_APPROVAL, '显式指定独立验收库后执行')
  test.setTimeout(180000)
  const suffix = Date.now().toString()
  const source = 'Src' + suffix
  const target = 'Dst' + suffix
  const file = info.outputPath('production-' + suffix + '.zip')
  await page.goto(base + '/#/register')
  const init = button(page, '创建超级管理员')
  await expect(init.or(page.getByText('系统已初始化', { exact: true }))).toBeVisible()
  if (await init.isVisible()) {
    await page.locator('input[autocomplete=username]').fill(process.env.E2E_USERNAME)
    await page.getByPlaceholder('请输入显示名称').fill('迁移验收')
    await page.getByPlaceholder('至少8位').fill(process.env.E2E_PASSWORD)
    await page.getByPlaceholder('再次输入密码').fill(process.env.E2E_PASSWORD)
    await init.click()
    await expect(page.getByText('超级管理员已创建')).toBeVisible()
  }
  await login(page, '/project')
  await createSourceProject(page, source, '来源' + suffix)
  await exportProject(page, source, file)
  const bytes = await readFile(file)
  const digest = createHash('sha256').update(bytes).digest('hex')

  const username = 'importer' + suffix
  const password = 'Ab!2' + randomBytes(20).toString('hex')
  await createImporter(page, username, password)
  const operatorContext = await browser.newContext()
  try {
    const operator = await operatorContext.newPage()
    await operator.goto(base + '/#/transfer')
    await operator.locator('input[autocomplete=username]').fill(username)
    await operator.locator('input[autocomplete=current-password]').fill(password)
    await operator.locator('button[type=submit]').click()
    await expect(operator.locator('.layout-sidebar')).toBeVisible()
    const first = await submitArchive(operator, file, target)
    await expect(operator.getByRole('button', { name: /查看审批申请/ })).toHaveCount(0)
    await expectTargetProject(page, target, false)
    await page.goto(base + '/#/approval/' + first)
    await button(page, '驳回').click()
    const reject = dialog(page, '驳回申请')
    const reason = '验收：本次不允许导入'
    await reject.getByRole('textbox').fill(reason)
    await button(reject, '确认').click()
    await expect(reject).toBeHidden()
    await operator.goto(base + '/#/transfer')
    await operator.getByRole('tab', { name: '迁移日志' }).click()
    await operator.getByText('我提交的导入包', { exact: true }).click()
    const record = operator.getByRole('row').filter({ hasText: path.basename(file) }).first()
    await expect(record).toContainText(/驳回|退回/)
    const detail = operator.waitForResponse(r => /\/api\/rule\/transfer\/plans\/\d+$/.test(new URL(r.url()).pathname))
    await record.getByRole('button', { name: /查看/ }).click()
    const rejected = (await (await detail).json()).data
    expect(rejected.planStatus).toBe('REJECTED')
    expect(rejected.packageDigest).toBe(digest)
    expect(Number(rejected.packageSize)).toBe(bytes.length)
    expect(rejected.packageName).toBe(path.basename(file))
    expect(JSON.stringify(rejected.packageEntries)).toContain(source)
    await expect(operator.getByText(reason, { exact: false }).last()).toBeVisible()
    await dialog(operator, '迁移申请详情').getByRole('button', { name: /关闭/ }).first().click()
    await expect(dialog(operator, '迁移申请详情')).toBeHidden()
    await expectTargetProject(page, target, false)

    const second = await submitArchive(operator, file, target)
    expect(second).not.toBe(first)
    await page.goto(base + '/#/approval/' + second)
    await button(page, '通过并生效').click()
    await button(dialog(page, '通过并立即生效'), '确认').click()
    await expect(dialog(page, '通过并立即生效')).toBeHidden()
    await page.goto(base + '/#/approval/' + second)
    await expect(page.locator('.plan-receipt')).toContainText('执行完成', { timeout: 30000 })
    await expectTargetProject(page, target, true)
  } finally { await operatorContext.close() }
})
