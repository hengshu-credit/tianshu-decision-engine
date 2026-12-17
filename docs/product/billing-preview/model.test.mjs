import { buildStatement } from './statement.mjs'
import { mailbox, recipientError, recipientList } from './recipients.mjs'
import { parseFreq, bucket, rollup, indexOrder, billFrequency, orderBillNo, inOrderRange } from './periods.mjs'
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  demo,
  byId,
  quote,
  place,
  copy,
  amount,
  submit,
  publishDraft,
  cancelRequest,
  differences,
  resourceKey,
  accountConfig,
  discountLabel,
  review,
  usage,
  ordersFor,
  priceError,
  validatePlan,
  requestOf,
  canReadResult,
  freshRule,
  apis,
} from './model.mjs'

const request = (authId, apiId = 41) => ({ authId, apiId })
test('同一接口按凭据匹配不同层级，阶梯只累计该接口已受理订单', () => {
  const s = demo()
  const q = quote(s, request(101))
  assert.deepEqual(q.used, { calls: 3, paid: 3, people: 3, total: 660000 })
  assert.equal(q.source, '账户接口')
  assert.equal(q.fee, 180000)
  const p = quote(s, request(102))
  assert.equal(p.source, '账户项目')
  assert.equal(p.index, 7)
  assert.equal(p.fee, 200000)
  assert.equal(quote(s, request(103)).source, '账户默认')
  assert.equal(quote(s, request(101, 42)).source, '接口标准')
  assert.equal(quote(s, request(101, 43)).source, '项目标准')
  assert.equal(quote(s, request(107)).fee, 290000)
  assert.equal(quote(s, request(105)).unit, 350000)
  assert.equal(quote(s, request(108)).reason, '接口未授权')
  assert.equal(quote(s, request(108, 42)).blocked, false)
})
test('共用方案支持按比例折扣或专属单价，审批前后不重写旧订单', () => {
  const s = demo()
  const original = place(s, request(101))
  const data = { ...s.rules.find((r) => r.authId === 101), priceMode: 'percent', percent: 85 }
  const item = submit(s, '调用策略', data, '折扣')
  assert.equal(quote(s, request(101)).fee, 180000)
  assert.equal(review(s, item, true), '')
  assert.equal(quote(s, request(101)).fee, 153000)
  assert.equal(quote(s, request(106)).unit, 220000)
  assert.equal(original.fee, 180000)
  const discounted = place(s, request(101))
  const next = { ...data, priceMode: 'custom', contractPrice: 0.123456 }
  assert.equal(review(s, submit(s, '调用策略', next, '专属价'), true), '')
  assert.equal(quote(s, request(101)).fee, 123456)
  assert.equal(discounted.rates[1].unit, 153000)
  const replacement = copy(s.plans[1])
  replacement.tiers[1].price = 0.11
  replacement.version++
  review(s, submit(s, '计费方案', replacement, '换版'), true)
  assert.equal(discounted.plan.version, 1)
  assert.equal(discounted.plan.tiers[1].price, 0.18)
  assert.equal(quote(s, request(101)).plan.version, 2)
  assert.equal(quote(s, request(101)).fee, 123456)
})
test('限时、前 N 笔、查得计费、人数与名额上限分别判断', () => {
  const s = demo()
  for (let i = 0; i < 3; i++) assert.equal(place(s, request(103)).status, '免费')
  assert.equal(quote(s, request(103)).fee, 280000)
  assert.equal(quote(s, request(104)).status, '免费')
  assert.equal(quote(s, { ...request(104), date: '2027-01-01' }).fee, 320000)
  assert.equal(quote(s, { ...request(104), date: '2027-02-01' }).blocked, true)
  const r = s.rules.find((x) => x.authId === 101)
  r.people = 3
  assert.equal(place(s, { ...request(101), person: '新主体' }).blocked, true)
  assert.equal(place(s, { ...request(101), success: false }).fee, 0)
  assert.equal(quote(s, request(101)).index, 4)
  r.paid = 3
  assert.equal(place(s, request(101)).blocked, true)
  assert.deepEqual(usage(ordersFor(s, r)), { calls: 4, paid: 3, people: 3, total: 660000 })
  assert.equal(quote(s, request(106)).blocked, true)
})
test('批准充值只入账一次，原拦截不补扣，额度不清零', () => {
  const s = demo()
  const payload = { authId: 105, sum: 0.35, ref: 'demo-0001' }
  const denied = place(s, request(105))
  assert.equal(denied.reason, '余额不足')
  const first = submit(s, '充值', payload, '充值')
  assert.equal(quote(s, request(105)).blocked, true)
  assert.equal(review(s, first, true), '')
  assert.match(review(s, first, true), /重复/)
  assert.match(review(s, submit(s, '充值', payload, '重复凭证'), true), /已入账/)
  const o = place(s, request(105))
  assert.equal(o.used.calls, 2)
  assert.equal(o.fee, 350000)
  assert.equal(o.after, 0)
  assert.equal(denied.fee, 0)
  assert.equal(quote(s, request(105)).blocked, true)
  for (const a of s.accounts) {
    const net = s.entries.filter((e) => e.authId === a.id).reduce((n, e) => n + e.delta, 0)
    assert.equal(net, a.balance)
  }
})
test('价格校验、跨账户共享额度、软预警和零上限', () => {
  const s = demo()
  const p = copy(byId(s.plans, 2))
  p.tiers[1].end = 2
  assert.match(validatePlan(p), /递增/)
  const x = freshRule(0, 101, apis[0])
  assert.match(priceError(p, { ...x, planId: 2, priceMode: 'custom', contractPrice: null }), /价格/)
  const shared = s.rules.find((r) => r.scope === 3 && r.apiId === 41)
  shared.calls = ordersFor(s, shared).length + 1
  assert.equal(place(s, request(102)).fee, amount(0.2))
  assert.equal(quote(s, request(101)).blocked, true)
  shared.hard = false
  const q = quote(s, request(101))
  assert.equal(q.blocked, false)
  assert.ok(q.warnings.some((w) => w.includes('超限')))
  shared.hard = true
  shared.calls = 0
  assert.equal(quote(s, request(104)).blocked, true)
})

