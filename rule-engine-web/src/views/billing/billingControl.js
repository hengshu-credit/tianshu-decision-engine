import { mailbox, recipientError, recipientList } from './recipients'
import { billingToday } from './periods'

export const scopes = ['账户接口', '账户项目', '账户默认', '接口标准', '项目标准']
export const standards = { hit: '查得', query: '查询', api: '按接口计费条件' }
export const standardHelp = {
  hit: '未指定标记时，执行成功且结果非空视为查得。指定标记后，按返回字段判断。',
  query: '请求发出即计费，包括未查得和发出后失败。调用前被拦截不计费。',
  api: '按返回的计费标记判断。请绑定含该输出字段的接口。',
}
export const settlements = { inherit: '沿用上级', prepaid: '预充值', postpaid: '后付费' }
export const pricingTypes = { fixed: '固定价格', tiered: '阶梯定价', period: '阶段性价格' }
export const tierBases = { calls: '查询笔数', paid: '计费笔数' }
export const firstTypes = { none: '不启用', calls: '前 N 笔查询', hits: '前 N 笔查得', people: '前 N 人' }
export const metrics = { calls: '调用次数', paid: '计费次数', people: '查询人数' }
export const channels = { SYNC: '同步与下单', OPEN: 'OpenAPI', EXPERIMENT: '实验' }
export const orderStatus = { CANCELLED: '未执行已取消', PENDING: '待结算', CHARGED: '已扣款', DUE: '后付应收', FREE: '免费', UNBILLED: '未计费', BLOCKED: '被拦截' }
export const same = (a,b) => String(a ?? '') === String(b ?? '')
export const isGlobal = id => same(id, 0)
export const byId = (rows,id) => rows.find(r => same(r.id,id))
export const fullName = item => item ? [item.code,item.name].filter(Boolean).join(' · ') || '#' + item.id : '—'
export const productName = p => (p.productType === 'EXPERIMENT' ? '实验 · ' : '规则 · ') + fullName(p)
export const productKey = p => [p.projectId, p.productType, p.apiId ?? p.id].join(':')
export const canAccess = (a,id) => !!a && (same(a.projectId,id) || isGlobal(a.projectId) && (a.allProjects || a.accessProjectIds?.some(pid => same(pid,id))))
export const canUseProduct = (account,product) => canAccess(account,product.projectId)
  && !(product.linked && isGlobal(account.projectId))
export const productChannels = product => product.productType === 'EXPERIMENT' ? ['EXPERIMENT']
  : product.openEnabled ? ['SYNC','OPEN'] : ['SYNC']
export const allowedPlan = (p,id) => !!p && (isGlobal(p.projectId) || same(p.projectId,id))
export const copy = item => JSON.parse(JSON.stringify(item))
export const newPlan = () => ({
  kind: 'PLAN', projectId: 0, code: '', name: '', method: 'fixed', basis: 'calls', standard: 'query',
  tiers: [{ end: null, price: '' }], stages: [], timed: false, timedPrice: '0', discountDates: [],
  first: 'none', limit: 1, identity: '', firstPrice: '0', hitKey: '', apiKey: '',
})
const addressOf = token => mailbox(token).address
const addressKey = token => addressOf(token).toLowerCase()

// 粘贴重复地址时优先保留主送，单个标签可显式移到另一栏。
export function recipientGroups(value) {
  const recipients = recipientList(value.recipients || [])
  const primary = new Set(recipients.map(addressKey))
  const cc = recipientList(value.cc || []).filter(token => !primary.has(addressKey(token)))
  return { recipients, cc }
}

export function deliveryAddresses(value, approved = null) {
  const { recipients, cc } = recipientGroups(value)
  const error = recipientError(recipients, approved != null || cc.length > 0) || recipientError(cc, false)
  if (error) throw new Error(error)
  const all = [...recipients,...cc]
  if (all.length > 50) throw new Error('收件人和抄送合计最多 50 位')
  if (approved != null) {
    const allowed = new Set([...(approved.recipients || []), ...(approved.cc || [])].map(addressKey))
    if (all.some(token => !allowed.has(addressKey(token)))) throw new Error('收件人和抄送均须使用该账户已审批的账单邮箱')
  }
  return { recipients: recipients.map(addressOf), cc: cc.map(addressOf) }
}

