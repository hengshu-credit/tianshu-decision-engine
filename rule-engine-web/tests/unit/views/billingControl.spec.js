import { describe, expect, test, vi } from 'vitest'
import { shallowMount, flushPromises } from '@test-utils'
import { canReadWallet, canPreviewStatement } from '@/security/billingPermissions'
import { cell } from '@/views/billing/controlColumns'
import { accountSnapshot, recipientGroups, deliveryAddresses, initialPolicyTarget, commonFields, coveredProducts, catalogRows, productFields, policyTarget, prepareSnapshot, statementRequest, orderFilters, newPlan, productKey, canAccess } from '@/views/billing/billingControl'
import { mailbox, recipientList } from '@/views/billing/recipients'
import { bucket, parseFreq } from '@/views/billing/periods'
import { parseBillingControl } from '@/utils/metadataResponse'

const id = '9223372036854775806'
const account = { id, code: 'A', name: '账户', projectId: 3 }
const product = { productType: 'RULE', id: 5, projectId: 3, code: 'R', name: '准入', fields: [{ refType: 'VARIABLE', id, name: '客户编号' }] }
const plan = { ...newPlan(), id: 11, code: 'P', name: '阶梯', projectId: 3, tiers: [{ end: null, price: '0.3' }] }
const catalog = { accounts: [account], projects: [{ id: 3 }], products: [product, { ...product, productType: 'EXPERIMENT' }, { ...product, projectId: 4 }], plans: [plan], policies: [{ scope: 3, id: 12, projectId: 3, productType: 'RULE', apiId: 5, planId: 11 }] }

describe('客户账单配置与报表', () => {
  test('调整计价方案时复核已绑定的百分比策略，六位小数舍入边界和全免优惠分开处理', () => {
    const policy = { ...catalog.policies[0], scope: 0, authId: id, priceMode: 'percent', percent: 49 }
    const pricing = { ...catalog, policies: [policy] }
    const changed = { ...plan, method: 'period', stages: [{ dates: ['2026-01-01', '2026-01-02'], price: '0.000001' }],
      timed: true, discountDates: ['2026-01-01', '2026-01-02'], timedPrice: '0' }
    expect(() => prepareSnapshot(changed, pricing)).toThrow('折后基础单价')
    policy.percent = 50
    expect(prepareSnapshot(changed, pricing).timedPrice).toBe('0')
  })
  test('真实项目、产品类别和 ID 共同定位，实验与规则同 ID 不会串用', () => {
    expect(productFields(catalog.products).map(f => f.value)).toEqual(['VARIABLE:' + id])
    expect(canAccess(account, 4)).toBe(false)
    expect(catalogRows('pricing', catalog, { authId: id }).map(r => [r.productType, r.planId])).toEqual([['RULE', 11], ['EXPERIMENT', undefined]])
    expect(policyTarget(0, account, 3, productKey(product))).toEqual({ scope: 0, authId: id, projectId: 3, productType: 'RULE', apiId: '5' })
    expect(policyTarget(2, account, 4, productKey(product))).toEqual({ scope: 2, authId: id, projectId: 3, productType: null, apiId: null })
  })
  test('长 ID 与金额保留原文精度，日期重叠和阶梯倒序不能保存', () => {
    expect(parseBillingControl('{"id":9223372036854775806,"amount":123456789012345.123456}')).toEqual({ id, amount: '123456789012345.123456' })
    expect(() => prepareSnapshot({ ...plan, method: 'period', stages: [{ dates: ['2026-01-01','2026-02-01'], price: '1' }, { dates: ['2026-02-01','2026-02-02'], price: '0.1' }] }, catalog)).toThrow('重叠')
    expect(() => prepareSnapshot({ ...plan, method: 'tiered', tiers: [3, 2, null].map(end => ({ end, price: '0.1' })) }, catalog)).toThrow('递增')
    expect(() => prepareSnapshot({ ...plan, first: 'people', identity: '客户编号' }, catalog)).toThrow('识别字段')
    expect(prepareSnapshot({ ...plan, first: 'people', identity: 'VARIABLE:' + id, firstPrice: '0' }, catalog).firstPrice).toBe('0')
  })
  test('禁止全局账户默认绑定项目方案，保留零上限和原始权限', () => {
    const rule = { ...catalog.policies[0], kind: 'POLICY', name: '接口', code: 'S', settlement: 'prepaid', calls: 0 }
    const global = { ...account,projectId: 0 }
    expect(() => prepareSnapshot({ ...rule, ...policyTarget(2, global, 3, '') }, { ...catalog,accounts: [global] })).toThrow('方案')
    expect(prepareSnapshot({ ...rule, ...policyTarget(2,account,4,'') }, catalog)).toMatchObject({ projectId:3, planId:11 })
    expect(prepareSnapshot(rule, catalog)).toMatchObject({ calls: 0, paid: null, people: null })
    const draft = { kind: 'ACCOUNT', authId: id, projectId: 3, code: 'A', name: '账户', recipients: ['甲 <a@example.org>'], warn: '0', restricted: true, grants: [] }
    expect(prepareSnapshot(draft, catalog)).toMatchObject({ authId: id, recipients: ['a@example.org'], grants: [] })
  })
  test('账单下钻带明示范围，发送不携带临时检索或订单清单', () => {
    const row = { authId: id, projectId: 3, productType: 'RULE', apiId: 5, settlement: 'prepaid', start: '2026-01-01 00:00:00', until: '2026-02-01 00:00:00', billNo: 'BD-1', freq: 'MS' }
    const filters = { planId: 11, keyword: '旧关键词', orderIds: [1] }
    const orders = orderFilters(row, filters)
    expect(orders).toMatchObject({ authId: id, planId: 11, billNo: 'BD-1', range: [row.start,row.until], product: productKey(product) })
    expect(orders).not.toHaveProperty('orderIds')
    expect(statementRequest(row, filters)).toEqual({ authId: id, projectId: 3, apiId: 5, productType: 'RULE', start: row.start, until: row.until, freq: 'MS', settlement: 'prepaid', planId: 11 })
  })
  test('按北京时间预览双周，拒绝错误配置，收件人按地址去重并保留错误项', () => {
    expect(bucket('2026-12-16 12:00', parseFreq('2W-SUN'))).toEqual({ start: '2026-12-07 00:00', until: '2026-12-21 00:00' })
    expect(() => parseFreq('0D')).toThrow()
    expect(recipientList(['甲 <a@example.org>；A@EXAMPLE.ORG，bad'])).toEqual(['甲 <a@example.org>', 'bad'])
    expect(mailbox('bad').valid).toBe(false)
  })
})