test('余额不足不产生成本，充值后重复请求按每次结果正确收费且不重写拦截记录', () => {
  const s = demo()
  const count = s.entries.length
  const denial = place(s, request(105))
  const req = requestOf(denial)
  assert.equal(denial.response, null)
  assert.equal(denial.billNo, null)
  assert.equal(denial.fee, 0)
  assert.equal(place(s, req).blocked, true)
  assert.equal(s.entries.length, count)
  const payload = { authId: 105, sum: 1, ref: 'RETRY-PAY' }
  assert.equal(review(s, submit(s, '充值', payload, '充值'), true), '')
  const first = place(s, req),
    miss = place(s, { ...req, hit: false }),
    second = place(s, req)
  assert.equal(first.requestNo, second.requestNo)
  assert.equal(first.origin, denial.id)
  assert.notEqual(first.id, second.id)
  assert.equal(first.response.反欺诈评分, 735)
  assert.equal(first.fee, 350000)
  assert.equal(miss.fee, 0)
  assert.equal(second.fee, 350000)
  assert.equal(second.after, 300000)
  assert.equal(s.entries.length, count + 3)
  assert.deepEqual(quote(s, req).used, { calls: 5, paid: 4, people: 2, total: 1400000 })
  assert.equal(denial.blocked, true)
  assert.equal(denial.after, 0)
  assert.throws(() => place(s, { ...req, authId: 101 }), /不匹配/)
  byId(s.accounts, 105).apiIds = []
  assert.equal(canReadResult(s, first), false)
  assert.equal(place(s, req).response, null)
})
test('提额后用原参数再次查询，重新选价并服从新的限额', () => {
  const s = demo(),
    o = place(s, request(106))
  const req = requestOf(o)
  assert.ok(o.blocked)
  const changed = { ...s.rules.find((r) => r.authId === 106), calls: 4, priceMode: 'custom', contractPrice: 0.16 }
  assert.equal(review(s, submit(s, '调用策略', changed, '提额'), true), '')
  assert.equal(place(s, req).fee, 160000)
  assert.equal(place(s, req).fee, 160000)
  assert.equal(place(s, req).blocked, true)
  assert.equal(quote(s, req).used.calls, 4)
})
test('后付费不使用钱包，接口计费标记与查得独立，阶段首尾及阶段外正确取价', () => {
  const s = demo(),
    req = request(105, 43),
    before = s.entries.length
  const o = place(s, { ...req, hit: false, apiCharged: true })
  assert.equal(o.status, '待结算')
  assert.equal(o.reserve, 0)
  assert.equal(o.fee, 120000)
  assert.equal(o.after, 0)
  assert.equal(s.entries.length, before)
  assert.equal(place(s, { ...req, hit: true, apiCharged: false }).fee, 0)
  for (const date of ['2026-12-01', '2026-12-31']) assert.equal(quote(s, { ...req, date }).fee, 120000)
  assert.equal(quote(s, { ...req, date: '2027-01-01' }).fee, 160000)
  const plan = copy(byId(s.plans, 6))
  plan.stages.push({ dates: ['2026-12-31', '2027-02-01'], price: 0.09 })
  assert.match(validatePlan(plan), /不能重叠/)
  const accountRule = { ...freshRule(0, 105, apis[2]), settlement: 'prepaid' }
  s.rules.push(accountRule)
  assert.equal(quote(s, req).blocked, true)
})
test('查询、查得、按人折扣与限时折扣独立累计，叠加取低价', () => {
  const s = demo(),
    req = request(108, 42)
  const plan = byId(s.plans, 7)
  plan.standard = 'query'
  plan.limit = 2
  assert.equal(place(s, { ...req, hit: false }).fee, 300000)
  assert.equal(place(s, req).fee, 80000)
  assert.equal(place(s, req).fee, 300000)
  plan.first = 'calls'
  plan.limit = 5
  assert.equal(place(s, { ...req, success: false }).fee, 80000)
  assert.equal(place(s, req).fee, 300000)
  plan.timed = true
  plan.discountDates = ['2026-12-16', '2026-12-16']
  plan.timedPrice = 0.1
  plan.first = 'people'
  plan.identity = 'document'
  plan.firstPrice = 0.05
  plan.limit = 1
  assert.equal(place(s, { ...req, person: '样例甲（换号）' }).fee, 50000)
  plan.identity = 'phone'
  assert.equal(place(s, { ...req, person: '样例甲（换号）' }).fee, 100000)
  plan.timedPrice = 0
  assert.equal(place(s, req).fee, 0)
  plan.identity = ''
  assert.match(validatePlan(plan), /人员识别/)
})