export function accountSnapshot(a) {
  return copy({ kind: 'ACCOUNT', id: a.configId, authId: a.id, projectId: a.projectId, version: a.version,
    code: a.code, name: a.name, restricted: !!a.restricted, grants: a.grants || [],
    warn: a.warn ?? '0', stop: a.stop ?? true, ...recipientGroups(a) })
}
export function productFields(products, key = 'fields') {
  const fields = new Map()
  for (const p of products) {
    for (const f of p[key] || []) {
      if (!f.refType || !f.id) continue
      const value = f.refType.trim().toUpperCase() + ':' + f.id
      if (!fields.has(value)) fields.set(value, { label: (f.name || f.scriptName || '字段') + ' · ' + value + ' · ' + p.name, value })
    }
  }
  return [...fields.values()]
}
export function coveredProducts(policy, catalog) {
  const account = byId(catalog.accounts, policy.authId)
  return catalog.products.filter(product => {
    if (policy.scope < 3 && !canUseProduct(account,product)) return false
    if (policy.scope !== 2 && !same(policy.projectId, product.projectId)) return false
    return ![0, 3].includes(policy.scope) || productKey(product) === productKey(policy)
  })
}

export function commonFields(products, key = 'fields') {
  if (!products.length) return []
  const common = productFields([products[0]],key)
  const others = products.slice(1).map(p => new Set(productFields([p],key).map(f => f.value)))
  return common.filter(f => others.every(keys => keys.has(f.value)))
}

function checkPlanFields(plan, products, bound) {
  // 未绑定的可复用方案允许选择某个产品的字段。所有实际绑定范围必须共同声明该字段。
  const choices = bound ? commonFields : productFields
  const has = (key,value) => choices(products,key).some(f => f.value === value)
  if (plan.first === 'people' && !has('fields',plan.identity)) throw new Error('请选择适用产品共同声明的人员识别字段')
  if (plan.standard === 'api' && !has('outputs',plan.apiKey)) throw new Error('请选择适用产品共同声明的计费标记')
  if (plan.standard === 'hit' && plan.hitKey && !has('outputs',plan.hitKey)) throw new Error('请选择适用产品共同声明的查得标记')
}

export function initialPolicyTarget(catalog, filters, binding, shared = false) {
  const { authId, product } = filters
  const account = byId(catalog.accounts,authId)
  if (authId && !account) throw new Error('原鉴权账户已不可用，请重新选择账户')
  const project = binding && !isGlobal(binding.projectId) ? binding.projectId : filters.projectId
  const fixed = project != null && project !== ''
  if (fixed && account && !canAccess(account,project)) throw new Error('所选账户无权访问该项目，请重新选择')
  const endpoint = catalog.products.find(p => (!product || productKey(p) === product)
    && (!fixed || same(p.projectId,project)) && (!account || canUseProduct(account,p)))
  if (product && !endpoint) throw new Error('所选产品与项目或账户不匹配，请重新选择')
  const projectId = fixed ? project : endpoint?.projectId ?? account?.projectId ?? catalog.projects[0]?.id
  const selected = account || catalog.accounts.find(a => endpoint ? canUseProduct(a,endpoint) : canAccess(a,projectId))
  return policyTarget(shared && !account ? 3 : 0, selected, projectId, endpoint ? productKey(endpoint) : '')
}

