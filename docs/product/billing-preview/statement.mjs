import { fullName, money, standards } from './model.mjs'

const decimal = (n) =>
  (n / 1e6)
    .toFixed(6)
    .replace(/(\.\d\d)0+$/, '$1')
    .replace(/(\.\d{2,}?)0+$/, '$1')
const price = (row) =>
  row.lowest == null
    ? '—'
    : row.lowest === row.highest
      ? row.lowest / 1e6
      : row.lowest / 1e6 + '–' + row.highest / 1e6
function totals() {
  return { calls: 0, paid: 0, requests: 0, total: 0, hits: 0, lowest: null, highest: null }
}
function add(target, source) {
  for (const k of ['calls', 'paid', 'total', 'hits']) target[k] += source[k]
  if (source.lowest != null) {
    target.lowest = Math.min(target.lowest ?? source.lowest, source.lowest)
    target.highest = Math.max(target.highest ?? source.highest, source.highest)
  }
}
function line(kind, month, product, r) {
  return {
    kind,
    month,
    product,
    requests: r.requests,
    calls: r.calls,
    charged: r.paid,
    price: kind === 'product' ? price(r) : '—',
    amount: decimal(r.total),
  }
}
function section(groups, key) {
  if (!groups.has(key)) groups.set(key, totals())
  return groups.get(key)
}
// 邮件和附件只使用该账单命中的小时数据。相同请求号在同一产品、同一天只计一次请求。
export function buildStatement(bill, account) {
  if (!bill.hours.length || account.id !== bill.authId) throw new Error('找不到客户对应的账单')
  const days = new Map(),
    months = new Map(),
    total = totals()
  for (const h of bill.hours) {
    if (
      h.authId !== bill.authId ||
      h.projectId !== bill.projectId ||
      h.billingId !== bill.billingId ||
      h.apiId !== bill.apiId ||
      h.prepaid !== bill.prepaid ||
      h.time < bill.start ||
      h.time >= bill.until
    )
      throw new Error('明细超出当前账单范围')
    const d = section(days, h.time.slice(0, 10))
    d.ids ??= new Set()
    for (const id of h.requests) d.ids.add(id)
    d.requests = d.ids.size
    add(d, h)
  }
  const daily = [...days].sort(([a], [b]) => b.localeCompare(a))
  for (const [date, d] of daily) {
    const m = section(months, date.slice(0, 7))
    for (const group of [m, total]) {
      add(group, d)
      group.requests += d.requests
    }
  }
  if (
    total.calls !== bill.calls ||
    total.paid !== bill.paid ||
    total.total !== bill.total ||
    total.hits !== bill.hits
  )
    throw new Error('账单金额或次数与明细不符，请重新查询')
  const rows = [line('total', '本期合计', '—', total)]
  for (const [month, m] of months) {
    rows.push(line('month', month, '月度合计', m), line('product', month, bill.itemName, m))
  }
  const span = bill.start + ' 至 ' + bill.until
  const period = bill.freq === 'MS' ? bill.start.slice(0, 7) : span
  const title = period + ' 数据服务账单'
  const payment = bill.prepaid ? '预充值已扣' : '后付费应收'
  const preview = {
    recipient: account.name + '团队',
    title,
    text:
      '您好！随信附上' +
      bill.projectName +
      '项目的' +
      bill.apiName +
      '服务账单，账期为 ' +
      span +
      '（北京时间，不含结束时刻），共 1 项产品，结算币种为 CNY。请核对下列费用，逐日明细见附件。',
    billing: {
      currency: 'CNY',
      rows,
      summary:
        '本期查得 ' + bill.hits + ' 次，查询 ' + bill.people + ' 人，' + payment + ' ' + money(bill.total) + '。',
    },
  }
  const name = '数据服务账单_' + bill.billNo + '.xlsx'
  const sheets = [
    {
      name: '计费产品清单',
      title: fullName(account) + ' · ' + title,
      headers: [
        '序号',
        '项目名称',
        '项目编码',
        '计费名称',
        '计费编码',
        '规则名称',
        '规则编码',
        '计费单价',
        '币种',
        '结算方式',
      ],
      rows: [
        [
          1,
          bill.projectName,
          bill.projectCode,
          bill.itemName,
          bill.itemCode,
          bill.apiName,
          bill.apiCode,
          price(total),
          'CNY',
          bill.payment,
        ],
      ],
    },
    {
      name: '月度账单',
      title: span + '（北京时间，结束时刻不含）',
      headers: [
        '币种',
        '统计日期',
        '项目名称',
        '计费名称',
        '请求次数',
        '调用次数',
        '计费次数',
        '计费单价',
        '账单费用',
        '备注',
      ],
      rows: rows.map((r) => [
        'CNY',
        r.kind === 'total' ? span : r.month,
        bill.projectName,
        r.kind === 'total' ? '本期合计' : r.product,
        r.requests,
        r.calls,
        r.charged,
        r.price,
        Number(r.amount),
        r.kind === 'product' ? bill.itemCode : payment,
      ]),
    },
    {
      name: '日账单明细',
      title: bill.billNo,
      headers: [
        '统计日期',
        '项目名称',
        '计费名称',
        '请求次数',
        '调用次数',
        '计费次数',
        '计费价格',
        '账单费用',
        '币种',
        '查得次数',
      ],
      rows: daily.map(([date, d]) => [
        date,
        bill.projectName,
        bill.itemName,
        d.requests,
        d.calls,
        d.paid,
        price(d),
        d.total / 1e6,
        'CNY',
        d.hits,
      ]),
    },
    {
      name: '方案明细',
      title: bill.billNo,
      headers: [
        '方案编码',
        '方案名称',
        '版本',
        '计费标准',
        '调用次数',
        '查得次数',
        '计费次数',
        '账单费用',
        '币种',
      ],
      rows: bill.lines.map((l) => [
        l.plan.code,
        l.plan.name,
        'V' + l.plan.version,
        standards[l.plan.standard],
        l.calls,
        l.hits,
        l.paid,
        l.total / 1e6,
        'CNY',
      ]),
    },
  ]
  return { name, preview, sheets }
}