test('全局、项目级方案不能越界绑定，项目方案不能用作整个账户的默认值', () => {
  const s = demo()
  const r = copy(s.rules.find((r) => r.authId === 101))
  r.planId = 6
  assert.match(review(s, submit(s, '调用策略', r, '不属于该项目'), true), /不可使用/)
  const p = copy(s.plans.find((p) => p.id === 2))
  p.projectId = 11
  assert.match(review(s, submit(s, '计价方案', p, '缩小范围'), true), /解除/)
  assert.equal(quote(s, request(101)).plan.id, 2)
})
test('方案专款以账户及方案 ID 隔离，先扣专款，再扣通用余额', () => {
  const s = demo(),
    a = byId(s.accounts, 101),
    before = a.balance
  const deposit = submit(s, '充值', { authId: 101, planId: 2, ref: 'PLAN-TOPUP', sum: 0.25 }, '方案专款')
  assert.equal(review(s, deposit, true), '')
  assert.equal(a.balance, before)
  assert.equal(quote(s, request(106)).dedicated, 0)
  assert.equal(quote(s, request(101, 42)).dedicated, 0)
  assert.equal(place(s, request(101)).dedicatedCost, 180000)
  const o = place(s, request(101))
  assert.equal(o.dedicatedCost, 70000)
  assert.equal(a.pockets[2], 0)
  assert.equal(a.balance, before - 110000)
  const entries = s.entries.filter((e) => e.ref === o.id)
  assert.deepEqual(
    entries.map((e) => e.delta).sort((a, b) => a - b),
    [-110000, -70000]
  )
  assert.ok(entries.every((e) => e.authId === 101 && e.plan.id === 2))
})
test('小时、日、周、月、季度、年与多周期分界，结束时刻属于下一期', () => {
  const time = '2026-12-16 15:00'
  for (const [freq, start, until] of [
    ['6h', '2026-12-16 12:00', '2026-12-16 18:00'],
    ['D', '2026-12-16 00:00', '2026-12-17 00:00'],
    ['W', '2026-12-14 00:00', '2026-12-21 00:00'],
    ['W-MON', '2026-12-15 00:00', '2026-12-22 00:00'],
    ['MS', '2026-12-01 00:00', '2027-01-01 00:00'],
    ['3MS', '2026-10-01 00:00', '2027-01-01 00:00'],
    ['QS', '2026-10-01 00:00', '2027-01-01 00:00'],
    ['YS', '2026-01-01 00:00', '2027-01-01 00:00'],
  ]) {
    const spec = parseFreq(freq)
    assert.deepEqual(bucket(time, spec), { start, until })
    assert.equal(bucket(until, spec).start, until)
  }
  assert.equal(bucket('2024-02-29 08:00', parseFreq('MS')).until, '2024-03-01 00:00')
  for (const bad of ['0h', 'D-MON', '-2D', '1000MS', 'abc']) assert.throws(() => parseFreq(bad))
})
test('跨时段人数去重，汇总金额与有效明细相等，重复投递不重复汇总', () => {
  const s = demo()
  const sample = s.orders.find((o) => o.authId === 101 && o.apiId === 41)
  indexOrder(s.hourly, sample)
  const active = s.orders.filter((o) => !o.blocked)
  for (const code of ['h', '2D', '2W-MON', '3MS', '2QS', '2YS']) {
    const bills = rollup(s.hourly, parseFreq(code))
    assert.equal(
      bills.reduce((a, b) => a + b.calls, 0),
      active.length
    )
    assert.equal(
      bills.reduce((a, b) => a + b.total, 0),
      usage(active).total
    )
    for (const b of bills) {
      const orders = active.filter(
        (o) =>
          o.authId === b.authId &&
          o.apiId === b.apiId &&
          o.prepaid === b.prepaid &&
          o.time >= b.start &&
          o.time < b.until
      )
      assert.equal(orders.length, b.calls)
      assert.equal(b.people, new Set(orders.map((o) => o.subjectKey)).size)
      assert.equal(
        b.lines.reduce((n, l) => n + l.total, 0),
        b.total
      )
    }
  }
})

