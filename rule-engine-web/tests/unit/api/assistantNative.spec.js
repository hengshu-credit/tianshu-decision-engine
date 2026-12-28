import request from '@/api/request'
import { aiNativePluginMarket, restartAiNativePluginMarket } from '@/api/assistant'

test('原生连接和重启等待服务端整个初始化周期及回执，透传取消信号，不自动重放重启', async () => {
  const signal = new AbortController().signal
  const expected = { inlineError: true, timeout: 16 * 60 * 1000, signal }
  request.get.mockResolvedValueOnce({ data: { channel: 'current' } })
  await aiNativePluginMarket(signal)
  expect(request.get).toHaveBeenCalledWith('/rule/ai/plugins/native', expected)
  expect(request.get).toHaveBeenCalledOnce()
  // 公共夹具中 get / post 共用同一个调用记录。
  request.post.mockClear().mockRejectedValueOnce(Error('timeout'))
  await expect(restartAiNativePluginMarket('current', signal)).rejects.toThrow('timeout')
  expect(request.post).toHaveBeenCalledWith('/rule/ai/plugins/native/restart', { channel: 'current' }, expected)
  expect(request.post).toHaveBeenCalledOnce()
})
