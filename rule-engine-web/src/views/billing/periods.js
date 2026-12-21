// 账期预览按北京时间的民用日历分桶，用 UTC 日期函数避免浏览器所在时区影响结果。
export const units = { h: '小时', D: '日', W: '周', MS: '月', QS: '季度', YS: '年' }
export const weekEnds = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT']
const hour = 3600000,
  day = 24 * hour
export const billingToday = () => new Date(Date.now() + 8 * hour).toISOString().slice(0, 10)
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
