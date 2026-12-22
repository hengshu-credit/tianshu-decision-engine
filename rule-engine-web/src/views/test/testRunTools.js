import { formatDashboardTime } from '@/utils/dashboardFilters'
import { stringifyExactJson } from '@/utils/exactJson'
import { hasPermission } from '@/security/permissionState'
import { downloadTestRun } from '@/api/testRuns'

export function offlineDefaults() {
  // 仅新建单笔、载入旧用例时调用。上传及历史数据必须沿用原值。
  return {
    create_time: formatDashboardTime(new Date()),
    trace_id: crypto.randomUUID?.() || Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join(''),
  }
}

// 任务已停止派发并不代表每笔生产调用都已取得终态回执。
export const pendingReceipt = run => run?.mode === 'PRODUCTION'
  && (run.status === 'COMPLETED' || run.status === 'INTERRUPTED' && run.canResume === false)
  && (run.hasUnknown || run.recoveries?.some(row => row.status === 'UNKNOWN'))

export const runStatusLabel = status => ({
  UNKNOWN: '状态待核实', PENDING: '待审批', APPROVED: '已通过', REJECTED: '已驳回', CANCELLED: '已取消',
  RUNNING: '执行中', COMPLETED: '已完成', FAILED: '执行失败', EXPIRED: '已过期',
  INTERRUPTED: '已中断', QUEUED: '未执行', WAITING_EXTERNAL: '等待外部结果', FAILED_RETRYABLE: '失败待重试',
  IN_PROGRESS: '执行中', SUCCEEDED: '成功', FAILED_FINAL: '失败', FINAL: '历史记录',
})[status] || status

export function runStatusType(status) {
  if (['APPROVED', 'COMPLETED', 'SUCCEEDED'].includes(status)) return 'success'
  if (['FAILED', 'REJECTED', 'FAILED_FINAL'].includes(status)) return 'danger'
  return ['PENDING', 'RUNNING', 'IN_PROGRESS', 'INTERRUPTED', 'FAILED_RETRYABLE', 'WAITING_EXTERNAL', 'UNKNOWN'].includes(status) ? 'warning' : 'info'
}

export function allowsRunAction(scope, action) {
  const module = scope.targetType === 'EXPERIMENT' ? 'experiment' : 'rule'
  return hasPermission(module + ':' + action, scope)
    && (action === 'edit' || hasPermission('approval:' + action, scope))
}

export function validateRunRows(rows, offline) {
  if (!rows.length) throw new Error('请先准备测试数据')
  if (rows.length > 500) throw new Error('每批最多 500 笔')
  const ids = new Map()
  rows.forEach((row, index) => {
    const prefix = '第 ' + (index + 1) + ' 笔'
    if (!offline) {
      const system = ['trace_id', 'create_time', '__route_random'].find(key => Object.hasOwn(row, key))
      if (system) throw new Error(prefix + '包含离线字段 ' + system + '，生产调用仅可填写业务入参')
      return
    }
    if (!row.create_time) throw new Error(prefix + '请填写进件时间 create_time')
    const id = row.trace_id
    if (typeof id !== 'string' || !id.trim() || id !== id.trim()) throw new Error(prefix + '的 trace_id 须为无首尾空格的非空文本')
    if (!ids.has(id)) ids.set(id, [])
    ids.get(id).push(index + 1)
  })
  for (const [id, lines] of ids) {
    if (lines.length > 1) throw new Error(id + ' 在本批第 ' + lines.join('、') + ' 笔重复，请更正 trace_id')
  }
}

export function showCell(value) {
  if (value === undefined) return '—'
  if (value === null) return '空值'
  return typeof value === 'string' && value !== '' ? value : stringifyExactJson(value)
}

export function saveWorkbook(blob, name) {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(blob)
  link.download = name + '.xlsx'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}

export async function downloadRunResult(run) {
  const response = await downloadTestRun(run.id)
  saveWorkbook(response.data, '测试结果-' + run.id)
}
