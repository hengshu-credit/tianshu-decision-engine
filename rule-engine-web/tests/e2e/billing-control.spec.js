const { expect, test } = require('@playwright/test')
const { installDistRoutes } = require('./support/distRoutes.cjs')
const { createDocsApiData } = require('./support/docsFixtures.cjs')

const authId = '9223372036854775806'
const account = { id: authId, projectId: 1, name: '账单账户', code: 'ACCOUNT_A' }
const product = { id: 5, projectId: 1, productType: 'RULE', code: 'RULE_A', name: '测试规则', openEnabled: true }
const catalog = { projects: [{ id: 1, name: '测试项目', code: 'PRJ' }], accounts: [account], products: [product], plans: [], policies: [] }
const base = '/api/rule/billing/control/'
const target = { authId, projectId: 1, productType: 'RULE', apiId: 5 }
const bill = { ...target, start: '2026-12-01 00:00:00', until: '2027-01-01 00:00:00', settlement: 'prepaid', freq: 'MS' }
function setup() {
  const data = createDocsApiData()
  data.set(base + 'catalog',catalog)
  return data
}
const tab = (page,name) => page.getByRole('tab',{ name, exact: true }).click()
const button = (page,name) => page.getByRole('button',{ name, exact: true }).click()

test('账户定价只在列表显示版本按钮，分别打开调用策略和计价方案', async ({ page }) => {
  const origin = process.env.E2E_DEV_BASE_URL || 'http://tianshu.local'
  const data = setup()
  const policy = { ...target, id: '9007199254740993', scope: 0, planId: 11, name: '项目策略', kind: 'POLICY' }
  const plan = { id: 11, projectId: 1, name: '专属计价', kind: 'PLAN', method: 'fixed', tiers: [{ price: '0.25', end: null }] }
  data.set(base + 'catalog', { ...catalog, plans: [plan], policies: [policy] })
  const opened = []
  for (const item of [policy, plan]) {
    const path = '/api/rule/resource-versions/BILLING_POLICY/' + item.id
    data.set(path, () => {
      opened.push(item.id)
      return { latestVersionId: 1, history: [{ id: 1, versionNo: 1, revisionNo: 1, snapshotJson: JSON.stringify(item) }] }
    })
    data.set(path + '/events', [])
  }
  const { assertClean } = await installDistRoutes(page, { apiData: data, origin, liveStatic: !!process.env.E2E_DEV_BASE_URL })
  await page.goto(origin + '/#/billing')
  await tab(page, '账户定价')
  const panel = page.getByRole('tabpanel', { name: '账户定价' })
  for (const name of [/调用策略.*项目策略/, /计价方案.*专属计价/]) {
    await button(panel, '版本')
    await expect(page.getByRole('dialog', { name: '定价版本' })).toHaveCount(0)
    await page.getByRole('menuitem', { name }).click()
    const drawer = page.getByRole('dialog', { name: '版本管理', exact: true })
    await expect(drawer.locator('.resource-version-manager')).toHaveAttribute('aria-busy', 'false')
    await expect(drawer.getByRole('button', { name: '版本', exact: true })).toHaveCount(0)
    await drawer.locator('.el-drawer__close-btn').click()
    await expect(drawer).toBeHidden()
  }
  expect(opened).toEqual([policy.id, plan.id])
  assertClean()
})

test('账户定价切换鉴权账户后清除已不可用的产品筛选', async ({ page }) => {
  const data = setup()
  data.set(base + 'catalog', {
    ...catalog,
    projects: [...catalog.projects, { id: 2, code: 'OTHER', name: '另一个项目' }],
    accounts: [account, { id: 32, projectId: 2, name: '第二账户', code: 'ACCOUNT_B' }],
    products: [product, { ...product, id: 6, projectId: 2, code: 'RULE_B' }],
  })
  const { assertClean } = await installDistRoutes(page, { apiData: data })
  await page.goto('http://tianshu.local/index.html#/billing')
  await tab(page, '账户定价')
  const panel = page.getByRole('tabpanel', { name: '账户定价' })
  const filter = label => panel.locator('.el-form-item').filter({ hasText: label }).locator('.el-select')
  await filter('规则或实验').click()
  await page.getByRole('option', { name: /RULE_A/ }).click()
  await filter('鉴权账户').click()
  await page.getByRole('option', { name: /ACCOUNT_B/ }).click()
  await expect(filter('规则或实验')).toContainText('全部产品')
  await button(panel, '查询')
  await expect(panel.locator('.el-table__body')).toContainText('RULE_B')
  await expect(panel.locator('.el-table__body')).not.toContainText('RULE_A')
  assertClean()
})

