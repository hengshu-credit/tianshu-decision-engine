import request from '@/api/request'
import { prepareNative } from '@/assistant/engineActions'

vi.unmock('@/api/variable')
vi.unmock('@/api/project')
vi.unmock('@/api/definition')
vi.unmock('@/api/function')
vi.unmock('@/api/experiment')
vi.unmock('@/api/model')
vi.unmock('@/api/pythonModel')
vi.unmock('@/api/datasource')
vi.unmock('@/api/dataObject')
vi.unmock('@/api/database')
vi.unmock('@/api/billing')
vi.unmock('@/api/sftp')
vi.unmock('@/api/ruleList')

const environmentVersionId = 'ad9b'.repeat(16)
const file = new File(['def score(data): return 1'], 'model.py')
const args = { modelCode: 'Test', modelName: '助手验证', projectId: '7', python: { environmentVersionId } }

beforeEach(() => vi.clearAllMocks())

test('助手使用实际 Python 环境版本，检查和上传共用本轮取消信号及长超时', async () => {
  const controller = new AbortController()
  const { signal } = controller
  request.post.mockResolvedValueOnce({ data: { candidates: [{ target: 'model:score' }] } })
  const task = await prepareNative('prepare_model_upload', args, file, null, signal)
  expect(request.post).toHaveBeenCalledWith('/rule/model/python-inspect', expect.any(FormData),
    expect.objectContaining({ signal, timeout: 1800000 }))
  request.mockResolvedValueOnce({ data: { id: 22 } })
  const guard = vi.fn()
  await task.commit(guard)
  expect(guard).toHaveBeenCalledOnce()
  const [config] = request.mock.calls.at(-1)
  expect(config).toMatchObject({ url: '/rule/model/upload', method: 'post', timeout: 1800000 })
  expect(config.signal).toBe(signal)
  expect(JSON.parse(config.data.get('pythonConfig'))).toMatchObject({
    environmentVersionId, entrypoint: { target: 'model:score' },
  })
  controller.abort()
  expect(config.signal.aborted).toBe(true)
})

test('原生任务在文件选定后取消时不再发起模型写入', async () => {
  const controller = new AbortController()
  const task = await prepareNative('prepare_model_upload', args, new File(['fixture'], 'model.pmml'), null, controller.signal)
  controller.abort()
  const guard = vi.fn()
  await expect(task.commit(guard)).rejects.toMatchObject({ name: 'AbortError' })
  expect(guard).not.toHaveBeenCalled()
  expect(request).not.toHaveBeenCalled()
})

test('助手不将普通资源主键当作 Python 环境版本', async () => {
  const invalid = { ...args, python: { target: 'model:score', environmentVersionId: '12' } }
  await expect(prepareNative('prepare_model_upload', invalid, file)).rejects.toThrow('Python 环境版本')
  expect(request).not.toHaveBeenCalled()
})