describe('充值审批隔离', () => {
  test('复核人需要独立的充值权限，申请人不能复核自己的凭证', async () => {
    const { setCurrentUser, clearCurrentUser } = await import('@/security/permissionState')
    const { approvalActions } = await import('@/views/approval/approvalActions')
    const request = { resourceType: 'BILLING_POLICY', projectId: 3, action: 'CREATE', status: 'PENDING',
      submittedSnapshotJson: JSON.stringify({ kind: 'FUND', projectId: 3 }), applicant: 'maker' }
    function review(username, permissions) {
      setCurrentUser({ username, permissions: ['approval:approve','billing:view','billing:approve',...permissions] })
      return approvalActions(request).map(a => a.key)
    }
    try {
      expect(review('checker',[])).toEqual([])
      expect(review('maker',['billing:fund'])).toEqual([])
      expect(review('checker',['billing:fund'])).toEqual(['approve','reject'])
      expect(review('checker',['billing:fund'])).not.toContain('submit')
    } finally { clearCurrentUser() }
  })
})

describe('账户、产品与允许范围', () => {
  test('选择第二个账户时必须从其可用项目选产品，不可错用首个账户', () => {
    const other = { id: '55', projectId: 4 }
    const c = { ...catalog, accounts: [account,other] }
    expect(initialPolicyTarget(c,{authId:55})).toEqual({ scope:0, projectId:4, productType:'RULE', apiId:'5', authId:'55' })
    expect(() => initialPolicyTarget(c,{authId:55,projectId:3})).toThrow('无权访问')
    expect(() => initialPolicyTarget(c,{authId:55,product:productKey(product)})).toThrow('不匹配')
    expect(() => initialPolicyTarget(c,{authId:99})).toThrow('不可用')
    expect(initialPolicyTarget({...c,products:[]},{authId:55})).toMatchObject({authId:'55',projectId:4,apiId:null})
  })
  test('方案可用于有兼容字段的单个产品，跨产品范围和后续改价均须检查交集', () => {
    const pair = [
      { ...product, outputs:[{ refType:'MODEL', id:1 }] },
      { ...product, productType:'EXPERIMENT', fields:[{ refType:'DATA_FIELD', id }], outputs:[{ refType:'VARIABLE', id:1 }] },
    ]
    const scope = { kind:'POLICY', id: 1, name:'默认价', code:'M', planId:11, ...policyTarget(2,account,3,'') }
    const flagPlan = { ...plan, standard:'api', apiKey:'MODEL:1' }
    const c = { ...catalog, products:pair, plans:[flagPlan], policies:[scope] }
    expect(commonFields(coveredProducts(scope,c))).toEqual([])
    expect(() => prepareSnapshot(scope,c)).toThrow('计费标记')
    expect(() => prepareSnapshot(flagPlan,c)).toThrow('计费标记')
    expect(() => prepareSnapshot({ ...plan, standard:'hit', hitKey:'MODEL:1' },c)).toThrow('查得标记')
    expect(() => prepareSnapshot({ ...scope, planId:null, people:0, personKey:'VARIABLE:' + id },c)).toThrow('限额人数')
    expect(() => prepareSnapshot({ ...plan, first:'people', identity:'VARIABLE:' + id },c)).toThrow('人员识别字段')
    const one = { ...scope, ...policyTarget(0,account,3,productKey(product)), people:20, personKey:'VARIABLE:' + id }
    expect(prepareSnapshot(one,c)).toMatchObject({ planId:11, people:20 })
  })
  test('上层停用或窗口关闭不能被单个价格命中掩盖，未统计人数保留口径', () => {
    const c = { ...catalog, policies:[
      { ...catalog.policies[0],enabled:true },
      { scope:4, id:13, projectId:3, enabled:false },
      { scope:1, id:14, authId:id, projectId:3, enabled:true, period:['1999-01-01','1999-01-03'] },
    ] }
    expect(catalogRows('pricing',c,{product:productKey(product)})[0]).toMatchObject({
      planId:11, enabled:false, enabledLabel:'账户项目不在服务期、项目标准已停用',
    })
    expect(cell({peopleLabel:'仅已识别 2 人',people:2},'people')).toBe('仅已识别 2 人')
    expect(cell({peopleLabel:'未统计',people:null},'people')).toBe('未统计')
    expect(cell({people:null},'people')).toBe('—')
  })
  test('受限项目不可试算全局钱包，禁止全局只读角色发信', async () => {
    const { setCurrentUser, clearCurrentUser } = await import('@/security/permissionState')
    const permissions = ['billing:view','billing:send','project-auth:view','institution-auth:view','account:cross-record-view']
    const global = { ...account, projectId:0 }
    try {
      setCurrentUser({username:'auditor',permissions,projectAccessMode:'SELECTED',projectIds:[3]})
      expect(canReadWallet(account)).toBe(true)
      expect(canReadWallet(global)).toBe(false)
      expect(canPreviewStatement(global,3)).toBe(false)
      setCurrentUser({username:'auditor',permissions,globalEditable:false})
      expect(canPreviewStatement(global,0)).toBe(false)
      expect(canPreviewStatement(account,3)).toBe(true)
      setCurrentUser({username:'auditor',permissions,globalEditable:true})
      expect(canPreviewStatement(global,0)).toBe(true)
    } finally { clearCurrentUser() }
  })
  test('保存中和首次预检失败后，策略范围均动态锁定', async () => {
    const Strategy = (await import('@/views/billing/StrategyWorkspace.vue')).default
    const view = shallowMount(Strategy,{props:{catalog,modelValue: { ...policyTarget(0,account,3,productKey(product)) },busy:false,locked:false}})
    try {
      expect(view.vm.targetLocked).toBe(false)
      await view.setProps({busy:true})
      expect(view.vm.targetLocked).toBe(true)
      await view.setProps({busy:false,locked:true})
      expect(view.vm.targetLocked).toBe(true)
      view.vm.selectTarget()
      expect(view.emitted('update:modelValue')).toBeUndefined()
    } finally { view.unmount() }
  })
  test('客户计费编辑沿用工作区和浏览器未保存保护，关闭后恢复切换', async () => {
    const BillingList = (await import('@/views/billing/BillingList.vue')).default
    const view = shallowMount(BillingList)
    try {
      await flushPromises()
      view.vm.setControlEditing(true)
      expect(view.vm.configurationHasUnsavedChanges).toBe(false)
      view.vm.setControlState({busy:false,dirty:true})
      expect(view.vm.configurationHasUnsavedChanges).toBe(true)
      const event = new Event('beforeunload',{cancelable:true})
      window.dispatchEvent(event)
      expect(event.defaultPrevented).toBe(true)
      view.vm.setControlEditing(false)
      expect(view.vm.configurationHasUnsavedChanges).toBe(false)
      expect(view.vm.beforeTabLeave('record','pricing')).toBe(true)
      const after = new Event('beforeunload',{cancelable:true})
      window.dispatchEvent(after)
      expect(after.defaultPrevented).toBe(false)
    } finally {view.unmount()}
  }, 15000)
})

