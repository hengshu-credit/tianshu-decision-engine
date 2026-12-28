import { compareDecimalText, requireRangeBounds } from './conditionRange'
import { exactNumberText, isExactNumber, parseExactJson, stringifyExactJson } from './exactJson'
import { resourcePermission } from '@/security/builtinPermissions'
import { hasPermission } from '@/security/permissionState'

export const caseKinds = { RULE: '规则', VARIABLE: '变量', MODEL: '模型', API: '外数接口', FUNCTION: '函数' }
const modules = { RULE: 'rule', VARIABLE: 'variable', MODEL: 'model', API: 'datasource', FUNCTION: 'function' }

export function canEditCase(row) {
  if (!row || !modules[row.type] || row.systemConstant || row.varSource === 'CONSTANT') return false
  return hasPermission(resourcePermission(modules[row.type], { ...row, id: row.ownerId }, 'edit'))
}

export function caseScope(row) {
  if (row.scope === 'GLOBAL' || !row.projectId) return '全局'
  return row.projectName || '项目 #' + row.projectId
}

export function parseCaseInput(text) {
  const params = parseExactJson(text)
  if (!params || typeof params !== 'object' || Array.isArray(params) || isExactNumber(params)) throw new Error('输入参数必须是 JSON 对象')
  return params
}

export function parseCaseChecks(text) {
  const checks = parseExactJson(text)
  if (!Array.isArray(checks) || !checks.length) throw new Error('请至少配置一个预期断言')
  checks.forEach((check, index) => {
    const prefix = '第 ' + (index + 1) + ' 条断言'
    if (!Array.isArray(check?.path) || !check.path.length || !check.path.every(key =>
      typeof key === 'string' || (isExactNumber(key) && /^-?\d+$/.test(String(key))))) {
      throw new Error(prefix + '的 path 应为非空数组，包含字段名或整数下标')
    }
    if (check.op === 'eq') {
      if (!Object.hasOwn(check, 'value')) throw new Error(prefix + '缺少预期值 value')
    } else if (check.op === 'between') {
      if (!Array.isArray(check.value) || check.value.length !== 2 || !check.value.every(isExactNumber)) {
        throw new Error(prefix + '的 value 需要两个数字组成的区间')
      }
      try { requireRangeBounds(check.value.join(','), 'NUMBER') }
      catch (error) { throw new Error(prefix + '的' + error.message) }
    } else if (check.op !== 'reportPath') throw new Error(prefix + '的 op 仅支持 eq、between 或 reportPath')
  })
  return checks
}

const numeric = value => typeof value === 'number' || isExactNumber(value)
function isEqual(a, b) {
  if (numeric(a) || numeric(b)) return numeric(a) && numeric(b) && compareDecimalText(exactNumberText(a), exactNumberText(b)) === 0
  if (a === b) return true
  if (!a || !b || typeof a !== 'object' || typeof b !== 'object' || Array.isArray(a) !== Array.isArray(b)) return false
  const keys = Object.keys(a)
  return keys.length === Object.keys(b).length && keys.every(key => Object.hasOwn(b, key) && isEqual(a[key], b[key]))
}

export function sameCaseInput(left, right) {
  try { return isEqual(parseCaseInput(left), parseCaseInput(right)) } catch { return false }
}

export function expectationLabel(check) {
  if (check.op === 'reportPath') return '应为 /reports 下的征信报告路径'
  if (check.op === 'between') return '应在 ' + check.value.join(' 至 ') + ' 之间（含边界）'
  return '应等于 ' + stringifyExactJson(check.value)
}

export function compareResourceCase(result, checks) {
  if (!Array.isArray(checks) || !checks.length || result?.success === false) return false
  return checks.every(({ path, op, value }) => {
    let actual = result
    if (!Array.isArray(path) || !path.length) return false
    for (const key of path) {
      if (actual == null || typeof actual !== 'object' || isExactNumber(actual) || !Object.hasOwn(actual, key)) return false
      actual = actual[key]
    }
    if (op === 'eq') return isEqual(actual, value)
    if (op === 'between') return numeric(actual) && compareDecimalText(exactNumberText(actual), value[0]) >= 0
      && compareDecimalText(exactNumberText(actual), value[1]) <= 0
    if (op === 'reportPath') return typeof actual === 'string' && /^\/reports\/[a-f0-9]{32}\.json$/.test(actual)
    return false
  })
}
