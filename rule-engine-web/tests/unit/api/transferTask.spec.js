import { afterEach, expect, it, vi } from 'vitest'
import request from '@/api/request'
import { executeTransferTask, startActivity } from '@/api/transferTask'
import { transferProjectSet } from '@/api/transfer'

vi.mock('@/api/request', () => ({ default: vi.fn() }))

afterEach(() => { vi.useRealTimers(); vi.resetAllMocks() })

it('三路上传允许乱序确认，缺块失败时不提交，重试只补传缺块', async () => {
  const sent = []
  let fail
  let tasks = 0
  let active = 0
  let peak = 0
  const missing = new Promise((resolve, reject) => { fail = reject })
  request.mockImplementation(async config => {
    if (config.url.endsWith('/uploads')) return { data: { uploadId: 'file', partSize: 4 } }
    if (config.method === 'put') {
      const index = Number(config.url.split('/').at(-1))
      sent.push(index)
      peak = Math.max(peak, ++active)
      try {
        if (index === 1 && sent.length < 4) await missing
        else await Promise.resolve()
      } finally { active-- }
      return {}
    }
    if (config.method === 'post') {
      tasks++
      expect(config.data.uploadId).toBe('file')
      return { data: config.data.taskId }
    }
    return { data: { status: 'SUCCESS', actions: [], result: {} } }
  })
  const file = new File(['0123456789abcdefgh'], 'multi.zip')
  const activity = startActivity('读取清单')
  const first = executeTransferTask({ operation: 'INSPECT' }, file, activity)
  await vi.waitFor(() => expect(activity.traffic.done).toBe(14))
  expect(peak).toBe(3)
  expect(tasks).toBe(0)
  fail(new Error('中断'))
  await expect(first).rejects.toThrow('中断')
  expect(tasks).toBe(0)
  await executeTransferTask({ operation: 'INSPECT' }, file, startActivity('继续上传'))
  expect(sent).toEqual([0, 1, 2, 3, 4, 1])
  expect(tasks).toBe(1)
})

it('分块精确覆盖文件，确认导入复用已预检的上传，切换身份后重新上传', async () => {
  let uploads = 0
  const chunks = []
  const tasks = []
  request.mockImplementation(async config => {
    if (config.url.endsWith('/uploads')) return { data: { uploadId: String(++uploads), partSize: 4 } }
    if (config.method === 'put') {
      chunks.push([config.url, config.data.size])
      return {}
    }
    if (config.method === 'post') {
      tasks.push(config.data)
      return { data: config.data.taskId }
    }
    return { data: { status: 'SUCCESS', actions: [], result: { applied: true } } }
  })
  const file = new File(['0123456789'], 'sample.project-set.zip')
  const targets = { A: '9007199254740993' }
  await transferProjectSet(file, null, startActivity('预检'), 98, true, targets)
  const selections = { A: { 'RULE:1': 'checked' }, B: {} }
  await transferProjectSet(file, 'digest', startActivity('导入'), 98, true, targets, selections)
  expect(request.mock.calls.find(([config]) => config.url.endsWith('/uploads'))[0].params).toEqual({ size: 10, name: 'sample.project-set.zip' })
  expect(tasks.map(t => [t.operation, t.digest, t.options])).toEqual([
    ['SET_PREVIEW', null, { updateFunctions: true, setTargets: targets }], ['SET_PLAN_SUBMIT', 'digest', { updateFunctions: true, setTargets: targets, setOverwriteSelections: selections }],
  ])
  expect(chunks).toEqual([[0, 4], [1, 4], [2, 2]].map(([i, size]) => ['/rule/transfer/uploads/1/' + i, size]))
  expect(tasks.map(t => t.uploadId)).toEqual(['1', '1'])
  expect(tasks[1].taskId).not.toBe(tasks[0].taskId)
  window.dispatchEvent(new Event('tianshu:identity-change'))
  await executeTransferTask({ operation: 'SET_PREVIEW' }, file, startActivity('预检'))
  expect(uploads).toBe(2)
  expect(tasks[2].uploadId).toBe('2')
})

it('同步项目合集预检与导入携带同一更新选项，旧调用默认关闭', async () => {
  const file = new File(['zip'], 's.project-set.zip')
  await transferProjectSet(file)
  await transferProjectSet(file, null, null, 98, true, { A: '7' })
  await transferProjectSet(file, 'digest', null, 98, true, { A: '7' }, {})
  expect(request.mock.calls.map(([config]) => [
    config.url, config.data.get('updateFunctions'), config.data.get('digest'), JSON.parse(config.data.get('setTargets')), config.data.get('setOverwriteSelections'),
  ])).toEqual([
    ['/rule/transfer/project-set/preview', 'false', null, {}, null],
    ['/rule/transfer/project-set/preview', 'true', null, { A: '7' }, null],
    ['/rule/transfer/project-set/plans/submit', 'true', 'digest', { A: '7' }, '{}'],
  ])
})

it('提交回包丢失时接回同一任务，按游标追加真实动作并保留失败进度', async () => {
  vi.useFakeTimers()
  const submissions = []
  const cursors = []
  request.mockImplementation(async config => {
    if (config.method === 'post') {
      submissions.push(config.data.taskId)
      if (submissions.length === 1) throw Object.assign(new Error('连接中断'), { code: 'ERR_NETWORK' })
      return { data: config.data.taskId }
    }
    cursors.push(config.params.after)
    return { data: cursors.length === 1
      ? { status: 'RUNNING', actions: [{ id: '15', time: 1234, progress: 50, message: '读取配置' }] }
      : { status: 'FAILED', actions: [{ id: '18', time: 2345, progress: 70, message: '校验摘要' }], result: { message: '摘要不符' } } }
  })
  const activity = startActivity('导出配置')
  const failure = expect(executeTransferTask({ operation: 'EXPORT' }, null, activity)).rejects.toThrow('摘要不符')
  await vi.runAllTimersAsync()
  await failure
  expect(submissions).toHaveLength(2)
  expect(submissions[0]).toBe(submissions[1])
  expect(cursors).toEqual(['0', '15'])
  expect(activity.entries.slice(-2)).toEqual([{ time: 1234, message: '读取配置' }, { time: 2345, message: '校验摘要' }])
  expect(activity.percent).toBe(68)
})