test('账单管理复用治理草稿与审批，试算使用当前行的长 ID', async ({ page }) => {
  const data = setup()
  let payload,preview,submission
  data.set('POST /api/rule/governance/drafts', ({request}) => {
    payload = request.postDataJSON()
    return { id: 66, snapshotDigest: 'snapshot-66' }
  })
  data.set('POST /api/rule/governance/requests/66/preflight', { valid: true })
  data.set('POST /api/rule/governance/requests/66/submit', ({request}) => {
    submission = request.postDataJSON()
    return { id: 66, status: 'PENDING' }
  })
  data.set('POST ' + base + 'preview', ({request}) => {
    preview = request.postDataJSON()
    return { status: 'BLOCKED', reason: '未配置价格', fee: '0', blocked: true }
  })
  const { assertClean } = await installDistRoutes(page, { apiData:data })
  await page.goto('http://tianshu.local/index.html#/billing')
  await tab(page,'账户定价')
  await button(page,'试算')
  await expect(page.getByRole('dialog')).toContainText('未配置价格')
  expect(preview).toMatchObject({ ...target, channel: 'SYNC' })
  await page.getByRole('dialog').getByRole('button',{ name:'关闭',exact:true }).click()
  await tab(page,'计价方案')
  await button(page,'新建方案')
  const dialog = page.getByRole('dialog',{ name:'新建计价方案' })
  await dialog.getByPlaceholder('请输入唯一方案编码').fill('P_A')
  await dialog.getByPlaceholder('请输入方案名称').fill('客户方案')
  await dialog.getByPlaceholder('元，最多六位小数').fill('0.300001')
  await dialog.getByRole('button',{ name:'提交审批' }).click()
  await expect(dialog).toBeHidden()
  expect(payload).toMatchObject({ resourceType:'BILLING_POLICY', action:'CREATE', projectId:0 })
  expect(JSON.parse(payload.snapshotJson)).toMatchObject({ kind:'PLAN', code:'P_A', tiers:[{ price:'0.300001', end:null }] })
  expect(submission.expectedSnapshotDigest).toBe('snapshot-66')
  await tab(page,'调用策略')
  await button(page,'配置调用策略')
  await page.getByPlaceholder('请输入唯一策略编码').fill('S_1')
  await page.getByPlaceholder('请输入策略名称').fill('月限额')
  await page.locator('.strategy-page').getByRole('button',{name:'保存草稿'}).click()
  await expect(page.locator('.strategy-page')).toHaveCount(0)
  expect(JSON.parse(payload.snapshotJson)).toMatchObject({ kind:'POLICY', authId:null, apiId:'5', productType:'RULE', scope:3 })
  assertClean()
})

