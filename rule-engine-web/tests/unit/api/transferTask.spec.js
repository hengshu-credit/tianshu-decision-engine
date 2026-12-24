import { afterEach, expect, it, vi } from 'vitest'
import request from '@/api/request'
import { downloadTransfer, executeTransferTask, saveTransferDownload, startActivity, transferSize } from '@/api/transferTask'
import { transferProjectSet } from '@/api/transfer'
import { PLATFORM_CODES } from '@/utils/platformResponse'

vi.mock('@/api/request', () => ({ default: vi.fn() }))

afterEach(() => { vi.useRealTimers(); vi.resetAllMocks() })

it('超过 4 GiB 的文件按服务端分块大小上传，精确覆盖尾块且不读取整包', async () => {
  const partSize = 1024 * 1024
  const size = 2 ** 32 + 37
  const file = {
    name: 'models.zip', size,
    slice: (start, end) => ({ start, size: Math.min(size, end) - start }),
  }
  const chunks = []
  request.mockImplementation(async config => {
    if (config.url.endsWith('/uploads')) {
      expect(config.params).toEqual({ name: file.name, size })
      return { data: { uploadId: 'models', partSize } }
    }
    if (config.method === 'put') {
      chunks[Number(config.url.split('/').at(-1))] = config.data
      return {}
    }
    if (config.method === 'post') {
      expect(config.data.uploadId).toBe('models')
      return { data: config.data.taskId }
    }
    return { data: { status: 'SUCCESS', actions: [], result: { members: [] } } }
  })
  await executeTransferTask({ operation: 'INSPECT' }, file, startActivity('读取清单'))
  expect(chunks).toEqual(Array.from({ length: 4097 }, (_, i) => ({ start: i * partSize, size: i === 4096 ? 37 : partSize })))
  expect(transferSize(size)).toBe('4.0 GiB')
})

it('空文件不申请上传，大文件以服务端返回的有效限制为准', async () => {
  const inspect = size => executeTransferTask({ operation: 'INSPECT' }, { size, name: 'large.zip' }, startActivity('读取清单'))
  await expect(inspect(0)).rejects.toThrow('配置包为空')
  expect(request).not.toHaveBeenCalled()
  request.mockRejectedValueOnce(new Error('已超过服务端上限'))
  await expect(inspect(2 ** 35)).rejects.toThrow('已超过服务端上限')
  expect(request).toHaveBeenCalledTimes(1)
})

it('大包和重下均由浏览器使用原任务下载，保留会话鉴权且不生成整包 Blob', async () => {
  const activity = startActivity('导出配置')
  const size = 2 ** 32 + 37
  request.mockResolvedValueOnce({ data: 'ok' }).mockResolvedValueOnce({ data: { status: 'SUCCESS', actions: [], result: { size } } })
  const response = await executeTransferTask({ operation: 'EXPORT' }, null, activity)
  const id = request.mock.calls[0][0].data.taskId
  expect(activity.downloadId).toBe(id)
  expect(activity.downloadSize).toBe(size)
  expect(request).toHaveBeenCalledTimes(2)
  const retry = await downloadTransfer(id, startActivity('重新下载'), activity.downloadSize)
  expect(request).toHaveBeenCalledTimes(2)
  try {
    for (const packageResponse of [response, retry]) {
      expect(saveTransferDownload(packageResponse)).toMatchObject({ file: 'tianshu-resource-transfer.zip', size })
    }
    const frames = Array.from(document.querySelectorAll('iframe'))
    expect(frames.map(frame => frame.getAttribute('src'))).toEqual(Array(2).fill('/api/rule/transfer/tasks/' + id + '/download'))
  } finally {
    window.dispatchEvent(new Event('tianshu:identity-change'))
  }
  expect(document.querySelector('iframe')).toBeNull()
})

