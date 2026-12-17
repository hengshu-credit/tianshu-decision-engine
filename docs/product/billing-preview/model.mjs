import { indexOrder, billId, parseFreq, bucket } from './periods.mjs'
// 所有示例时间均为模拟业务日，金额以百万分之一元为最小单位。
export const today = '2026-12-16'
export const amount = (value) => Math.round(Number(value) * 1e6)
export const money = (value) =>
  (value < 0 ? '−' : '') +
  '¥' +
  (Math.abs(value) / 1e6).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 6 })
export const copy = (value) => JSON.parse(JSON.stringify(value))
export const projects = [
  { id: 11, code: 'PRE', name: '贷前审批' },
  { id: 12, code: 'POST', name: '贷后管理' },
]
// 一条已发布规则对外提供一个接口。计费项和计价方案独立选择。
export const apis = [
  { id: 41, projectId: 11, code: 'R101', name: '反欺诈评分', billingId: 81, condition: '响应中的 billed 为 true' },
  { id: 42, projectId: 11, code: 'R102', name: '多头查询', billingId: 82, condition: '供应商返回计费标记 Y' },
  { id: 43, projectId: 12, code: 'R201', name: '逾期预警', billingId: 83, condition: '报告生成步骤返回计费标记' },
]
export const items = [
  { id: 81, code: 'B101', name: '评分服务费' },
  { id: 82, code: 'B102', name: '多头查询费' },
  { id: 83, code: 'B201', name: '预警服务费' },
]
export const scopes = ['账户接口', '账户项目', '账户默认', '接口标准', '项目标准']
export const byId = (items, id) => items.find((item) => item.id === id)
export const projectName = (id) => byId(projects, id)?.name
export const apiName = (id) => byId(apis, id)?.name
export const fullName = (item) => (item ? item.name + ' · ' + item.code : '—')
export const standards = { hit: '查得', query: '查询', api: '按接口计费条件' }
export const standardHelp = {
  hit: '只在查询返回符合条件的数据时计费，未查得或失败不计费。',
  query: '请求发出即计费，包括未查得和发出后失败。调用前被拦截不计费。',
  api: '以接口返回的计费标记为准。未命中接口计费条件不计费。',
}
export const settlements = { inherit: '沿用上级', prepaid: '预充值', postpaid: '后付费' }
export const pricingTypes = { fixed: '固定价格', tiered: '阶梯定价', period: '阶段性价格' }
export const tierBases = { calls: '查询笔数', paid: '计费笔数' }
export const firstTypes = { none: '不启用', calls: '前 N 笔查询', hits: '前 N 笔查得', people: '前 N 人' }
export const identityTypes = { customer: '客户编号', document: '证件标识', phone: '手机号标识' }
export const people = [
  { name: '样例甲', customer: 'K01', document: 'D01', phone: 'M01' },
  { name: '样例乙', customer: 'K02', document: 'D02', phone: 'M02' },
  { name: '样例丙', customer: 'K03', document: 'D03', phone: 'M03' },
  { name: '样例丁', customer: 'K04', document: 'D04', phone: 'M04' },
  { name: '样例甲（换号）', customer: 'K01', document: 'D01', phone: 'M05' },
  { name: '样例甲（新客户号）', customer: 'K06', document: 'D01', phone: 'M01' },
]
export const identify = (person, key) => people.find((p) => p.name === person)?.[key] || person
export const freshPlan = () => ({
  id: 0,
  projectId: 0,
  code: '',
  name: '',
  version: 1,
  method: 'fixed',
  basis: 'calls',
  standard: 'hit',
  tiers: [{ end: null, price: 0.3 }],
  stages: [],
  timed: false,
  discountDates: [],
  timedPrice: 0,
  first: 'none',
  limit: 1,
  firstPrice: 0,
  identity: '',
})
export const period = (dates) => (dates?.length ? dates.join(' 至 ') : '不限')
export const volumeLabel = (plan) =>
  plan.first === 'people'
    ? '前 ' + plan.limit + ' 人（' + identityTypes[plan.identity] + '）'
    : (plan.first === 'calls' ? '查询' : '查得') + '前 ' + plan.limit + ' 笔'
export const discountLabel = (p) =>
  [
    p.timed && period(p.discountDates) + ' ' + money(amount(p.timedPrice)),
    p.first !== 'none' && volumeLabel(p) + ' ' + money(amount(p.firstPrice)),
  ]
    .filter(Boolean)
    .join('，')
