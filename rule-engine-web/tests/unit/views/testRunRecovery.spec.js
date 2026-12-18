import { shallowMount, flushPromises } from '@test-utils'
import TestRunRecords from '@/views/test/TestRunRecords.vue'
import { clearCurrentUser, setCurrentUser } from '@/security/permissionState'
import { getTestRun, listTestRuns, resumeTestRun } from '@/api/testRuns'

vi.mock('@/api/testRuns', () => ({
  getTestRun: vi.fn(), listTestRuns: vi.fn(), resumeTestRun: vi.fn(),
}))

const interrupted = { rowNo: 2, traceId: '0002-A', status: 'INTERRUPTED', attemptNo: 1, canResume: true, reason: '执行中断' }
const completed = { rowNo: 1, traceId: '0001-A', status: 'COMPLETED', attemptNo: 1, canResume: false, reason: '已执行成功' }
const task = { id: 'run-1', targetType: 'RULE', targetName: '规则甲', projectId: '8', mode: 'PRODUCTION',
  batch: true, status: 'INTERRUPTED', rowCount: 3, request: { rows: [{ n: 1 }, { n: 2 }, { n: 3 }] },
  canResume: true, recoveries: [completed, interrupted] }
let panel, confirm

async function open(detail = task, review = false) {
  listTestRuns.mockResolvedValue({ data: { records: detail ? [detail] : [], total: detail ? 1 : 0 } })
  getTestRun.mockResolvedValue({ data: detail })
  confirm = vi.fn().mockResolvedValue('confirm')
  panel = shallowMount(TestRunRecords, { props: { projectId: '8', review },
    mocks: { $confirm: confirm, $message: { success: vi.fn(), error: vi.fn() } } })
  await flushPromises()
  if (detail) await panel.vm.inspect(detail)
  return panel.vm
}

afterEach(() => {
  panel.unmount()
  clearCurrentUser()
  vi.clearAllMocks()
})

test('按追踪号查询从首页开始，详情只允许操作匹配的订单，审批列表不带追踪号', async () => {
  const vm = await open(null)
  vm.page = 3
  vm.traceId = '  0001-A '
  await vm.search()
  expect(listTestRuns).toHaveBeenLastCalledWith(expect.objectContaining({ review: false, projectId: '8', pageNum: 1, traceId: '0001-A' }))
  getTestRun.mockResolvedValueOnce({ data: task })
  await vm.inspect(task)
  expect(vm.recoveryRows).toEqual([completed])
  await vm.resume(vm.detail.recoveries[1])
  expect(confirm).not.toHaveBeenCalled()
  vm.close()
  await panel.setProps({ review: true })
  await vm.load()
  expect(listTestRuns.mock.lastCall[0].traceId).toBeUndefined()
})

test.each(['QUEUED', 'WAITING_EXTERNAL', 'FAILED_RETRYABLE', 'INTERRUPTED'])('可恢复的 %s 订单确认后只续指定行，重复点击、取消均不发起额外请求', async status => {
  const attemptNo = status === 'QUEUED' ? 0 : 1
  const vm = await open({ ...task, recoveries: [completed, { ...interrupted, status, attemptNo }] })
  const row = vm.detail.recoveries[1]
  confirm.mockRejectedValueOnce('cancel')
  await vm.resume(row)
  expect(resumeTestRun).not.toHaveBeenCalled()
  resumeTestRun.mockResolvedValueOnce({ data: { id: task.id, status: 'RUNNING' } })
  getTestRun.mockResolvedValueOnce({ data: { ...task, status: 'RUNNING', canResume: false } })
  await Promise.all([vm.resume(row), vm.resume(row)])
  expect(confirm.mock.lastCall[0]).toContain('0002-A')
  expect(confirm.mock.lastCall[0]).toContain('第 2 笔')
  expect(confirm.mock.lastCall[0]).toContain('计费')
  expect(resumeTestRun).toHaveBeenCalledExactlyOnceWith(task.id, '0002-A', attemptNo)
  expect(vm.detail.status).toBe('RUNNING')
  expect(vm.canResume(row)).toBe(false)
  expect(panel.emitted('restore')).toBeUndefined()
})

