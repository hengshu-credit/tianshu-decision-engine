import { normalizeVarType } from '@/constants/conditionOperators'
import { operationPrecedence } from '@/utils/contentOperation'

const operators = new Set(['+', '-', '*', '>', '>=', '<', '<=', '==', '!=', '&&', '||'])
const errorAt = (path, detail) => new Error(path + ' · ' + detail)

function scalar(value, type, path) {
  if (type === 'STRING' && typeof value === 'string') return value
  if (type === 'BOOLEAN' && [true, false, 'true', 'false'].includes(value)) return value === true || value === 'true'
  if (type === 'NUMBER' && (typeof value === 'number' || typeof value === 'string' && /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(value.trim()))) {
    const number = Number(value)
    if (Number.isFinite(number) && (!Number.isInteger(number) || Number.isSafeInteger(number))) return number
  }
  throw errorAt(path, '请填写有效的' + ({ NUMBER: '数值', BOOLEAN: '布尔值', STRING: '文本' }[type] || type))
}

function calculate(op, a, b, path) {
  if (typeof a !== typeof b) throw errorAt(path, '左右操作数的类型不同')
  if (op === '==') return a === b
  if (op === '!=') return a !== b
  if (typeof a === 'boolean' && op === '&&') return a && b
  if (typeof a === 'boolean' && op === '||') return a || b
  if (typeof a === 'string' && op === '+') return a + b
  if (typeof a === 'number') {
    switch (op) {
      case '>': return a > b
      case '>=': return a >= b
      case '<': return a < b
      case '<=': return a <= b
      case '+': return scalar(a + b, 'NUMBER', path)
      case '-': return scalar(a - b, 'NUMBER', path)
      case '*': return scalar(a * b, 'NUMBER', path)
    }
  }
  throw errorAt(path, '该运算与样例类型不兼容')
}

function prepare(root) {
  const fields = new Map()
  function visit(node, path) {
    if (!node) throw errorAt(path, '缺少操作数')
    if (node.kind === 'OPERATION') {
      if (!node.terms?.length) throw errorAt(path, '缺少运算项')
      const pending = [], values = []
      function combine() {
        const { op, location } = pending.pop()
        const right = values.pop(), left = values.pop()
        values.push(samples => {
          const first = left(samples)
          if (op === '&&' && first === false || op === '||' && first === true) return first
          return calculate(op, first, right(samples), location)
        })
      }
      node.terms.forEach((term, i) => {
        const location = path + '.terms[' + i + ']'
        if (i) {
          if (!operators.has(term.operator)) throw errorAt(location, '此运算尚不支持本地试算')
          while (pending.length && operationPrecedence(pending.at(-1).op) >= operationPrecedence(term.operator)) combine()
          pending.push({ op: term.operator, location })
        }
        values.push(visit(term.operand, location + '.operand'))
      })
      while (pending.length) combine()
      return values[0]
    }
    const type = node.valueType ? normalizeVarType(node.valueType) : ''
    if (node.kind === 'LITERAL') {
      const value = scalar(node.value, type, path)
      return () => value
    }
    // 字段只从本次手填样例取值。函数、名单、子规则和固定版本取值均不进入执行器。
    if (!['PATH', 'REFERENCE'].includes(node.kind) || node.versionMode === 'FIXED' ||
        ['EXTERNAL_API', 'MODEL', 'FUNCTION', 'RULE', 'LIST', 'CONSTANT'].includes(node.refType)) {
      throw errorAt(path, '本地试算支持字面量、手填字段及纯运算')
    }
    const code = node.code || node.value
    if (!code || !['NUMBER', 'BOOLEAN', 'STRING'].includes(type)) throw errorAt(path, '请选择带有数值、布尔或文本类型的样例字段')
    const identity = node.refId == null ? '' : String(node.refType) + ':' + node.refId
    const previous = fields.get(code)
    if (previous && (previous.valueType !== type || previous.identity !== identity))
      throw errorAt(path, '同名样例字段的类型或绑定不同，请核对配置')
    fields.set(code, { scriptName: code, label: node.label || code, valueType: type, identity })
    return samples => scalar(Object.hasOwn(samples, code) ? samples[code] : undefined, type, path)
  }
  const evaluate = visit(root, '$')
  return { fields: [...fields.values()], evaluate }
}

export const describeLocalTrial = root => prepare(root).fields
export const evaluateLocalTrial = (root, samples) => prepare(root).evaluate(samples)