export const rangeLabel = (p, i) => {
  if (p.method === 'period') return i === 0 ? '其他日期' : period(p.stages[i - 1].dates)
  if (p.method === 'fixed') return '每笔'
  return (i ? p.tiers[i - 1].end + 1 : 1) + ' 至 ' + (p.tiers[i].end || '不限') + ' 笔'
}
function validDates(range) {
  return range?.length === 2 && range[0] && range[1] && range[0] <= range[1]
}
const validPrice = (price, min = 1) =>
  typeof price === 'number' && Number.isSafeInteger(amount(price)) && amount(price) >= min
export const allowedPlan = (p, projectId) => p && (!p.projectId || p.projectId === projectId)
export function validatePlan(p) {
  if (p.projectId !== 0 && !byId(projects, p.projectId)) return '请选择所属项目'
  if (!p.code?.trim() || !p.name?.trim()) return '请填写方案编码和名称'
  if (!pricingTypes[p.method] || !standards[p.standard]) return '请选择计价方式和计费标准'
  let last = 0
  for (const [i, t] of p.tiers.entries()) {
    if (!validPrice(t.price)) return '请填写大于零的基础单价'
    if (i < p.tiers.length - 1 && (!Number.isSafeInteger(t.end) || t.end <= last)) return '阶梯上限须逐档递增'
    last = t.end
  }
  if (last !== null) return '最后一档不能设置上限'
  if (p.method === 'period') {
    if (!p.stages.length) return '至少需要一个价格阶段'
    if (p.stages.some((t) => !validDates(t.dates) || !validPrice(t.price)))
      return '请完整设置每个阶段的起止日期和正单价'
    const sorted = [...p.stages].sort((a, b) => a.dates[0].localeCompare(b.dates[0]))
    if (sorted.some((t, i) => i > 0 && t.dates[0] <= sorted[i - 1].dates[1]))
      return '价格阶段不能重叠，起止日期都包含在内'
  }
  if (p.timed && (!validDates(p.discountDates) || !validPrice(p.timedPrice, 0)))
    return '请设置限时折扣日期和折扣价，0 元表示全免'
  if (p.first !== 'none') {
    if (!Number.isSafeInteger(p.limit) || p.limit < 1 || !validPrice(p.firstPrice, 0))
      return '请填写正整数名额和非负折扣价'
    if (p.first === 'people' && !identityTypes[p.identity]) return '请选择前 N 人使用的人员识别字段'
  }
  return ''
}
export const freshRule = (scope, authId, api) => ({
  scope,
  code: '',
  name: '',
  settlement: scope === 4 ? 'prepaid' : 'inherit',
  personKey: 'customer',
  authId: scope <= 2 ? authId : null,
  projectId: scope === 2 ? null : api.projectId,
  apiId: [0, 3].includes(scope) ? api.id : null,
  planId: null,
  enabled: true,
  priceMode: 'list',
  contractPrice: null,
  percent: 90,
  period: [],
  calls: null,
  paid: null,
  people: null,
  hard: true,
})
export function pricingLabel(rule) {
  if (rule?.planId && rule.scope < 3) {
    if (rule.priceMode === 'custom') return '专属价 ' + money(amount(rule.contractPrice))
    if (rule.priceMode === 'percent') return '按原价 ' + rule.percent + '%'
  }
  return '方案原价'
}
export function pricedTiers(plan, rule) {
  if (!plan) return []
  const mode = rule?.scope < 3 && rule.planId ? rule.priceMode : 'list'
  if (mode === 'custom') return [{ end: null, unit: amount(rule.contractPrice) }]
  const tiers = plan.method === 'period' ? [plan.tiers[0], ...plan.stages] : plan.tiers
  return tiers.map((t) => ({
    end: t.end,
    unit: mode === 'percent' ? Math.round((amount(t.price) * rule.percent) / 100) : amount(t.price),
  }))
}
export function priceError(plan, rule) {
  if (!plan || !rule.planId) return ''
  if (
    rule.priceMode === 'percent' &&
    (!Number.isInteger(rule.percent) || rule.percent < 1 || rule.percent > 100)
  ) {
    return '折后比例须为 1 至 100 之间的整数'
  }
  if (pricedTiers(plan, rule).some((t) => !Number.isSafeInteger(t.unit) || t.unit <= 0))
    return '请设置有效价格，折后单价须至少为 0.000001 元'
  return ''
}
export const ruleKey = (r) => [r.scope, r.authId, r.projectId, r.apiId].join('/')
export const ruleName = (s, r) =>
  [byId(s.accounts, r.authId)?.name, projectName(r.projectId), apiName(r.apiId)].filter(Boolean).join(' / ')