describe('客户计费页面边界', () => {
  test('表格只为具备正式 ID 的方案创建版本入口，空行不访问版本组件', async () => {
    const api = await import('@/api/billingControl')
    const BillingControl = (await import('@/views/billing/BillingControl.vue')).default
    const load = vi.spyOn(api,'loadBillingCatalog').mockResolvedValue({data:{...catalog}})
    const wrapper = shallowMount(BillingControl,{
      props:{section:'plans'},
      global:{stubs:{
        'el-table-column': { props:['label'],template:'<div v-if="label === \'操作\'"><slot :row="{}" /><slot :row="{ id: 11 }" /></div>' },
      }},
    })
    try {
      await flushPromises()
      const versions = wrapper.findAllComponents({name:'ResourceVersionManager'})
      expect(versions.map(v => v.props('resourceId'))).toEqual([11])
    } finally { wrapper.unmount(); load.mockRestore() }
  })
  test('旧计费项试算只展示服务端说明，不展示费用或全免', async () => {
    const api = await import('@/api/billingControl')
    const Trial = (await import('@/views/billing/ChargeTrial.vue')).default
    const preview = vi.spyOn(api,'previewCharge').mockResolvedValue({data:{status:'LEGACY',reason:'沿用原有计费项'}})
    const wrapper = shallowMount(Trial,{props:{canFund:()=>false},global:{stubs:{
      'el-alert':{props:['title'],template:'<div role="alert">{{title}}</div>'},
    }}})
    try {
      wrapper.vm.open({authId:id,apiId:5,productType:'RULE',projectId:3})
      await flushPromises()
      expect(wrapper.get('[role="alert"]').text()).toBe('沿用原有计费项')
    } finally {wrapper.unmount();preview.mockRestore()}
  })
})

