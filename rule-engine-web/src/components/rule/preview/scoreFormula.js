import { formatConditionDescription, formatExpressionFormula } from '@/utils/expressionDisplay'
import { operandFromReferenceFields } from '@/utils/operand'
import { isRangeOperator, requireRangeBounds } from '@/utils/conditionRange'

const symbols = {
  '==': '=', '!=': '≠', '>': '>', '>=': '≥', '<': '<', '<=': '≤',
  is_true: '= true', is_false: '= false', is_null: '= null', not_null: '≠ null',
  in: '∈', not_in: '∉', in_array: '∈', not_in_array: '∉', between: '∈', not_between: '∉',
  '&&': '&&', '||': '||', AND: '&&', OR: '||',
}

// 仅对结构化运算符做显示映射，不能替换字段名、字符串常量或原始脚本中的文本。
export function scoreComparison(c, operator, value) {
  const symbol = Object.hasOwn(symbols, c.operator) ? symbols[c.operator] : operator
  if (['is_null', 'not_null', 'is_true', 'is_false'].includes(c.operator)) return { symbol, threshold: '' }
  if (isRangeOperator(c.operator)) {
    try {
      const bounds = requireRangeBounds(c.rightOperand?.value ?? c.condValue ?? c.value,
        c.leftOperand?.valueType || c.condVarType || c.varType,
        c.rightOperand && c.rightOperand.kind !== 'LITERAL' ? 'VAR' : 'CONST')
      return { symbol, threshold: '[' + bounds.join(', ') + ']' }
    } catch {
      return { symbol: operator, threshold: value }
    }
  }
  if (['in', 'not_in'].includes(c.operator) && (!c.rightOperand || c.rightOperand.kind === 'LITERAL')) {
    return { symbol, threshold: '{' + (c.rightOperand?.value ?? c.condValue ?? c.value ?? '') + '}' }
  }
  return { symbol, threshold: value }
}

function reading(row, index = 0) {
  if (row.status !== 'hit' && row.status !== 'miss') return null
  if (row.record?.inputs) return row.record.inputs[index] ?? null
  const value = index === 0 && !row.compound ? row.record?.inputValue : null
  return value == null || value === '-' ? null : value
}

function predicate(parts, row) {
  if (row.conditions?.length && row.formulaText) {
    // 复合条件只在追踪与配置的子项一一对应时显示各自的求值。
    row.conditions.forEach((condition, index) => {
      if (index) parts.push({ text: ' && ' })
      const actual = row.record?.inputs?.length === row.conditions.length ? reading(row, index) : null
      const left = condition.leftOperand || operandFromReferenceFields(condition)
      if (!left || !Object.hasOwn(symbols, condition.operator)) {
        parts.push({ text: formatConditionDescription(condition), actual })
        return
      }
      const raw = condition.rightOperand
        ? formatExpressionFormula(condition.rightOperand, { humanReadable: true }) : condition.value
      const { symbol, threshold } = scoreComparison(condition, condition.operator, raw)
      parts.push({ text: formatExpressionFormula(left, { humanReadable: true }), actual })
      parts.push({ text: ' ' + symbol + (threshold == null || threshold === '' ? '' : ' ' + threshold) })
    })
    return
  }
  if (row.formulaText) {
    parts.push({ text: row.formulaText, actual: reading(row) })
    return
  }
  const field = row.field
  const name = field?.label || field?.varLabel || field?.code || field?.varCode || row.label || ''
  parts.push({ text: name, actual: reading(row) })
  parts.push({ text: ' ' + [row.symbol, row.threshold].filter(v => v != null && v !== '').join(' ') })
}

// 条件和返回分值属于同一分支，后续嵌套的 IF 不继承这一档的命中状态。
function firstMatch(parts, rules) {
  let depth = 0
  for (const row of rules) {
    const condition = []
    if (!row.unconditional) {
      parts.push({ text: 'IF(' })
      predicate(condition, row)
      condition.push({ text: ', ' })
      depth++
    }
    parts.push({ condition, text: String(row.score), status: row.status, chosen: row.status === 'hit' })
    if (row.unconditional) {
      parts.push({ text: ')'.repeat(depth) })
      return
    }
    parts.push({ text: ', ' })
  }
  parts.push({ text: '0', chosen: rules.every(row => row.status === 'miss') })
  parts.push({ text: ')'.repeat(depth) })
}

function contribution(rows) {
  let score = 0
  for (const row of rows) {
    if (!['hit', 'miss', 'skipped'].includes(row.status)) return null
    if (row.status !== 'hit') continue
    const value = row.record?.score
    if (!Number.isFinite(value) || !Number.isFinite(row.weighted) || Math.abs(value - row.weighted) > 1e-8) return null
    score += value
  }
  return score
}

export function scoreTerms(rows, advanced) {
  const terms = []
  for (let i = 0; i < rows.length;) {
    const first = rows[i]
    const end = Math.min(rows.length, i + (first.groupSpan || 1))
    const group = rows.slice(i, end)
    const parts = []
    if (advanced) parts.push({ text: (first.group.weight ?? 1) + ' × (' })
    while (i < end) {
      const row = rows[i]
      const count = row.fieldSpan || 1
      firstMatch(parts, rows.slice(i, i + count))
      parts.push({ text: ' × ' + row.weight })
      i += count
      if (i < end) parts.push({ text: ' + ' })
    }
    if (advanced) parts.push({ text: ')' })
    terms.push({
      key: first.key,
      label: advanced ? first.group.groupLabel || first.group.groupName || '维度组 ' + (terms.length + 1) : '',
      parts, value: contribution(group), hit: parts.some(part => part.status === 'hit'),
      changed: group.some(r => r.groupChanged || r.conditionChanged || r.fieldChanged || r.pointsChanged || r.weightChanged),
    })
  }
  return terms
}

export function verifiedTotal(terms, base, total) {
  if (total == null || total === '' || !Number.isFinite(Number(total)) || terms.some(t => t.value === null)) return false
  const sum = terms.reduce((s, t) => s + t.value, Number(base))
  return Number.isFinite(sum) && Math.abs(sum - Number(total)) <= 1e-8
}