it('版本迁移保留文件名，下载被拒绝时在页面提示并清除下载容器', async () => {
  const onError = vi.fn()
  const file = 'MODEL-32-v4.zip'
  const response = await downloadTransfer('denied', startActivity('迁移此版本'), 2 ** 30)
  saveTransferDownload(response, { file, onError })
  const frame = document.querySelector('iframe')
  expect(frame.getAttribute('src')).toBe('/api/rule/transfer/tasks/denied/download?versionFile=MODEL-32-v4.zip')
  const error = { ...PLATFORM_CODES.LOGIN_REQUIRED, detail: '会话权限已变更，请重新登录' }
  Object.defineProperty(frame, 'contentDocument', { value: { URL: frame.src, body: { textContent: JSON.stringify(error) } } })
  frame.dispatchEvent(new Event('load'))
  expect(onError).toHaveBeenCalledWith(expect.stringContaining(error.detail))
  expect(frame.isConnected).toBe(false)
})

it('小包与旧版回执继续通过请求拦截器处理下载进度和错误', async () => {
  const data = new Blob(['zip'])
  request.mockImplementation(async config => {
    config.onDownloadProgress({ loaded: 3, total: 3 })
    return { data }
  })
  for (const size of [3, undefined]) {
    const activity = startActivity('下载')
    expect(await downloadTransfer('source', activity, size)).toEqual({ data })
    expect(activity.traffic).toMatchObject({ done: 3, total: 3 })
  }
  expect(request).toHaveBeenCalledTimes(2)
  expect(request).toHaveBeenCalledWith(expect.objectContaining({ url: '/rule/transfer/tasks/source/download', responseType: 'blob' }))
  request.mockRejectedValueOnce(new Error('无权下载该配置包'))
  await expect(downloadTransfer('source', startActivity('下载'), 3)).rejects.toThrow('无权下载该配置包')
})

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
  await transferProjectSet(file, null, startActivity('预检'), 98, targets, true)
  await transferProjectSet(file, 'digest', startActivity('导入'), 98, targets, true)
  expect(request.mock.calls.find(([config]) => config.url.endsWith('/uploads'))[0].params).toEqual({ size: 10, name: 'sample.project-set.zip' })
  expect(tasks.map(t => [t.operation, t.digest, t.options])).toEqual([
    ['SET_PREVIEW', null, { setTargets: targets, skipTestCases: true }], ['SET_PLAN_SUBMIT', 'digest', { setTargets: targets, skipTestCases: true }],
  ])
  expect(chunks).toEqual([[0, 4], [1, 4], [2, 2]].map(([i, size]) => ['/rule/transfer/uploads/1/' + i, size]))
  expect(tasks.map(t => t.uploadId)).toEqual(['1', '1'])
  expect(tasks[1].taskId).not.toBe(tasks[0].taskId)
  window.dispatchEvent(new Event('tianshu:identity-change'))
  await executeTransferTask({ operation: 'SET_PREVIEW' }, file, startActivity('预检'))
  expect(uploads).toBe(2)
  expect(tasks[2].uploadId).toBe('2')
})

it('同步项目合集预检与导入携带一致目标和用例选项，不再提供覆盖参数', async () => {
  const file = new File(['zip'], 's.project-set.zip')
  await transferProjectSet(file)
  await transferProjectSet(file, null, null, 98, { A: '7' }, true)
  await transferProjectSet(file, 'digest', null, 98, { A: '7' }, true)
  expect(request.mock.calls.map(([config]) => [
    config.url, config.data.get('updateFunctions'), config.data.get('skipTestCases'), config.data.get('digest'), JSON.parse(config.data.get('setTargets')), config.data.get('setOverwriteSelections'),
  ])).toEqual([
    ['/rule/transfer/project-set/preview', null, null, null, {}, null],
    ['/rule/transfer/project-set/preview', null, 'true', null, { A: '7' }, null],
    ['/rule/transfer/project-set/plans/submit', null, 'true', 'digest', { A: '7' }, null],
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
