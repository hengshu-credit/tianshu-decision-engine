const { expect } = require('@playwright/test')

async function openRuleCaseTools(page) {
  await page.getByRole('tab', { name: '测试用例', exact: true }).click()
  await page.getByRole('button', { name: '当前规则用例', exact: true }).click()
}

async function returnToRuleTest(page) {
  await page.getByRole('dialog').filter({ has: page.getByRole('button', { name: '查看回归结果' }) }).getByRole('button', { name: '关闭', exact: true }).click()
  await page.getByRole('tab', { name: '单笔测试', exact: true }).click()
}

// 按本次申请编号操作，不能使用第一条待审记录。
async function reviewProductionRun(page, decision = '通过') {
  const button = (name, area = page) => area.getByRole('button', { name, exact: true })
  const execute = button('执行测试')
  await expect(execute).toBeDisabled()
  await button('提交审批').click()
  const submit = page.getByRole('dialog', { name: '确认提交生产测试审批', exact: true })
  await expect(submit).toContainText('计费')
  const pending = page.waitForResponse(response => new URL(response.url()).pathname === '/api/rule/test-runs/submit')
  await button('确认提交', submit).click()
  const response = await pending
  expect(response.request().url()).toContain('confirmed=true')
  const task = (await response.json()).data
  expect(task.status).toBe('PENDING')
  await expect(page.locator('.run-status')).toContainText(task.id)
  await expect(execute).toBeDisabled()
  const nav = page.getByRole('navigation', { name: '主导航' })
  await button('审批管理', nav).click()
  await page.getByRole('tab', { name: '生产测试审批', exact: true }).click()
  const row = page.getByRole('row').filter({ hasText: task.id })
  await button('查看', row).click()
  const details = page.getByRole('dialog', { name: '生产测试审批详情', exact: true })
  await expect(details).toContainText('申请输入')
  await details.getByRole('textbox', { name: '审批意见' }).fill('测试申请核对' + decision)
  await button(decision, details).click()
  await button('确认' + decision, page.locator('.el-message-box:visible')).click()
  await expect(details).toBeHidden()
  await expect(row).toHaveCount(0)
  await button('规则测试', nav).click()
  await button('测试记录').click()
  const own = page.getByRole('dialog', { name: '测试记录', exact: true })
  const origin = own.getByRole('row').filter({ hasText: task.id })
  await expect(origin).toContainText(decision === '通过' ? '已通过' : '已驳回')
  await button('查看', origin).click()
  await button('载入测试', page.getByRole('dialog', { name: '测试记录详情', exact: true })).click()
  await expect(own).toBeHidden()
  await expect(page.locator('.run-status')).toContainText(task.id)
  if (decision === '通过') await button('刷新状态').click()
  if (decision === '通过') await expect(execute).toBeEnabled()
  else {
    await expect(page.locator('.run-status')).toContainText('已驳回')
    await expect(execute).toBeDisabled()
  }
  return task
}

async function confirmProductionRun(page) {
  await page.getByRole('button', { name: '执行测试', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '确认执行生产测试', exact: true })
  await expect(dialog).toContainText('计费')
  const execution = page.waitForResponse(response => response.url().endsWith('/test-runs/execute') && response.request().method() === 'POST')
  await dialog.getByRole('button', { name: '确认执行', exact: true }).click()
  const response = await execution
  expect(response.request().postDataJSON()).toMatchObject({ confirmed: true, request: { mode: 'PRODUCTION' } })
  return (await response.json()).data
}

module.exports = { openRuleCaseTools, returnToRuleTest, reviewProductionRun, confirmProductionRun }