describe('账单主送与抄送', () => {
  test('账户地址可以全部留空，配置抄送时必须有主送，历史账户兼容空抄送', () => {
    const empty = accountSnapshot(account)
    expect(prepareSnapshot(empty,catalog)).toMatchObject({ recipients:[],cc:[] })
    expect(() => prepareSnapshot({ ...empty,cc:['finance@example.org'] },catalog)).toThrow('至少一位收件人')
    expect(() => deliveryAddresses(empty,empty)).toThrow('至少一位收件人')
    const legacy = { recipients:['operator@example.org'] }
    expect(deliveryAddresses(legacy,legacy)).toEqual({ ...legacy,cc:[] })
  })
  test('邮箱去重忽略大小写并跨栏处理，主送优先，错误地址不丢失', () => {
    const draft = { ...accountSnapshot(account), recipients:['运营 <a@example.org>'], cc:['A@example.org, 主管 <boss@example.org>；BOSS@example.org'] }
    expect(recipientGroups(draft)).toEqual({ recipients:['运营 <a@example.org>'], cc:['主管 <boss@example.org>'] })
    expect(prepareSnapshot(draft,catalog)).toMatchObject({ recipients:['a@example.org'],cc:['boss@example.org'] })
    expect(() => prepareSnapshot({...draft,cc:['bad']},catalog)).toThrow('邮箱格式不正确')
  })
  test('允许在已审批地址间切换角色，主送和抄送都不能增加未获审批的邮箱', () => {
    const approved = { recipients:['a@example.org'],cc:['boss@example.org'] }
    expect(deliveryAddresses({ recipients:['BOSS@example.org'], cc:['a@example.org'] },approved))
      .toEqual({ recipients:['BOSS@example.org'], cc:['a@example.org'] })
    for (const key of ['recipients','cc']) {
      expect(() => deliveryAddresses({...approved,[key]:['outside@example.org']},approved)).toThrow('已审批')
    }
    expect(approved).toEqual({ recipients:['a@example.org'],cc:['boss@example.org'] })
  })
  test('主抄送合并按去重后地址数量限制为 50', () => {
    const cc = Array.from({length:50},(_,i)=>'u'+i+'@example.org')
    expect(deliveryAddresses({recipients:[cc[0]],cc}).cc).toHaveLength(49)
    expect(() => deliveryAddresses({recipients:['other@example.org'],cc})).toThrow('最多 50 位')
  })
  test('标签支持回车和批量粘贴，移动后不会让同一地址同时处于两栏', async () => {
    const RecipientField = (await import('@/views/billing/RecipientField.vue')).default
    const view = shallowMount(RecipientField,{props:{
      modelValue:['a@example.org'],cc:[],
      'onUpdate:modelValue':value=>view.setProps({modelValue:value}),
      'onUpdate:cc':value=>view.setProps({cc:value}),
    }})
    try {
      const cc = view.get('input[aria-label="抄送"]')
      await cc.trigger('paste',{clipboardData:{getData:()=> 'A@example.org；b@example.org\nB@example.org'}})
      await flushPromises()
      expect(view.vm.commit()).toEqual({recipients:['a@example.org'],cc:['b@example.org']})
      await cc.setValue('c@example.org')
      await cc.trigger('keydown',{key:'Enter'})
      await flushPromises()
      await view.get('[aria-label="移至收件人 b@example.org"]').trigger('click')
      await flushPromises()
      expect(view.vm.commit()).toEqual({recipients:['a@example.org','b@example.org'],cc:['c@example.org']})
    } finally {view.unmount()}
  })
})