export const match = (r, a, api) =>
  (r.authId === null || r.authId === a.id) &&
  (r.projectId === null || r.projectId === api.projectId) &&
  (r.apiId === null || r.apiId === api.id)
export const metrics = { calls: '调用次数', paid: '计费次数', people: '查询人数' }
export function usage(orders, personKey = 'customer') {
  return {
    calls: orders.length,
    paid: orders.filter((o) => o.fee > 0).length,
    people: new Set(orders.map((o) => identify(o.person, personKey))).size,
    total: orders.reduce((n, o) => n + o.fee, 0),
  }
}
export const ordersFor = (s, r, date = today) =>
  s.orders.filter(
    (o) =>
      !o.blocked &&
      o.date.slice(0, 7) === date.slice(0, 7) &&
      o.date <= date &&
      match(r, { id: o.authId }, { id: o.apiId, projectId: o.projectId })
  )
export const inWindow = (range, date) => validDates(range) && range[0] <= date && date <= range[1]

function discount(plan, history, req, base) {
  const offers = []
  if (plan?.timed && inWindow(plan.discountDates, req.date)) {
    offers.push({ price: amount(plan.timedPrice), name: '限时折扣' })
  }
  let progress = ''
  if (plan && plan.first !== 'none') {
    let rank
    if (plan.first === 'people') {
      const seen = [
        ...new Set(
          history
            .slice()
            .reverse()
            .map((o) => identify(o.person, plan.identity))
        ),
      ]
      const at = seen.indexOf(identify(req.person, plan.identity))
      rank = at < 0 ? seen.length + 1 : at + 1
      progress = identityTypes[plan.identity] + '去重 · 第 ' + rank + ' 人'
    } else if (plan.first === 'hits') {
      rank = req.hit ? history.filter((o) => o.hit).length + 1 : null
      progress = rank ? '第 ' + rank + ' 笔查得' : '本笔未查得，不占查得名额'
    } else {
      rank = history.length + 1
      progress = '第 ' + rank + ' 笔查询'
    }
    if (rank !== null && rank <= plan.limit)
      offers.push({ price: amount(plan.firstPrice), name: volumeLabel(plan) })
  }
  const best = offers.sort((a, b) => a.price - b.price)[0]
  return { unit: Math.min(base, best?.price ?? base), deal: best && best.price < base ? best.name : '', progress }
}