test('可直接用任意周期的账单编号查询，不依赖上一个汇总结果中的订单清单', () => {
  const s = demo()
  for (const code of ['h', '6h', '2D', 'W', '2W-SUN', 'W-MON', 'MS', '3MS', '2QS', 'YS']) {
    for (const bill of rollup(s.hourly, parseFreq(code))) {
      const freq = billFrequency(bill.billNo.toLowerCase())
      assert.equal(freq.code, bill.freq)
      const rows = s.orders.filter((o) => orderBillNo(o, freq) === bill.billNo)
      assert.deepEqual(rows.map((o) => o.id).sort(), [...bill.orderIds].sort())
      assert.equal(usage(rows).total, bill.total)
    }
  }
  assert.equal(billFrequency('BD-0D-2026120100-102-81-P'), null)
  assert.equal(billFrequency('Q123456'), null)
  const denied = s.orders.find((o) => o.blocked)
  assert.equal(orderBillNo(denied, parseFreq('2W-SUN')), null)
})
test('双周账单查询使用可编辑的起止时间，区间含开始不含结束', () => {
  const range = ['2026-12-07 00:00', '2026-12-21 00:00']
  assert.ok(inOrderRange({ time: range[0] }, range))
  assert.ok(!inOrderRange({ time: range[1] }, range))
  assert.ok(inOrderRange({ time: range[1] }, null))
  const s = demo()
  const b = 'BD-2W-SUN-2026120700-102-81-P'
  const req = { authId: 102, apiId: 41, person: '样例乙' }
  const orders = () => s.orders.filter((o) => inOrderRange(o, range) && orderBillNo(o, billFrequency(b)) === b)
  assert.equal(usage(orders()).total, 1500000)
  place(s, req)
  assert.equal(usage(orders()).total, 1700000)
})

