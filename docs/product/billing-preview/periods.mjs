// 本地演示按北京时间的民用日历分桶，用 UTC 日期函数避免浏览器所在时区影响结果。
export const units = { h: '小时', D: '日', W: '周', MS: '月', QS: '季度', YS: '年' }
export const weekEnds = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT']
const hour = 3600000,
  day = 24 * hour
const anchors = {
  H: 'h',
  D: 'D',
  W: 'W',
  M: 'MS',
  MS: 'MS',
  ME: 'MS',
  Q: 'QS',
  QS: 'QS',
  QE: 'QS',
  Y: 'YS',
  YS: 'YS',
  YE: 'YS',
}
export function parseFreq(raw) {
  const m = /^([1-9]\d{0,2})?(H|D|W|M[SE]?|Q[SE]?|Y[SE]?)(?:-(SUN|MON|TUE|WED|THU|FRI|SAT))?$/.exec(
    String(raw).trim().toUpperCase()
  )
  if (!m || (m[3] && m[2] !== 'W')) throw new Error('请输入 1 至 999 个周期，如 6h、2D、2W-SUN、3MS、QS、YS')
  const unit = anchors[m[2]],
    n = Number(m[1] || 1),
    end = m[3] || 'SUN'
  return { unit, n, end, code: (n === 1 ? '' : n) + unit + (unit === 'W' ? '-' + end : '') }
}
const fmt = (ms) => new Date(ms).toISOString().slice(0, 13).replace('T', ' ') + ':00'
export function bucket(time, freq) {
  const { unit, n, end } = freq
  const now = Date.parse(time.replace(' ', 'T') + 'Z')
  let start, until
  if (['h', 'D', 'W'].includes(unit)) {
    const size = n * { h: hour, D: day, W: day * 7 }[unit]
    const base = unit === 'W' ? Date.UTC(1970, 0, 5 + weekEnds.indexOf(end)) : 0
    start = base + Math.floor((now - base) / size) * size
    until = start + size
  } else {
    const d = new Date(now)
    const length = n * { MS: 1, QS: 3, YS: 12 }[unit]
    const offset = (d.getUTCFullYear() - 1970) * 12 + d.getUTCMonth()
    const month = Math.floor(offset / length) * length
    start = Date.UTC(1970, month, 1)
    until = Date.UTC(1970, month + length, 1)
  }
  return { start: fmt(start), until: fmt(until) }
}
export function billId(o, freq, start) {
  return [
    'BD',
    freq.code,
    start.replace(/\D/g, '').slice(0, 10),
    o.authId,
    o.billingId,
    o.prepaid ? 'P' : 'M',
  ].join('-')
}
// 按用户输入的账单编号解析统计周期；同一查询可能属于月账单，也可能属于双周等账单。
export function billFrequency(keyword) {
  const match = /^BD-([1-9]?\d{0,2}[a-z]+(?:-[a-z]{3})?)-\d{10}-\d+-\d+-[PM]$/i.exec(keyword.trim())
  if (!match) return null
  try {
    return parseFreq(match[1])
  } catch {
    return null
  }
}
export function orderBillNo(order, freq) {
  if (order.blocked) return null
  if (!freq) return order.billNo
  return billId(order, freq, bucket(order.time, freq).start)
}
export function inOrderRange(order, range) {
  return !range?.length || (order.time >= range[0] && order.time < range[1])
}
export function indexOrder(map, o) {
  if (o.blocked) return
  const k = JSON.stringify([
    o.time,
    o.authId,
    o.projectId,
    o.apiId,
    o.billingId,
    o.plan.id,
    o.plan.version,
    o.prepaid,
    o.checks.map((c) => [c.scope, c.authId, c.projectId, c.apiId]),
  ])
  if (!map.has(k)) {
    const { time, authId, projectId, apiId, billingId, plan, checks, prepaid, name, code } = o
    map.set(k, {
      time,
      authId,
      projectId,
      apiId,
      billingId,
      plan,
      checks,
      prepaid,
      name,
      code,
      calls: 0,
      hits: 0,
      paid: 0,
      total: 0,
      subjects: new Set(),
      ids: new Set(),
      requests: new Set(),
      lowest: null,
      highest: null,
    })
  }
  const row = map.get(k)
  if (!row.ids.has(o.id)) {
    row.calls++
    if (o.hit) row.hits++
    if (o.fee > 0) row.paid++
    row.total += o.fee
    row.subjects.add(o.subjectKey)
    row.ids.add(o.id)
    row.requests.add(o.requestNo)
    if (o.fee > 0) {
      row.lowest = Math.min(row.lowest ?? o.fee, o.fee)
      row.highest = Math.max(row.highest ?? o.fee, o.fee)
    }
  }
}
export function rollup(map, freq, accept = () => true) {
  const bills = new Map()
  for (const h of map.values()) {
    if (!accept(h)) continue
    const { start, until } = bucket(h.time, freq)
    const id = billId(h, freq, start)
    if (!bills.has(id))
      bills.set(id, {
        id,
        billNo: id,
        start,
        until,
        freq: freq.code,
        authId: h.authId,
        apiId: h.apiId,
        projectId: h.projectId,
        billingId: h.billingId,
        prepaid: h.prepaid,
        name: h.name,
        code: h.code,
        calls: 0,
        hits: 0,
        paid: 0,
        total: 0,
        subjects: new Set(),
        orderIds: [],
        hours: [],
        lines: new Map(),
      })
    const b = bills.get(id)
    b.hours.push(h)
    b.calls += h.calls
    b.hits += h.hits
    b.paid += h.paid
    b.total += h.total
    for (const subject of h.subjects) b.subjects.add(subject)
    for (const id of h.ids) b.orderIds.push(id)
    const key = h.plan.id + '-' + h.plan.version
    if (!b.lines.has(key)) b.lines.set(key, { plan: h.plan, calls: 0, hits: 0, paid: 0, total: 0 })
    const line = b.lines.get(key)
    line.calls += h.calls
    line.hits += h.hits
    line.paid += h.paid
    line.total += h.total
  }
  return Array.from(bills.values(), (b) => ({ ...b, people: b.subjects.size, lines: [...b.lines.values()] })).sort(
    (a, b) => b.start.localeCompare(a.start) || a.authId - b.authId
  )
}