test('筛选汇总、只读预览、按已核准收件人二次确认并下钻账期', async ({ page }) => {
  const data = setup()
  let orders,preview,sent
  data.set(base+'summary',{ total:1, records:[{ ...bill, billNo:'BD-A', total:'0.300001', authName:account.name, lines:[] }] })
  data.set(base+'orders',({url}) => {
    orders = Object.fromEntries(url.searchParams)
    return { total:0,records:[] }
  })
  data.set('POST '+base+'statement/preview',({request}) => {
    preview = request.postDataJSON()
    return { contentBase64:'QQ==', name:'账单.xlsx', sheets:[{name:'日账单明细'}], recipients:['a@example.org'], cc:['b@example.org'], requestId:'mail-id', digest:'digest', subject:'结算账单', preview:{title:'结算账单',recipient:'测试客户'} }
  })
  data.set('POST '+base+'statement/send',({request}) => {
    sent = request.postDataJSON()
    return { sent: 2, cc: 1 }
  })
  const { assertClean } = await installDistRoutes(page, { apiData:data })
  await page.goto('http://tianshu.local/index.html#/billing')
  await tab(page,'计费汇总')
  const source = page.getByRole('tabpanel',{name:'计费汇总'}).locator('.uiue-filter-toolbar .billing-source-filter')
  await expect(source).toContainText('客户计费汇总')
  await expect(source).toHaveClass(/is-required/)
  await source.hover()
  await expect(source.locator('.el-select__clear')).toHaveCount(0)
  await source.locator('.el-select__wrapper').click()
  await page.getByRole('option',{name:'历史计费与成本'}).click()
  await expect(source).toContainText('历史计费与成本')
  await source.locator('.el-select__wrapper').click()
  await page.getByRole('option',{name:'客户计费汇总'}).click()
  await expect(source).toContainText('客户计费汇总')
  await button(page,'预览')
  const dialog = page.getByRole('dialog',{ name:'账单邮件预览' })
  await expect(dialog).toContainText('测试客户')
  expect(preview).toEqual(bill)
  await expect(dialog).toContainText('发件人、收件人和抄送人可看到彼此的邮箱地址')
  await button(dialog,'发送')
  await expect(dialog).toContainText('抄送 1 位 · b@example.org')
  await button(dialog,'移至收件人 b@example.org')
  await expect(dialog).toContainText('未设置抄送时逐个发送')
  await button(dialog,'移至抄送 a@example.org')
  await expect(dialog.getByRole('button',{ name:'确认群发' })).toHaveCount(0)
  const copy = dialog.getByRole('textbox',{ name:'抄送',exact:true })
  await copy.fill('outside@example.org')
  await copy.press('Enter')
  await button(dialog,'发送')
  await expect(page.getByText('收件人和抄送均须使用该账户已审批的账单邮箱',{ exact:true })).toBeVisible()
  await button(dialog,'删除 outside@example.org')
  await button(dialog,'发送')
  await expect(dialog).toContainText('请确认向 1 位收件人')
  expect(sent).toBeUndefined()
  await expect(dialog).toContainText('抄送 1 位 · a@example.org')
  await button(dialog,'确认群发')
  await expect(dialog).toBeHidden()
  expect(sent).toMatchObject({ ...bill, digest:'digest', requestId:'mail-id', recipients:['b@example.org'], cc:['a@example.org'] })
  await button(page,'明细')
  await expect.poll(() => orders).toMatchObject({ authId, projectId:'1', productType:'RULE', apiId:'5', beginTime:bill.start, endTime:bill.until, billNo:'BD-A' })
  expect(orders).not.toHaveProperty('orderIds')
  assertClean()
})

test('未发布开放契约时只能授权同步与下单', async ({page}) => {
  const data = setup()
  data.set(base + 'catalog', { ...catalog, products: [{ ...product, openEnabled: false }] })
  const { assertClean } = await installDistRoutes(page, { apiData:data })
  await page.goto('http://tianshu.local/index.html#/billing?authId=' + authId)
  await button(page,'授权')
  const dialog = page.getByRole('dialog',{ name:'账户授权' })
  await dialog.getByText('仅允许清单',{exact:true}).click()
  await expect(dialog.getByText('同步与下单',{exact:true})).toBeVisible()
  await expect(dialog.getByText('OpenAPI',{exact:true})).toHaveCount(0)
  assertClean()
})

