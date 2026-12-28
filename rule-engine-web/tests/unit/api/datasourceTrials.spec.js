vi.unmock('@/api/datasource')
import request from '@/api/request'
import { createApiConfigTrial, listApiConfigTrials, getApiConfigTrial, resumeApiConfigTrial, cancelApiConfigTrial, invokeApiConfigPreview, previewApiConfigRequest } from '@/api/datasource'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'

test('草稿试运行通过独立会话ID继续/取消，查询保持GET，创建保留幂等键和原配置', async () => {
  vi.clearAllMocks()
  const body = { requestKey: '781a71be-a6aa-43c1-865e-70a6c9a5be24', config: { id: null, datasourceId: 2, apiCode: 'Exact_Code' }, params: { 原字段名: 'value' } }
  await createApiConfigTrial(body)
  await listApiConfigTrials()
  await getApiConfigTrial('trial-a')
  await resumeApiConfigTrial('trial-a')
  await cancelApiConfigTrial('trial-a')
  expect(request.mock.calls.map(([config]) => config)).toEqual([
    { url: '/rule/datasource/api-config/trials', method: 'post', data: JSON.stringify(body), headers: { 'Content-Type': 'application/json' } },
    { url: '/rule/datasource/api-config/trials', method: 'get' },
    { url: '/rule/datasource/api-config/trials/trial-a', method: 'get' },
    { url: '/rule/datasource/api-config/trials/trial-a/resume', method: 'post', data: {} },
    { url: '/rule/datasource/api-config/trials/trial-a/cancel', method: 'post', data: {} },
  ])
})

test('接口预览、试调用和草稿试运行发送原始数字，固定用例执行回包不舍入', async () => {
  request.mockClear()
  const source = '{"customer":{"id":9007199254740993},"score":0.12345678901234567890}'
  const body = { config: { id: 8 }, params: parseExactJson(source) }
  await previewApiConfigRequest(8, body, true)
  await invokeApiConfigPreview(8, body)
  await createApiConfigTrial(body)
  expect(request).toHaveBeenCalledTimes(3)
  for (const [config] of request.mock.calls) {
    expect(config.headers['Content-Type']).toBe('application/json')
    expect(config.data).toBe('{"config":{"id":8},"params":' + source + '}')
  }
  for (const [config] of request.mock.calls.slice(0, 2)) {
    expect(stringifyExactJson(config.transformResponse[0]('{"data":' + source + '}').data)).toBe(source)
  }
})
