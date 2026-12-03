import { changeTestInput, inputObject, inputAt } from '@/utils/designerTestInputs'
import { stringifyExactJson } from '@/utils/exactJson'

test('编辑嵌套数值保留未声明字段、大整数、显式空和缺失状态', () => {
  const field = { scriptName: '申请.金额', fieldType: 'NUMBER' }
  const original = '{"申请":{"金额":0,"其他":false},"ID":9007199254740993}'
  const updated = changeTestInput(original, field, 'VALUE', '9007199254740995')
  expect(stringifyExactJson(inputObject(updated))).toBe('{"申请":{"金额":9007199254740995,"其他":false},"ID":9007199254740993}')
  expect(inputAt(inputObject(changeTestInput(updated, field, 'NULL')),field.scriptName)).toBeNull()
  expect(inputAt(inputObject(changeTestInput(updated, field, 'MISSING')),field.scriptName)).toBeUndefined()
  expect(() => changeTestInput(updated, field, 'VALUE', '2x')).toThrow()
  expect(() => changeTestInput('{"申请":null}', field, 'VALUE', '2')).toThrow()
})

test('保持原样的带点键与 JSON 类型', () => {
  const field = { scriptName: 'Mixed.Case', fieldType: 'BOOLEAN' }
  expect(inputObject(changeTestInput('{"Mixed.Case":null}', field, 'VALUE', 'false'))).toEqual({ 'Mixed.Case': false })
})