test('到账前只保存申请，凭据授权精确区分入口与项目，窄屏可编辑', async ({page}) => {
  const data = setup()
  const drafts = []
  data.set('POST /api/rule/governance/drafts',({request}) => {
    drafts.push(JSON.parse(request.postDataJSON().snapshotJson))
    return { id: drafts.length, snapshotDigest: 'saved' }
  })
  const { assertClean } = await installDistRoutes(page,{ apiData:data })
  await page.goto('http://tianshu.local/index.html#/billing?authId=' + authId)
  await expect(page.getByRole('tab',{ name:'鉴权账户' })).toHaveAttribute('aria-selected','true')
  await button(page,'授权')
  const dialog = page.getByRole('dialog',{ name:'账户授权' })
  await dialog.getByText('仅允许清单',{exact:true}).click()
  await dialog.getByText('OpenAPI',{exact:true}).click()
  const email = dialog.getByRole('textbox',{ name:'收件人' })
  await email.fill('运营 <operator@example.org>；operator@example.org，audit@example.org')
  await email.press('Enter')
  await expect(dialog).toContainText('2 位收件人')
  const copy = dialog.getByRole('textbox',{ name:'抄送',exact:true })
  await copy.fill('AUDIT@example.org，出纳 <cashier@example.org>；cashier@example.org')
  await copy.press('Enter')
  await expect(dialog).toContainText('1 位抄送')
  await page.setViewportSize({width: 480,height:840})
  const overflows = element => element.scrollWidth > element.clientWidth + 2
  expect(await dialog.evaluate(overflows)).toBe(false)
  await button(dialog,'保存草稿')
  await expect(dialog).toBeHidden()
  expect(drafts[0]).toMatchObject({ kind:'ACCOUNT', projectId:1, authId, restricted:true,
    grants:[{ projectId:1, productType:'RULE',apiId:5,channels:['OPEN'] }], recipients:['operator@example.org','audit@example.org'], cc:['cashier@example.org'] })
  await page.setViewportSize({width:1280,height:840})
  await tab(page,'账户定价')
  await button(page,'充值')
  const fund = page.getByRole('dialog',{name:'充值'})
  await fund.getByLabel('充值金额（元）').fill('500.000001')
  await fund.getByLabel('收款凭证').fill('FUND-327')
  await button(fund,'保存草稿')
  await expect(fund).toBeHidden()
  expect(drafts[1]).toMatchObject({kind:'FUND',projectId:1,authId,planId:null,ref:'FUND-327',sum:'500.000001'})
  assertClean()
})

test('项目方案绑定保持作用对象，切换范围恢复输入并只送当前草稿', async ({ page }) => {
  const data = setup()
  const plan = { kind:'PLAN',id:11,projectId:1,code:'PLAN_A',name:'审批定价',version:2,method:'fixed',standard:'query',tiers:[{ end:null,price:'0.22' }],first:'none' }
  data.set(base+'catalog',{...catalog,plans:[plan]})
  let draft
  data.set('POST /api/rule/governance/drafts',({request}) => {
    draft = JSON.parse(request.postDataJSON().snapshotJson)
    return { id: 77, snapshotDigest:'draft-77' }
  })
  const {assertClean} = await installDistRoutes(page,{apiData:data})
  await page.goto('http://tianshu.local/index.html#/billing')
  await tab(page,'计价方案')
  await button(page,'绑定')
  const editor = page.locator('.strategy-page')
  await expect(editor).toContainText('审批定价')
  await editor.getByPlaceholder('请输入唯一策略编码').fill('POLICY')
  await editor.getByPlaceholder('请输入策略名称').fill('账户专属定价')
  const scope = editor.locator('.el-select__wrapper').filter({has: editor.page().getByRole('combobox',{name:'作用范围'})})
  await scope.click()
  await page.getByRole('option',{name:'账户默认'}).click()
  await expect(editor.getByPlaceholder('请输入唯一策略编码')).toHaveValue('')
  await expect(editor).toContainText('审批定价')
  await expect(editor.getByText('按比例折扣',{exact:true})).toBeVisible()
  await scope.click()
  await page.getByRole('option',{name:'账户接口'}).click()
  await expect(editor.getByPlaceholder('请输入唯一策略编码')).toHaveValue('POLICY')
  await editor.getByText('专属单价',{exact:true}).click()
  await editor.getByPlaceholder('保留折扣，替代基础单价').fill('0.123456')
  await page.setViewportSize({width:480,height:840})
  expect(await editor.evaluate(e => e.scrollWidth - e.clientWidth)).toBeLessThanOrEqual(2)
  await button(editor,'保存草稿')
  await expect(editor).toHaveCount(0)
  expect(draft).toMatchObject({projectId:1,scope:0,authId,apiId:'5',planId:11,planVersion:2,priceMode:'custom',contractPrice:'0.123456'})
  assertClean()
})
