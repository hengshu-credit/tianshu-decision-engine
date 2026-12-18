import { runStatusLabel } from './testRunTools'

const terminal = new Set(['SUCCEEDED', 'FAILED_FINAL', 'NO_ROUTE'])
export const statusLabel = status => ({
  NO_ROUTE: '未匹配分组', NOT_RUN: '未执行', MISSING: '结果未记录',
})[status] || runStatusLabel(status)

export function batchMode(record) {
  return record.mode || record.request?.mode
}

function statusOf(result, state, taskStatus, production) {
  if (state && state !== 'FINAL' && state !== 'COMPLETED') return state
  if (result?.success || state === 'COMPLETED') return 'SUCCEEDED'
  if (result?.executionStatus === 'NO_ROUTE') return 'NO_ROUTE'
  if (production && ['QUEUED', 'RUNNING', 'IN_PROGRESS', 'INTERRUPTED', 'WAITING_EXTERNAL', 'FAILED_RETRYABLE',
    'UNKNOWN', 'CANCELLED'].includes(result?.executionStatus)) return result.executionStatus
  if (result) return 'FAILED_FINAL'
  if (taskStatus === 'CANCELLED') return 'CANCELLED'
  if (taskStatus === 'RUNNING') return 'QUEUED'
  if (taskStatus === 'COMPLETED') return 'MISSING'
  return 'NOT_RUN'
}

// 按批次的原始行序关联输入、终态结果和生产恢复状态。旧版响应只按原数组顺序返回。
export function batchRows(record) {
  const input = record.request?.rows || []
  const results = record.results || []
  const production = batchMode(record) === 'PRODUCTION'
  const byRow = new Map()
  const recovery = new Map((record.recoveries || []).map(row => [row.rowNo, row]))
  results.forEach((result, index) => {
    const meta = record.rowMeta?.[index]
    byRow.set(meta?.rowNo ?? index + 1, { result, meta })
  })
  const total = record.rowCount ?? record.summary?.total ?? Math.max(input.length, results.length)
  return Array.from({ length: total }, (_, i) => {
    const rowNo = i + 1
    const { result, meta } = byRow.get(rowNo) || {}
    const order = production ? recovery.get(rowNo) : null
    const status = statusOf(result, order?.status || meta?.status, record.status, production)
    const done = terminal.has(status)
    const submitted = input[i]
    const entryTime = production ? meta?.startedAt : submitted?.create_time
    const traceId = production ? order?.traceId ?? result?.traceId : submitted?.trace_id ?? result?.traceId
    return {
      rowNo, status, traceId, input: submitted, result, done,
      bucket: !done ? 'remaining' : status === 'SUCCEEDED' ? 'success' : 'failed',
      time: entryTime == null ? '' : String(entryTime).replace('T', ' '),
      duration: done && status !== 'NO_ROUTE' && result?.executeTimeMs >= 0 ? result.executeTimeMs : null,
      attempt: order?.attemptNo ?? result?.attemptNo,
      reason: (!done && order?.reason) || result?.errorMessage || (!done ? statusLabel(status) : ''),
    }
  })
}

export function batchCounts(rows) {
  const counts = { total: rows.length, success: 0, failed: 0, remaining: 0 }
  for (const row of rows) counts[row.bucket]++
  counts.completed = counts.success + counts.failed
  return counts
}

export function batchTiming(rows) {
  const durations = rows.map(row => row.duration).filter(n => n != null).sort((a,b) => a-b)
  return { count: durations.length, avgMs: durations.length ? durations.reduce((sum,n) => sum+n,0)/durations.length : null,
    p95Ms: durations[Math.ceil(durations.length * 0.95) - 1] }
}

export function batchPeriods(rows) {
  const periods = new Map()
  const days = new Set(rows.filter(row => row.time).map(row => row.time.slice(0,10)))
  const length = days.size <= 1 ? 13 : days.size <= 90 ? 10 : 7
  for (const row of rows) {
    const period = row.time ? row.time.slice(0,length) + (length === 13 && row.time.length >= 13 ? ':00' : '') : '时间未记录'
    if (!periods.has(period)) periods.set(period, [])
    periods.get(period).push(row)
  }
  return [...periods].sort(([a],[b]) => a.localeCompare(b)).map(([period, items]) => ({
    period, ...batchCounts(items), ...batchTiming(items), rowNumbers: new Set(items.map(row => row.rowNo)),
  }))
}