test('收件人解析批量分隔符、显示姓名、去重与无效地址', () => {
  const list = recipientList([
    '财务部 <Finance@example.com>，audit@example.com;finance@example.com\nops@example.org',
    'team@example.org reports@example.org',
  ])
  assert.deepEqual(list, [
    '财务部 <Finance@example.com>',
    'audit@example.com',
    'ops@example.org',
    'team@example.org',
    'reports@example.org',
  ])
  assert.equal(mailbox(list[0]).address, 'Finance@example.com')
  assert.equal(recipientError(list), '')
  assert.ok(recipientError([]))
  assert.equal(recipientError([], false), '')
  for (const value of [
    'user',
    'a..b@example.com',
    '<a@.com>',
    'ops@-invalid.com',
    'a@test.example\r\nBcc: other@example.com',
  ])
    assert.ok(recipientError(recipientList([value])))
})
test('邮件与工作簿共用同一份账单，跨月不漏算，日内重查只增加调用次数与实际费用', () => {
  const s = demo(),
    authId = 101,
    apiId = 42
  const original = place(s, { authId, apiId, date: '2026-10-15', hour: 6 })
  place(s, { ...requestOf(original), date: '2026-10-15', hour: 18 })
  const b = rollup(s.hourly, parseFreq('YS')).find(
    (b) => b.authId === authId && b.apiId === apiId && b.start.startsWith('2026')
  )
  const data = buildStatement(
    { ...b, itemName: '多头查询费', projectName: '贷前审批', apiName: '多头查询', payment: '后付费' },
    byId(s.accounts, authId)
  )
  const rows = data.preview.billing.rows
  assert.equal(rows[0].requests, b.calls - 1)
  assert.equal(rows[0].calls, b.calls)
  assert.equal(rows[0].charged, b.paid)
  assert.equal(amount(Number(rows[0].amount)), b.total)
  assert.deepEqual(
    rows.filter((r) => r.kind === 'month').map((r) => r.month),
    ['2026-12', '2026-11', '2026-10', '2026-03']
  )
  assert.equal(
    data.sheets[2].rows.reduce((n, r) => n + amount(r[7]), 0),
    b.total
  )
  assert.equal(
    data.sheets[3].rows.reduce((n, r) => n + amount(r[7]), 0),
    b.total
  )
  assert.throws(() => buildStatement(b, byId(s.accounts, 102)), /客户/)
  assert.throws(() => buildStatement({ ...b, total: b.total + 1 }, byId(s.accounts, authId)), /不符/)
})