test.each([[],['b@example.org']].map(cc=>({cc})))('邮件预览确认后才将已审批列表发送至后端 $cc',async ({cc})=>{
  const api = await import('@/api/billingControl')
  const Email = (await import('@/views/billing/BillEmail.vue')).default
  const defaults = { recipients:['a@example.org'],cc }
  const approval = { ...defaults, digest:'snapshot-1',requestId:'request-1', subject:'客户账单', contentBase64:'QQ==', sheets:[], preview:{} }
  const preview = vi.spyOn(api,'previewStatement').mockResolvedValue({data:approval})
  const send = vi.spyOn(api,'sendStatement').mockResolvedValue({data:{sent:1+cc.length, cc:cc.length}})
  const view = shallowMount(Email,{global:{stubs:{
    RecipientField:false,
    'el-dialog':{template:'<div><slot /><slot name="footer" /></div>'},
    'el-button':{template:'<button><slot /></button>'},
  }}})
  try {
    await view.vm.open({authId:id,projectId:3,billNo:'BD-X'},{})
    await flushPromises()
    const action=()=>view.findAll('.footer-buttons button').at(-1)
    await action().trigger('click')
    expect(send).not.toHaveBeenCalled()
    expect(action().text()).toBe(cc.length?'确认群发':'确认')
    if (cc.length) {
      expect(view.get('[role="status"]').text()).toContain('可看到彼此的邮箱地址')
      await view.get('[aria-label="移至收件人 b@example.org"]').trigger('click')
      expect(action().text()).toBe('发送')
      await view.get('[aria-label="移至抄送 b@example.org"]').trigger('click')
      await action().trigger('click')
      expect(send).not.toHaveBeenCalled()
    }
    await action().trigger('click')
    await flushPromises()
    expect(send).toHaveBeenCalledTimes(1)
    expect(send).toHaveBeenCalledWith(expect.objectContaining({authId:id, ...defaults, digest:approval.digest, requestId:approval.requestId}))
  } finally { view.unmount(); preview.mockRestore(); send.mockRestore() }
})