export function policyTarget(scope, account, project, key) {
  const [pid, productType, apiId] = String(key || '').split(':')
  const api = [0,3].includes(scope) && same(pid,project)
  return { scope, projectId: scope === 2 ? account?.projectId : project, authId: scope < 3 ? account?.id : null,
    productType: api ? productType : null, apiId: api ? apiId : null }
}
export const policyKey = p => [p.scope,p.projectId,p.authId,p.productType,p.apiId].join(':')
export function matchedPolicies(policies, authId, product) {
  return policies.filter(p => (p.authId == null || same(p.authId,authId)) &&
    (p.scope === 2 || same(p.projectId,product.projectId)) &&
    (p.apiId == null || productKey(p) === productKey(product))).sort((a,b) => a.scope - b.scope)
}
export function fundPlans(catalog, authId) {
  const account = byId(catalog.accounts,authId)
  const ids = new Set()
  for (const product of catalog.products) {
    if (!canUseProduct(account,product) || Number(account.status) === 0) continue
    if (account.restricted && !account.grants?.some(g => productKey(g) === productKey(product) && g.channels?.some(c => productChannels(product).includes(c)))) continue
    const matches = matchedPolicies(catalog.policies,authId,product)
    const binding = matches.find(r => r.planId)
    if (binding && matches.find(r => r.settlement && r.settlement !== 'inherit')?.settlement !== 'postpaid') ids.add(String(binding.planId))
  }
  return catalog.plans.filter(p => allowedPlan(p,account?.projectId) && ids.has(String(p.id)))
}
const amount = value => /^\d{1,12}(\.\d{1,6})?$/.test(String(value))
const positive = value => amount(value) && /[1-9]/.test(String(value))
const dates = range => range?.length === 2 && range[0] && range[1] && range[0] <= range[1]
export function rates(plan, rule) {
  if (!plan) return []
  if (rule?.priceMode === 'custom') return [{ range: '每笔', price: rule.contractPrice }]
  const items = plan.method === 'period' ? [plan.tiers[0], ...plan.stages] : plan.tiers
  return items.map((t,i) => {
    let range = '每笔'
    if (plan.method === 'tiered') range = (i ? Number(items[i-1].end) + 1 : 1) + ' 至 ' + (t.end ?? '不限') + ' 笔'
    if (plan.method === 'period') range = i ? t.dates?.join(' 至 ') : '其他日期'
    if (rule?.priceMode !== 'percent' || !Number.isInteger(rule.percent) || !amount(t.price)) return { range, price: t.price }
    const [whole, fraction = ''] = String(t.price).split('.')
    const units = BigInt(whole + fraction.padEnd(6,'0'))
    const digits = String((units * BigInt(rule.percent) + 50n) / 100n).padStart(7,'0')
    return { range, original: t.price, price: digits.slice(0,-6) + '.' + digits.slice(-6) }
  })
}
export const discountLabel = p => [p?.timed && p.discountDates?.join(' 至 ') + ' · ' + p.timedPrice + ' 元',
  p?.first && p.first !== 'none' && firstTypes[p.first].replace('N',p.limit) + ' · ' + p.firstPrice + ' 元'].filter(Boolean).join('，')