test('版本仅在审批通过后生效，保留原价、差异和发布历史，恢复生成新版本', () => {
  const s = demo(),
    plan = byId(s.plans, 1),
    key = resourceKey('计价方案', plan)
  assert.equal(discountLabel(plan), '')
  const draft = submit(s, '计价方案', { ...plan, tiers: [{ end: null, price: 0.42 }] }, '议价', {
    draft: true,
    comment: '更新标准价',
  })
  assert.equal(draft.status, '草稿')
  assert.equal(s.versions[key].length, 1)
  assert.equal(review(s, draft, true), '请勿重复审批')
  assert.equal(publishDraft(s, draft), '')
  assert.equal(plan.tiers[0].price, 0.35)
  assert.deepEqual(
    differences(draft.before, draft.fields)
      .filter((f) => f.changed)
      .map((f) => f.key),
    ['单价']
  )
  assert.equal(review(s, draft, true), '')
  assert.equal(plan.version, 2)
  assert.equal(plan.tiers[0].price, 0.42)
  const prior = s.versions[key][1]
  assert.equal(prior.snapshot.tiers[0].price, 0.35)
  const restore = submit(s, '计价方案', prior.snapshot, '恢复原价', { restore: 1 })
  assert.equal(plan.version, 2)
  assert.equal(review(s, restore, true), '')
  assert.equal(plan.version, 3)
  assert.equal(plan.tiers[0].price, 0.35)
  assert.deepEqual(
    s.versions[key].map((v) => v.snapshot.tiers[0].price),
    [0.35, 0.42, 0.35]
  )
  assert.equal(s.versions[key][0].requestId, restore.id)
  assert.deepEqual(
    s.events.filter((e) => e.key === key).map((e) => e.action),
    ['恢复并发布 V3', '提交审批', '审批通过 V2', '提交审批', '保存草稿']
  )
})
test('同资源冲突被拒绝，独立资源可以分别审批，驳回和取消不增加版本', () => {
  const s = demo(),
    r = copy(s.rules.find((r) => r.authId === 101)),
    key = resourceKey('调用策略', r)
  const a = submit(s, '调用策略', { ...r, paid: 88 }, '调整额度'),
    b = submit(s, '调用策略', { ...r, paid: 99 }, '并发修改')
  const independent = submit(s, '账户授权', { ...accountConfig(s.accounts[1]), warn: 0 }, '另一账户修改')
  assert.equal(review(s, a, true), '')
  assert.equal(review(s, independent, true), '')
  assert.match(review(s, b, true), /新版本/)
  assert.equal(review(s, b, false, '请重新提交'), '')
  assert.equal(s.events[0].comment, '请重新提交')
  const c = submit(s, '调用策略', { ...r, paid: 10 }, '待撤回')
  assert.equal(cancelRequest(s, c, '撤回额度申请'), '')
  assert.equal(c.status, '已取消')
  assert.match(review(s, c, true), /重复/)
  assert.equal(s.rules.find((x) => x.authId === 101).paid, 88)
  assert.equal(s.versions[key].length, 2)
})
test('恢复授权不回滚余额和调用量，历史订单保留原策略版本', () => {
  const s = demo(),
    a = s.accounts[0],
    initial = accountConfig(a),
    before = a.balance
  const x = submit(s, '账户授权', { ...initial, stop: false }, '调整预警')
  assert.equal(review(s, x, true), '')
  const order = place(s, request(a.id))
  assert.ok(order.fee > 0)
  const history = s.versions[resourceKey('账户授权', a)]
  assert.equal(Object.hasOwn(history[0].snapshot, 'balance'), false)
  assert.equal(review(s, submit(s, '账户授权', history[1].snapshot, '恢复授权', { restore: 1 }), true), '')
  assert.equal(a.balance, before - order.fee)
  assert.equal(a.version, 3)
  assert.equal(a.stop, true)
  assert.equal(quote(s, request(a.id)).used.calls, 4)
  const rule = s.rules.find((r) => r.authId === a.id)
  assert.equal(review(s, submit(s, '调用策略', { ...rule, paid: 60 }, '提额'), true), '')
  assert.equal(order.checks.find((c) => c.chosen).version, 1)
  assert.equal(rule.version, 2)
})
