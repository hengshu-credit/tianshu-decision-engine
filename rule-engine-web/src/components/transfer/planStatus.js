const labels = {
  PENDING: '待审批', READY: '审批通过，等待执行', STAGED: '正在执行',
  APPLIED: '执行完成', FAILED: '审批通过，执行失败', REJECTED: '已驳回', CANCELLED: '已取消'
}
export const planStatusLabel = status => labels[status] || status