function validatePlan(p,catalog) {
  if (!isGlobal(p.projectId) && !byId(catalog.projects,p.projectId)) throw new Error('请选择所属项目')
  if (p.tiers.length > 100 || p.stages?.length > 100) throw new Error('价格阶梯和阶段分别最多支持 100 项')
  if (p.method !== 'tiered') p.tiers = [{ price: p.tiers[0].price, end: null }]
  if (p.tiers.some(t => !positive(t.price))) throw new Error('基础单价须大于零，最多六位小数')
  if (p.tiers.slice(0,-1).some((t,i) => !Number.isSafeInteger(t.end) || t.end <= (p.tiers[i-1]?.end ?? 0))) throw new Error('阶梯上限须逐档递增')
  p.tiers.at(-1).end = null
  if (p.method !== 'period') p.stages = []
  else {
    if (!p.stages.length || p.stages.some(t => !dates(t.dates) || !positive(t.price))) throw new Error('请完整填写阶段日期和正单价')
    const sorted = [...p.stages].sort((a,b) => a.dates[0].localeCompare(b.dates[0]))
    if (sorted.some((s,i) => i && s.dates[0] <= sorted[i-1].dates[1])) throw new Error('价格阶段不能重叠')
  }
  if (p.timed && (!dates(p.discountDates) || !amount(p.timedPrice))) throw new Error('请设置限时折扣日期和折扣价')
  if (p.first !== 'none' && (!Number.isInteger(p.limit) || p.limit <= 0 || !amount(p.firstPrice))) throw new Error('请填写正整数名额和非负折扣价')
  const products = catalog.products.filter(product => allowedPlan(p,product.projectId))
  checkPlanFields(p,products,false)
  if (p.id) for (const policy of catalog.policies.filter(r => same(r.planId,p.id))) {
    checkPlanFields(p,coveredProducts(policy,catalog),true)
    if (policy.scope < 3 && policy.priceMode === 'percent' && rates(p,policy).some(t => !positive(t.price))) {
      throw new Error('已绑定策略「' + fullName(policy) + '」折后基础单价不足 0.000001 元，请调整单价或支付比例')
    }
  }
  if (p.standard !== 'hit') p.hitKey = ''
  if (p.standard !== 'api') p.apiKey = ''
  if (p.first !== 'people') p.identity = ''
}
export function prepareSnapshot(value,catalog) {
  const d = copy(value)
  const a = byId(catalog.accounts,d.authId)
  if (d.kind === 'FUND') {
    if (!a || !positive(d.sum) || !d.ref?.trim()) throw new Error('请选择鉴权账户并填写正金额和收款凭证')
    if (d.planId && !byId(fundPlans(catalog,d.authId),d.planId)) throw new Error('仅可充值已绑定的预充值方案')
    return { ...d, projectId: a.projectId, code: d.ref, name: '充值 · ' + a.name }
  }
  if (!d.code?.trim() || !d.name?.trim()) throw new Error('请填写编码和名称')
  if (d.kind === 'PLAN') validatePlan(d,catalog)
  else if (d.kind === 'POLICY') {
    if (d.scope < 3 && (!a || d.scope !== 2 && !canAccess(a,d.projectId))) throw new Error('请选择有权调用该项目的鉴权账户')
    if (d.scope === 2) d.projectId = a.projectId
    if ([0,3].includes(d.scope) && !catalog.products.some(p => productKey(p) === productKey(d) && (d.scope === 3 || canUseProduct(a,p)))) throw new Error('请选择对应项目的规则或实验')
    if (d.scope !== 2 && d.projectId == null) throw new Error('请选择项目')
    const products = coveredProducts(d,catalog)
    if (!d.planId || d.scope >= 3) d.priceMode = 'list'
    if (d.planId) {
      const plan = byId(catalog.plans,d.planId)
      if (!allowedPlan(plan,d.projectId)) throw new Error('当前范围不可绑定该方案')
      checkPlanFields(plan,products,true)
      if (d.priceMode === 'percent' && (!Number.isInteger(d.percent) || d.percent < 1 || d.percent > 100)) throw new Error('折后比例须为 1 至 100 之间的整数')
      if (rates(plan,d).some(t => !positive(t.price))) throw new Error('合同单价须大于零，最多六位小数')
      d.planVersion = plan.version
    } else d.planVersion = null
    for (const k of Object.keys(metrics)) d[k] ??= null
    if (d.people != null && !commonFields(products).some(f => f.value === d.personKey)) throw new Error('请选择适用产品共同声明的限额人数识别字段')
    if (d.people == null) d.personKey = ''
    d.period ??= []
  } else if (d.kind === 'ACCOUNT') {
    if (!a || !same(a.projectId,d.projectId)) throw new Error('账户范围已发生变化，请刷新')
    if (!amount(d.warn)) throw new Error('请输入非负预警余额，最多六位小数')
    Object.assign(d,deliveryAddresses(d))
    if (!d.restricted) d.grants = []
    for (const grant of d.grants || []) {
      const product = catalog.products.find(p => productKey(p) === productKey(grant))
      if (!product || !canUseProduct(a,product) || !grant.channels?.length ||
          grant.channels.some(c => !productChannels(product).includes(c))) {
        throw new Error('授权清单包含不可用的产品或入口，请撤销后再保存')
      }
    }
  } else throw new Error('无法识别配置类型')
  return d
}
export function statementRequest(row, filters) {
  const { authId,projectId,productType,apiId,start,until,settlement,freq } = row
  const data = { authId,projectId,productType,apiId,start,until,settlement,freq }
  for (const key of ['planId','policyId','standard','status']) if (filters[key]) data[key] = filters[key]
  return data
}
export function orderFilters(row, filters) {
  const { start,until,...data } = statementRequest(row,filters)
  return { ...data, product: productKey(row), range: [start,until], billNo: row.billNo }
}
// 订单与钱包的 ID 可能按字符串返回。回显下拉项时匹配目录原值，长 ID 不经过 Number。
export function resolveIds(value,catalog) {
  const result = { ...value }
  const fields = { projectId:'projects', authId:'accounts', planId:'plans', policyId:'policies' }
  for (const [key,group] of Object.entries(fields)) {
    if (result[key] == null || result[key] === '') continue
    result[key] = byId(catalog[group],result[key])?.id ?? (isGlobal(result[key]) ? 0 : result[key])
  }
  return result
}
export function catalogRows(section,catalog,q, page = null) {
  const { policies,accounts,plans,products } = catalog
  const list = []
  const today = billingToday()
  const index = rows => new Map(rows.map(item => [String(item.id),item]))
  const projectMap = index(catalog.projects)
  const accountMap = index(accounts)
  const planMap = index(plans)
  const productMap = new Map(products.map(p => [productKey(p),p]))
  const hasProject = q.projectId != null && q.projectId !== ''
  // 一页只构造可见组合的价格行。按稳定范围键查找五级策略，不向服务端逐账户发试算请求。
  if (section === 'pricing') {
    const rules = new Map(policies.map(p => [policyKey(p),p]))
    const selected = q.authId ? accounts.filter(a => same(a.id,q.authId)) : accounts
    for (const product of products) {
      if (hasProject && !same(q.projectId,product.projectId) || q.product && q.product !== productKey(product)) continue
      for (const a of selected) {
        if (!canUseProduct(a,product)) continue
        const matches = scopes.map((_,i) => rules.get(policyKey(policyTarget(i,a,product.projectId,productKey(product))))).filter(Boolean)
        const rule = matches.find(r => r.planId) || matches[0]
        const available = productChannels(product)
        const allowed = a.restricted ? a.grants?.find(g => productKey(g) === productKey(product))?.channels?.filter(c => available.includes(c)) : available
        const access = a.restricted ? allowed?.map(channel => channels[channel]).join('、') || '清单未授权' : '沿用原范围'
        const blockers = []
        if (a.status != null && Number(a.status) !== 1) blockers.push('凭据已停用')
        if (a.restricted && !allowed?.length) blockers.push('清单未授权')
        for (const policy of matches) {
          if (policy.enabled === false) blockers.push(scopes[policy.scope] + '已停用')
          if (policy.period?.length && (today < policy.period[0] || today > policy.period[1])) blockers.push(scopes[policy.scope] + '不在服务期')
        }
        if (matches.length && !rule?.planId) blockers.push('未配置价格')
        const enabledLabel = blockers.join('、') || (!matches.length ? '沿用原有计费项' : '已启用')
        add({ ...rule, openEnabled: product.openEnabled, channel:allowed?.[0], enabledLabel, enabled: !blockers.length, scopeName: scopes[rule?.scope] || '未配置', authId: a.id, projectId: product.projectId,
          productType: product.productType, apiId: product.id, policyId: rule?.id, policyIds: matches.map(p => p.id),
          settlement: matches.find(r => r.settlement && r.settlement !== 'inherit')?.settlement ?? (rule?.planId ? 'prepaid' : undefined), access })
      }
    }
  } else if (section === 'plans') {
    for (const p of plans) add({ ...p, scopeName: isGlobal(p.projectId) ? '全局' : '项目级', planId: p.id })
  } else if (section === 'accounts') {
    for (const a of accounts) add({ ...a, authId: a.id, access: a.restricted ? '清单 · ' + (a.grants?.length || 0) + ' 项' : '沿用原范围' })
  } else for (const r of policies) add({ ...r, scopeName: scopes[r.scope], policyId: r.id })
  return list

  function add(r) {
    const project = projectMap.get(String(r.projectId))
    const auth = accountMap.get(String(r.authId))
    const api = r.apiId == null ? null : productMap.get(productKey(r))
    const plan = planMap.get(String(r.planId))
    if (hasProject && !same(q.projectId,r.projectId) && !(section === 'accounts' && canAccess(r,q.projectId))) return
    if (q.authId && !same(q.authId,r.authId) || q.product && q.product !== productKey(r)) return
    if (q.planId && !same(q.planId,r.planId) || q.standard && q.standard !== plan?.standard) return
    if (q.policyId && !same(q.policyId,r.policyId) && !r.policyIds?.some(id => same(q.policyId,id))) return
    if (q.settlement && q.settlement !== r.settlement || q.method && q.method !== plan?.method || q.scopeName && q.scopeName !== r.scopeName) return
    if (q.keyword && ![project?.code,project?.name,auth?.code,auth?.name,api?.code,api?.name,r.code,r.name,plan?.code,plan?.name,r.institutionId]
      .some(v => v && String(v).toLowerCase().includes(q.keyword.toLowerCase()))) return
    if (page) {
      const position = page.total++
      if (position < page.start || position >= page.start + page.size) return
    }
    const contract = r.priceMode === 'custom' ? '专属价 ' + r.contractPrice + ' 元' : r.priceMode === 'percent' ? '按原价 ' + r.percent + '%' : '方案原价'
    list.push({ ...r, contract: r.planId ? contract : '沿用上级', bindingCount: section === 'plans' ? policies.filter(p => same(p.planId,r.planId)).length : null,
      projectCode: project?.code, projectName: project?.name ?? (isGlobal(r.projectId) ? '全局' : undefined),
      authCode: auth?.code, authName: auth?.name, apiCode: api?.code, apiName: api?.name, planName: plan?.name,
      planCode: plan?.code, planVersion: plan?.version, standard: plan?.standard, method: plan?.method,
      discount: discountLabel(plan), prices: rates(plan,r), enabledLabel: r.enabledLabel ?? (r.enabled == null ? null : r.enabled ? '允许调用' : '停用') })
  }
}
