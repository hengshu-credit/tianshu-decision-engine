import { it, expect, vi } from 'vitest'
import request from '@/api/request'
import { testVariable } from '@/api/variable'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { compareResourceCase, parseCaseChecks } from '@/utils/resourceTestCases'
import { normalizeTestResult } from '@/utils/testResult'

vi.unmock('@/api/variable')

it('变量用例执行使用上下文规则的原始 ID，输入和结果均保留长整数', async () => {
  const text = '{"id":9007199254740993,"rate":0.1234567890123456789}'
  await testVariable('9223372036854775806', parseExactJson(text), '9223372036854775807')
  const config = request.mock.calls.at(-1)[0]
  expect(config).toMatchObject({
    url: '/rule/variable/9223372036854775806/test', method: 'post',
    data: text, headers: { 'Content-Type': 'application/json' }, params: { rootDefinitionId: '9223372036854775807' },
  })
  const result = normalizeTestResult(config.transformResponse[0]('{"data":{"inputParams":' + text + ',"resolvedValue":9007199254740993}}'))
  expect(stringifyExactJson(result.inputParams)).toBe(text)
  expect(compareResourceCase(result, parseCaseChecks('[{"path":["output"],"op":"eq","value":9007199254740993}]'))).toBe(true)
})