export function quote(
  s,
  { authId, apiId, person = '样例甲', success = true, hit = true, apiCharged = true, date = today }
) {
  const a = byId(s.accounts, authId)
  const api = byId(apis, apiId)
  const rules = s.rules.filter((r) => match(r, a, api)).sort((x, y) => x.scope - y.scope)
  const winner = rules.find((r) => r.planId)
  const payment = rules.find((r) => r.settlement && r.settlement !== 'inherit')
  const prepaid = payment?.settlement !== 'postpaid'
  const plan = byId(s.plans, winner?.planId)
  const history = ordersFor(s, freshRule(0, authId, api), date)
  const used = usage(history)
  const warnings = [],
    reasons = []
  if (!a.apiIds.includes(apiId)) reasons.push('接口未授权')
  if (plan && !allowedPlan(plan, api.projectId)) reasons.push('计价方案不属于该项目')
  if (!plan) reasons.push('未配置价格')
  hit = success && hit
  apiCharged = success && apiCharged
  const eligible = plan?.standard === 'query' || (plan?.standard === 'api' ? apiCharged : hit)
  const pricing = pricingLabel(winner)
  const rates = pricedTiers(plan, winner)
  const method = winner?.priceMode === 'custom' ? 'fixed' : plan?.method
  const index = plan?.basis === 'paid' ? used.paid + 1 : used.calls + 1
  const tier =
    method === 'period'
      ? plan.stages.findIndex((t) => inWindow(t.dates, date)) + 1
      : rates.findIndex((t) => t.end == null || index <= t.end)
  const base = rates[tier]?.unit || 0
  const { unit, deal, progress } = discount(plan, history, { date, hit, person }, base)
  const maxUnit =
    method === 'tiered' && plan.basis === 'paid' ? Math.max(...rates.slice(tier).map((t) => t.unit)) : base
  const potential = deal ? unit : maxUnit
  const reserve = prepaid ? potential : 0
  const checks = rules.map((r) => {
    if (!r.enabled) reasons.push(scopes[r.scope] + '已停用')
    if (r.period?.length && !inWindow(r.period, date)) reasons.push(scopes[r.scope] + '不在服务期')
    const rows = ordersFor(s, r, date)
    const totals = usage(rows, r.personKey)
    const samePerson = rows.some((o) => identify(o.person, r.personKey) === identify(person, r.personKey))
    const deltas = { calls: 1, paid: potential ? 1 : 0, people: samePerson ? 0 : 1 }
    for (const key of Object.keys(metrics)) {
      if (r[key] != null && deltas[key] && totals[key] + deltas[key] > r[key]) {
        const messages = r.hard ? reasons : warnings
        messages.push(scopes[r.scope] + metrics[key] + '超限')
      }
    }
    const exhausted =
      r.hard && Object.keys(metrics).some((k) => r[k] != null && deltas[k] && totals[k] + deltas[k] > r[k])
    return {
      ...copy(r),
      totals,
      exhausted,
      chosen: r === winner,
      planName: r.planId ? fullName(byId(s.plans, r.planId)) : null,
    }
  })
  const dedicated = prepaid ? a.pockets?.[plan?.id] || 0 : 0
  const before = a.balance + dedicated
  if (reserve > 0 && before < reserve) (a.stop ? reasons : warnings).push('余额不足')
  const blocked = reasons.length > 0
  const fee = blocked || !eligible ? 0 : unit
  const after = before - (prepaid ? fee : 0)
  if (prepaid && after <= a.warn) warnings.push('余额达到预警线')
  let reason = standards[plan?.standard] + '计费'
  if (plan?.standard === 'api') reason = '符合接口计费条件'
  if (method === 'tiered') reason = tierBases[plan.basis] + ' · 第 ' + (tier + 1) + ' 档'
  if (method === 'period') reason = tier ? '第 ' + tier + ' 阶段' : '阶段外基础价'
  if (deal) reason = deal + (unit === 0 ? ' · 全免' : ' · 折扣价')
  if (!eligible)
    reason = plan?.standard === 'api' ? '未满足接口计费条件' : success ? '未查得，不计费' : '请求失败，未查得'
  if (blocked) reason = reasons.join('、')
  return {
    authId,
    apiId,
    projectId: api.projectId,
    billingId: api.billingId,
    code: a.code,
    name: a.name,
    date,
    person,
    success,
    hit,
    apiCharged,
    checks,
    plan: plan && copy(plan),
    source: winner && scopes[winner.scope],
    policy: fullName(winner),
    paymentSource: fullName(payment),
    index,
    tier,
    base,
    unit,
    deal,
    progress,
    reserve,
    fee,
    used,
    before,
    dedicated,
    dedicatedCost: prepaid ? Math.min(fee, dedicated) : 0,
    after,
    warnings,
    blocked,
    pricing,
    priceMode: winner?.priceMode || 'list',
    method,
    rates,
    prepaid,
    reason,
    status: blocked ? '已拦截' : fee ? (prepaid ? '已扣费' : '待结算') : eligible ? '免费' : '未计费',
  }
}
function entry(s, a, delta, type, ref, date = today, plan = null, specific = false, apiId = null) {
  if (specific) a.pockets[plan.id] = (a.pockets[plan.id] || 0) + delta
  else a.balance += delta
  s.entries.unshift({
    id: 'F' + ++s.seq,
    authId: a.id,
    name: a.name,
    code: a.code,
    type,
    ref,
    date,
    delta,
    balance: specific ? a.pockets[plan.id] : a.balance,
    plan: plan ? copy(plan) : null,
    specific,
    apiId,
    projectId: byId(apis, apiId)?.projectId || plan?.projectId || 0,
  })
}
// 业务请求编号只串联相同查询，每次确认调用都有独立的订单号和计费依据。
export function requestOf(o) {
  return {
    authId: o.authId,
    apiId: o.apiId,
    person: o.person,
    requestNo: o.requestNo,
    origin: o.id,
    success: o.success,
    hit: o.hit,
    apiCharged: o.apiCharged,
  }
}
export function canReadResult(s, o) {
  const a = byId(s.accounts, o.authId),
    api = byId(apis, o.apiId)
  return Boolean(a && api && a.apiIds.includes(api.id) && s.rules.every((r) => !match(r, a, api) || r.enabled))
}
function responseFor(o) {
  if (o.blocked) return null
  if (!o.success) return { 状态: '请求失败' }
  if (!o.hit) return { 状态: '未查得' }
  // 固定的虚构响应，只有实际发出查询后才生成结果。
  const sample = people.findIndex((p) => p.name === o.person)
  const data = {
    41: { 反欺诈评分: [735, 652, 688, 712, 735, 735][sample] ?? 680 },
    42: { 近30天查询机构数: [2, 4, 7, 6, 2, 2][sample] ?? 1 },
    43: { 预警等级: sample === 1 ? '中' : '低' },
  }
  return { 查询人: o.person, 状态: '查得', ...data[o.apiId] }
}
export function place(s, req) {
  const prior = req.origin ? byId(s.orders, req.origin) : null
  if (
    req.origin &&
    (!prior ||
      prior.authId !== req.authId ||
      prior.apiId !== req.apiId ||
      prior.requestNo !== req.requestNo ||
      prior.person !== req.person)
  ) {
    throw new Error('原请求的鉴权账户、规则与查询人不匹配')
  }
  const o = quote(s, req)
  o.requestNo = req.requestNo || 'Q' + ++s.seq
  o.origin = prior?.id
  o.hour = req.hour ?? Math.min(23, 8 + Math.floor(s.orders.filter((x) => x.date === o.date).length / 3))
  o.time = o.date + ' ' + String(o.hour).padStart(2, '0') + ':00'
  o.id = (o.blocked ? 'RJ' : 'TS') + o.date.replaceAll('-', '').slice(2) + ++s.seq
  const month = parseFreq('MS')
  o.billNo = o.blocked ? null : billId(o, month, bucket(o.time, month).start)
  o.subjectKey = identify(o.person, 'customer')
  o.trace = o.blocked ? null : 'TR-' + o.id
  o.ruleVersion = o.blocked ? null : 'V' + (o.apiId === 41 ? 3 : 1)
  o.authType = ['API Key', 'HMAC', 'Basic'][o.authId % 3]
  o.response = responseFor(o)
  s.orders.unshift(o)
  if (o.fee && o.prepaid) {
    const account = byId(s.accounts, o.authId)
    if (o.dedicatedCost) entry(s, account, -o.dedicatedCost, '订单扣费', o.id, o.date, o.plan, true, o.apiId)
    if (o.fee > o.dedicatedCost)
      entry(s, account, o.dedicatedCost - o.fee, '订单扣费', o.id, o.date, o.plan, false, o.apiId)
  }
  if (!o.blocked) indexOrder(s.hourly, o)
  return o
}
// 版本只保存可恢复的配置。账户余额、充值流水和计数均不属于版本快照。
export function resourceKey(kind, value) {
  if (kind === '计价方案') return 'plan/' + value.id
  if (kind === '调用策略') return 'rule/' + ruleKey(value)
  if (kind === '账户授权') return 'account/' + (value.authId ?? value.id)
  return 'fund/' + value.authId + '/' + value.ref
}
export function accountConfig(a) {
  const { code, name, recipients, apiIds, stop, warn } = a
  return copy({ authId: a.authId ?? a.id, code, name, recipients, apiIds, stop, warn })
}
export function snapshotFields(s, kind, d) {
  const common = { 编码: d.code, 名称: d.name }
  if (kind === '计价方案')
    return {
      ...common,
      方案范围: d.projectId ? fullName(byId(projects, d.projectId)) : '全局',
      计价方式: pricingTypes[d.method],
      计费标准: standards[d.standard],
      阶梯依据: d.method === 'tiered' ? tierBases[d.basis] : '',
      单价: pricedTiers(d)
        .map((t, i) => rangeLabel(d, i) + ' ' + money(t.unit))
        .join('，'),
      折扣设置: discountLabel(d),
    }
  if (kind === '调用策略')
    return {
      ...common,
      作用范围: scopes[d.scope],
      适用对象: ruleName(s, d),
      状态: d.enabled ? '允许调用' : '停用',
      绑定方案: d.planId ? fullName(byId(s.plans, d.planId)) : '继承价格',
      账户价格: d.planId ? pricingLabel(d) : '',
      结算方式: settlements[d.settlement],
      可调用日期: period(d.period),
      月查询上限: d.calls ?? '不限',
      月计费上限: d.paid ?? '不限',
      月人数上限: d.people ?? '不限',
      人员识别: d.people == null ? '' : identityTypes[d.personKey],
      超限处理: d.hard ? '停止调用' : '仅预警',
    }
  if (kind === '账户授权')
    return {
      ...common,
      可访问接口: d.apiIds.map(apiName).join('、') || '禁止全部',
      账单收件人: d.recipients.join('，') || '未设置',
      余额预警线: money(d.warn),
      余额不足: d.stop ? '暂停付费调用' : '仅预警',
    }
  return {
    鉴权账户: fullName(byId(s.accounts, d.authId)),
    资金归属: d.planId ? '方案专款 · ' + fullName(byId(s.plans, d.planId)) : '账户通用',
    收款凭证号: d.ref,
    入账金额: money(amount(d.sum)),
  }
}
export function differences(before, after) {
  return [...new Set([...Object.keys(before || {}), ...Object.keys(after || {})])]
    .map((key) => ({
      key,
      before: before?.[key] ?? '',
      after: after?.[key] ?? '',
      changed: (before?.[key] ?? '') !== (after?.[key] ?? ''),
    }))
    .filter((f) => f.before !== '' || f.after !== '')
}
function timestamp() {
  return today + ' ' + new Date().toTimeString().slice(0, 8)
}
function recordEvent(s, item, action, comment, actor = '演示申请人') {
  s.events.unshift({ key: item.key, action, comment, actor, time: timestamp(), requestId: item.id })
}
function seedVersions(s) {
  for (const [kind, rows] of [
    ['计价方案', s.plans],
    ['调用策略', s.rules],
    ['账户授权', s.accounts],
  ]) {
    for (const row of rows) {
      const snapshot = kind === '账户授权' ? accountConfig(row) : copy(row)
      const key = resourceKey(kind, snapshot)
      row.version = 1
      s.versions[key] = [
        {
          number: 1,
          snapshot,
          fields: snapshotFields(s, kind, snapshot),
          time: '初始配置',
          actor: '系统示例',
          summary: '初始版本',
          requestId: null,
        },
      ]
    }
  }
}
export function submit(s, kind, payload, label, options = {}) {
  if (kind === '计费方案') kind = '计价方案'
  const d = kind === '账户授权' ? accountConfig(payload) : copy(payload)
  if (kind === '计价方案' && !d.id) d.id = ++s.seq
  const key = resourceKey(kind, d)
  const latest = s.versions[key]?.[0]
  const object = kind === '充值' ? byId(s.accounts, d.authId) : d
  const created = !latest
  const number = (latest?.number || 0) + 1
  if (kind !== '充值') d.version = number
  const fields = snapshotFields(s, kind, d)
  const changes = differences(latest?.fields, fields).filter((c) => c.changed)
  const summary =
    options.comment?.trim() ||
    (options.restore
      ? '恢复 V' + options.restore
      : created
        ? label
        : '修改' + changes.map((c) => c.key).join('、'))
  const record = {
    object: { name: object.name, code: object.code },
    key,
    created,
    summary,
    id: 'SP' + ++s.seq,
    kind,
    payload: d,
    label,
    submitted: timestamp(),
    status: options.draft ? '草稿' : '待审批',
    base: latest?.number || 0,
    restore: options.restore || null,
    before: latest?.fields || {},
    fields,
    planVersion: d.planId ? byId(s.plans, d.planId)?.version : null,
  }
  s.reviews.unshift(record)
  recordEvent(s, record, options.draft ? '保存草稿' : '提交审批', summary)
  return record
}
export function publishDraft(s, item, comment = '') {
  if (item.status !== '草稿') return '该草稿已处理'
  if ((s.versions[item.key]?.[0]?.number || 0) !== item.base) return '生效版本已更新，请重新编辑'
  if (s.reviews.some((r) => r.key === item.key && r.status === '待审批')) return '同一配置已有待审批申请'
  item.status = '待审批'
  item.submitted = timestamp()
  recordEvent(s, item, '提交审批', comment || item.summary)
  return ''
}
export function cancelRequest(s, item, comment = '') {
  if (!['草稿', '待审批'].includes(item.status)) return '该申请已处理'
  recordEvent(s, item, item.status === '草稿' ? '删除草稿' : '撤回申请', comment || item.summary)
  item.status = '已取消'
  return ''
}
export function review(s, item, pass, comment = '') {
  if (item.status !== '待审批') return '请勿重复审批'
  if (!pass) {
    item.status = '已驳回'
    recordEvent(s, item, '审批驳回', comment || item.summary, '演示审批人')
    return ''
  }
  const data = copy(item.payload)
  const version = s.versions[item.key]?.[0]?.number || 0
  if (item.base !== version) return '当前资源已有新版本，请驳回并按最新版本重新提交'
  if (data.planId && byId(s.plans, data.planId)?.version !== item.planVersion)
    return '引用的计价方案已更新，请重新核对'
  if (item.kind === '充值') {
    if (s.entries.some((e) => e.ref === data.ref)) return '该收款凭证已入账'
    const plan = data.planId ? byId(s.plans, data.planId) : null
    if (data.planId && !fundPlans(s, data.authId).some((p) => p.id === data.planId))
      return '该账户当前无此预充值方案'
    entry(s, byId(s.accounts, data.authId), amount(data.sum), '充值入账', data.ref, today, plan, !!plan)
    s.entries[0].requestId = item.id
  } else {
    const collection = { 计价方案: s.plans, 调用策略: s.rules, 账户授权: s.accounts }[item.kind]
    if (!collection) return '无法识别审批类型'
    if (collection.some((x) => x.code === data.code && resourceKey(item.kind, x) !== item.key)) return '编码已存在'
    if (item.kind === '计价方案') {
      if (s.rules.some((r) => r.planId === data.id && !allowedPlan(data, r.projectId)))
        return '已有跨范围绑定，请先解除'
      if (s.plans.some((p) => p.id !== data.id && p.projectId === data.projectId && p.name === data.name))
        return '方案名称已存在'
      const problem = validatePlan(data)
      if (problem) return problem
      if (s.rules.some((r) => r.planId === data.id && priceError(data, r))) return '方案调整会导致折后价格无效'
      if (item.created) s.plans.push(data)
      else Object.assign(byId(s.plans, data.id), data)
    } else if (item.kind === '调用策略') {
      if (data.planId && !allowedPlan(byId(s.plans, data.planId), data.projectId)) return '不可使用其他项目的方案'
      const current = s.rules.find((r) => ruleKey(r) === ruleKey(data))
      if (current) Object.assign(current, data)
      else s.rules.push(data)
    } else {
      const { authId, apiIds, stop, warn, code, name, recipients, version } = data
      Object.assign(byId(s.accounts, authId), { apiIds, stop, warn, code, name, recipients, version })
    }
    const versions = (s.versions[item.key] ??= [])
    versions.unshift({
      number: data.version,
      snapshot: copy(data),
      fields: copy(item.fields),
      time: timestamp(),
      actor: '演示审批人',
      requestId: item.id,
      summary: item.summary,
      restore: item.restore,
    })
    item.publishedVersion = data.version
  }
  item.status = '已通过'
  recordEvent(
    s,
    item,
    item.kind === '充值' ? '充值入账' : (item.restore ? '恢复并发布' : '审批通过') + ' V' + data.version,
    comment || item.summary,
    '演示审批人'
  )
  return ''
}
export function fundPlans(s, authId) {
  const a = byId(s.accounts, authId)
  const ids = new Set(
    a.apiIds
      .map((apiId) => quote(s, { authId, apiId }))
      .filter((o) => o.prepaid)
      .map((o) => o.plan?.id)
  )
  return s.plans.filter((p) => ids.has(p.id))
}
export function demo() {
  const plans = [
    { code: 'P01', name: '标准按次', tiers: [{ end: null, price: 0.35 }] },
    {
      code: 'P02',
      name: '战略合作价',
      method: 'tiered',
      basis: 'paid',
      tiers: [
        { end: 3, price: 0.22 },
        { end: 1000, price: 0.18 },
        { end: null, price: 0.15 },
      ],
    },
    { code: 'P03', name: '新客体验', first: 'calls', limit: 5, tiers: [{ end: null, price: 0.28 }] },
    {
      code: 'P04',
      projectId: 11,
      name: '批量查询',
      method: 'tiered',
      standard: 'query',
      basis: 'calls',
      tiers: [
        { end: 5, price: 0.26 },
        { end: null, price: 0.2 },
      ],
    },
    {
      code: 'P05',
      name: '年末试用',
      timed: true,
      discountDates: ['2026-12-01', '2026-12-31'],
      tiers: [{ end: null, price: 0.32 }],
    },
    {
      code: 'P06',
      projectId: 12,
      name: '贷后专享',
      standard: 'api',
      method: 'period',
      stages: [{ dates: ['2026-12-01', '2026-12-31'], price: 0.12 }],
      tiers: [{ end: null, price: 0.16 }],
    },
    { code: 'P07', name: '首查优惠', first: 'hits', limit: 3, firstPrice: 0.12 },
    { code: 'P08', name: '客户体验价', first: 'people', limit: 2, firstPrice: 0.1, identity: 'document' },
  ].map((p, i) => ({ ...freshPlan(), ...p, id: i + 1 }))
  const accounts = [
    '华辰消费金融',
    '海岚小贷',
    '启明科技',
    '云杉普惠',
    '南桥融资担保',
    '恒远租赁',
    '安泰金服',
    '星河数科',
  ].map((name, i) => ({
    id: 101 + i,
    name,
    code: 'AUTH_0' + (21 + i),
    stop: i !== 6,
    warn: amount(50),
    balance: 0,
    pockets: {},
    recipients: ['billing' + (i + 1) + '@example.com'],
    apiIds: i === 7 ? [42, 43] : [41, 42, 43],
  }))
  const s = {
    hourly: new Map(),
    mail: [],
    seq: 1000,
    versions: {},
    events: [],
    accounts,
    orders: [],
    reviews: [],
    plans,
    rules: [],
    entries: [],
  }
  function add(code, name, scope, id, api, planId, limits = {}) {
    s.rules.push({ ...freshRule(scope, id, api), code, name, planId, ...limits })
  }
  add('S01', '贷前通用', 4, null, apis[0], 1, { calls: 100000 })
  add('S02', '贷后按月结算', 4, null, apis[2], 6, { calls: 30000, settlement: 'postpaid' })
  add('S03', '反欺诈标准', 3, null, apis[0], 1, { people: 10000, settlement: 'prepaid' })
  add('S04', '多头月结', 3, null, apis[1], 4, { settlement: 'postpaid' })
  add('S05', '华辰评分', 0, 101, apis[0], 2, { paid: 10000 })
  add('S06', '海岚贷前', 1, 102, apis[0], 4, { calls: 500 })
  add('S07', '启明新客', 2, 103, apis[0], 3, { people: 20 })
  add('S08', '云杉试用', 2, 104, apis[0], 5, { period: ['2026-12-01', '2027-01-31'] })
  add('S09', '恒远限量', 2, 106, apis[0], 2, { calls: 2 })
  add('S10', '安泰专属', 0, 107, apis[0], 1, { priceMode: 'custom', contractPrice: 0.29 })
  add('S11', '星河首查', 0, 108, apis[1], 7)
  add('S12', '安泰贷后', 0, 107, apis[2], 8)
  seedVersions(s)
  // 通过同一审批流程准备一笔可直接比较的历史变更示例。
  const demoPlan = { ...byId(s.plans, 7), firstPrice: 0.08 }
  const initialChange = submit(s, '计价方案', demoPlan, '首查优惠', {
    comment: '示例：前三笔查得单价从 0.12 元调整为 0.08 元',
  })
  review(s, initialChange, true, '示例审批通过')
  for (const date of ['2025-12-31', '2026-03-01', '2026-10-31', '2026-11-30', '2026-12-07', '2026-12-15']) {
    // 云杉的试用期从十二月开始，更早的月结样例由长期客户华辰查询。
    place(s, { authId: date < '2026-12-01' ? 101 : 104, apiId: 42, date, person: '样例乙', hour: 10 })
  }
  for (const [i, a] of accounts.entries()) {
    const funds = [5000, 2000, 100, 300, 0.7, 500, 10, 500][i]
    entry(s, a, amount(funds), '充值入账', 'CZ120' + i)
    for (let j = 0; j < [3, 6, 2, 1, 2, 2, 3, 1][i]; j++) {
      place(s, { authId: a.id, apiId: i === 7 ? 42 : 41, person: ['样例甲', '样例乙', '样例丙'][j % 3] })
    }
  }
  place(s, { authId: 107, apiId: 42, person: '样例乙', success: false })
  place(s, { authId: 105, apiId: 41 })
  place(s, { authId: 101, apiId: 42 })
  place(s, { authId: 106, apiId: 41, person: '样例丙' })
  place(s, { authId: 105, apiId: 43, person: '样例甲' })
  place(s, { authId: 101, apiId: 43, person: '样例乙' })
  place(s, { authId: 107, apiId: 43, hit: false })
  return s
}