test.each([
  ['离线', { mode: 'OFFLINE' }], ['未知记录', { status: 'UNKNOWN' }], ['未获授权', { canResume: false }],
  ['已完成', { status: 'COMPLETED' }], ['审批视图', {}, {}, true], ['行被禁止', {}, { canResume: false }],
  ['无追踪号', {}, { traceId: '  ' }], ['成功行', {}, { status: 'COMPLETED' }], ['未知行', {}, { status: 'UNKNOWN' }],
  ['已取消行', {}, { status: 'CANCELLED' }], ['仍在执行', {}, { status: 'RUNNING' }],
  ['尝试序号缺失', {}, { attemptNo: null }], ['其他项目', { projectId: '9' }],
  ['成功的回执', {}, { status: 'SUCCEEDED' }], ['终态失败', {}, { status: 'FAILED_FINAL' }],
])('%s 禁止恢复，即使其他标志允许', async (_, overrides, row = {}, review = false) => {
  const vm = await open({ ...task, ...overrides, recoveries: [{ ...interrupted, ...row }] }, review)
  await vm.resume(vm.detail.recoveries[0])
  expect(confirm).not.toHaveBeenCalled()
  expect(resumeTestRun).not.toHaveBeenCalled()
})

test('确认期间详情关闭、行被替换或实验项目权限收回，不得恢复', async () => {
  const vm = await open({ ...task, targetType: 'EXPERIMENT' })
  await vm.resume({ ...interrupted, traceId: 'unrelated' })
  expect(confirm).not.toHaveBeenCalled()
  const row = vm.detail.recoveries[1]
  const pending = vm.resume(row)
  setCurrentUser({ userId: 'u1', permissions: ['rule:edit', 'rule:submit', 'experiment:edit', 'experiment:submit', 'approval:submit'],
    projectPermissionOverrides: { 8: { 'experiment:edit': 'DENY' } } })
  await pending
  expect(vm.canResume(row)).toBe(false)
  clearCurrentUser()
  const leaving = vm.resume(row)
  vm.close()
  await leaving
  expect(confirm).toHaveBeenCalledTimes(2)
  expect(resumeTestRun).not.toHaveBeenCalled()
})

test('恢复响应丢失时禁止沿用旧状态重放，必须重新查询', async () => {
  const vm = await open()
  const row = vm.detail.recoveries[1]
  resumeTestRun.mockRejectedValueOnce(new Error('恢复请求超时'))
  await vm.resume(row)
  await vm.resume(row)
  expect(resumeTestRun).toHaveBeenCalledTimes(1)
  expect(vm.canResume(row)).toBe(false)
  expect(vm.recoveryError).toContain('恢复请求超时')
})

test.each([{ rowNo: 3 }, { attemptNo: 2 }, { traceId: 'different' }])('确认时原订单已变动 %j，不能沿用旧确认', async changed => {
  const vm = await open({ ...task, recoveries: [{ ...interrupted }] })
  const row = vm.detail.recoveries[0]
  const pending = vm.resume(row)
  Object.assign(row, changed)
  await pending
  expect(confirm).toHaveBeenCalledTimes(1)
  expect(resumeTestRun).not.toHaveBeenCalled()
})

test('打开大批次时优先定位可恢复行和该行的原始输入', async () => {
  const rows = Array.from({ length: 25 }, (_, i) => ({ n: i + 1 }))
  const recoveries = rows.map(({ n }) => ({ ...(n === 23 ? interrupted : completed), rowNo: n, traceId: 'row-' + n }))
  const vm = await open({ ...task, recoveries, rowCount: rows.length, request: { rows } })
  expect(vm.recoveryPage).toBe(3)
  expect(vm.recoveryPageRows.map(row => row.rowNo)).toEqual([21, 22, 23, 24, 25])
  expect(JSON.parse(vm.inputJson)).toEqual({ n: 23 })
})
