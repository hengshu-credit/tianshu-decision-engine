import { describeLocalTrial, evaluateLocalTrial } from '@/utils/localExpressionTrial'

const amount = { kind: 'REFERENCE', code: '申请.金额', refId: 7, refType: 'VARIABLE', valueType: 'NUMBER' }
const literal = value => ({ kind: 'LITERAL', value: String(value), valueType: 'NUMBER' })
const compare = { kind: 'OPERATION', terms: [{ operand: amount }, { operator: '>', operand: literal(100) }] }

describe('管理配置本地试算', () => {
  test('同一个带类型样例字段可验证大于和等于阈值', () => {
    expect(describeLocalTrial(compare)).toEqual([expect.objectContaining({ scriptName: '申请.金额', valueType: 'NUMBER' })])
    expect(evaluateLocalTrial(compare, { '申请.金额': 101 })).toBe(true)
    expect(evaluateLocalTrial(compare, { '申请.金额': 100 })).toBe(false)
    expect(() => evaluateLocalTrial(compare, { '申请.金额': null })).toThrow(/terms\[0\]/)
  })
  test('算术优先级与嵌套分组保留，非纯节点指出具体位置', () => {
    const terms = [{ operand: literal(2) }, { operator: '+', operand: literal(3) }, { operator: '*', operand: literal(4) }]
    expect(evaluateLocalTrial({ kind: 'OPERATION', terms }, {})).toBe(14)
    terms[2].operand = { kind: 'FUNCTION', functionId: 1, args: [] }
    expect(() => describeLocalTrial({ kind: 'OPERATION', terms })).toThrow(/terms\[2\]/)
  })
  test('布尔短路不读取无须计算的样例，拒绝同名但身份不同的字段', () => {
    const left = { kind: 'LITERAL', valueType: 'BOOLEAN', value: 'false' }
    expect(evaluateLocalTrial({ kind: 'OPERATION', terms: [{ operand: left }, { operator: '&&', operand: compare }] }, {})).toBe(false)
    expect(() => describeLocalTrial({ kind: 'OPERATION', terms: [{ operand: amount }, { operator: '==', operand: { ...amount, refId: 8 } }] })).toThrow(/terms\[1\]/)
  })
})
