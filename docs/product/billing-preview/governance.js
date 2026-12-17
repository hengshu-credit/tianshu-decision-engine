// 将正式审批列表及动作组件接到内存示例，不在评审页加载线上路由和 API。
import { byId, projects, review, publishDraft, cancelRequest } from './model.mjs'
let context
export function connectWorkspace(handlers) {
  context = handlers
}
export default {
  currentRoute: { value: { path: '/approval', query: {} } },
  push(path) {
    context.open((typeof path === 'string' ? path : path.path).split('/').pop())
  },
}
export async function getProjectOption(id) {
  return { data: byId(projects, Number(id)) }
}
export async function getDefinition() {
  return { data: null }
}
function tasks() {
  return context.state().reviews.map((r) => {
    const project = byId(projects, r.payload.projectId)
    const action = r.restore ? 'RESTORE' : r.created ? 'CREATE' : 'UPDATE'
    return {
      id: r.id,
      requestNo: r.id,
      projectId: project?.id || 0,
      resourceType: 'BILLING_CONFIG',
      resourceCode: r.object.code,
      resourceName: r.kind + ' · ' + r.object.name,
      changeSummary: r.label + ' · ' + r.summary,
      applicant: '演示申请人',
      submitTime: r.submitted,
      action,
      status: { 草稿: 'EDITING', 待审批: 'PENDING', 已通过: 'APPROVED', 已驳回: 'REJECTED', 已取消: 'CANCELLED' }[
        r.status
      ],
      submittedSnapshotJson: JSON.stringify({
        projectId: project?.id || 0,
        projectCode: project?.code,
        projectName: project?.name,
      }),
    }
  })
}
export async function getGovernanceSummary() {
  const all = tasks(),
    pending = all.filter((x) => x.status === 'PENDING').length
  return {
    data: {
      pendingCount: pending,
      myDraftCount: all.filter((r) => r.status === 'EDITING').length,
      myRequestCount: all.length,
      completedCount: all.filter((r) => !['PENDING', 'EDITING'].includes(r.status)).length,
    },
  }
}
export async function listGovernanceRequests({
  taskScope,
  resourceType,
  status,
  action,
  pageNum = 1,
  pageSize = 10,
  keyword,
}) {
  const all = tasks().filter(
    (x) =>
      (!resourceType || x.resourceType === resourceType) &&
      (!status || x.status === status) &&
      (!action || x.action === action) &&
      (taskScope !== 'COMPLETED' || !['PENDING', 'EDITING'].includes(x.status)) &&
      (taskScope !== 'PENDING' || x.status === 'PENDING') &&
      (!keyword ||
        [x.requestNo, x.changeSummary, x.resourceName, x.resourceCode]
          .join(' ')
          .toLowerCase()
          .includes(keyword.toLowerCase()))
  )
  return { data: { total: all.length, records: all.slice((pageNum - 1) * pageSize, pageNum * pageSize) } }
}
async function finish(id, comment, action) {
  const s = context.state()
  const item = byId(s.reviews, id)
  if (!item) throw new Error('找不到审批记录')
  const error =
    action === 'cancel'
      ? cancelRequest(s, item, comment)
      : action === 'submit'
        ? publishDraft(s, item, comment)
        : review(s, item, action === 'approve', comment)
  if (error) throw new Error(error)
  item.comment = comment
  const data = byId(tasks(), id)
  setTimeout(() => context.done(item), 0)
  return { data }
}
export const approveGovernanceRequest = (id, comment) => finish(id, comment, 'approve')
export const rejectGovernanceRequest = (id, comment) => finish(id, comment, 'reject')
export const cancelGovernanceRequest = (id, comment) => finish(id, comment, 'cancel')
export const submitGovernanceRequest = (id, comment) => finish(id, comment, 'submit')
