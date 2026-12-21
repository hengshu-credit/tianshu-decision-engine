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

function fieldName(row) {
  const field = row.field
  return field?.label || field?.varLabel || field?.code || field?.varCode || row.label || ''
}

function predicate(parts, row) {
  if (row.conditions?.length && row.formulaText) {
    // 复合条件只在追踪与配置的子项一一对应时显示各自的求值。
    row.conditions.forEach((condition, index) => {
      if (index) parts.push({ text: ' && ', breakBefore: row.conditions.length >= 3 })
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
    parts.push({ text: row.formulaText, actual: row.compound ? null : reading(row) })
    return
  }
  parts.push({ text: fieldName(row), actual: reading(row) })
  parts.push({ text: ' ' + [row.symbol, row.threshold].filter(v => v != null && v !== '').join(' ') })
}

// 配置按维度或条件概括，运行时只取实际命中的一档，未命中、跳过和缺失记录留在明细表。
function dimensionFormula(rules, advanced, running, index) {
  const first = rules[0]
  const row = running ? rules.find(item => item.status === 'hit') : first
  if (!row) return null
  const condition = []
  if (advanced && (!running || row.unconditional)) {
    condition.push({ text: first.label || fieldName(first) || '维度 ' + (index + 1) })
  } else predicate(condition, row)
  return {
    key: row.key, condition, score: advanced && !running ? null : row.score,
    weight: first.weight, weightChanged: first.weightChanged,
  }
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

export function scoreTerms(rows, advanced, running) {
  const terms = []
  for (let i = 0; i < rows.length;) {
    const first = rows[i]
    const end = Math.min(rows.length, i + (first.groupSpan || 1))
    const group = rows.slice(i, end)
    const dimensions = []
    while (i < end) {
      const row = rows[i]
      const count = row.fieldSpan || 1
      const dimension = dimensionFormula(rows.slice(i, i + count), advanced, running, dimensions.length)
      if (dimension) dimensions.push(dimension)
      i += count
    }
    terms.push({
      key: first.key,
      label: advanced ? first.group.groupLabel || first.group.groupName || '维度组 ' + (terms.length + 1) : '',
      groupWeight: advanced ? first.group.weight ?? 1 : null, groupChanged: first.groupChanged,
      dimensions,
      calculated: dimensions.length > 1 || (first.group?.weight ?? 1) !== 1 || dimensions.some(d => d.weight !== 1),
      // 校验包含没有可见命中项的组，不能因隐藏明细而把缺失执行记录算成零。
      value: running ? contribution(group) : null,
      changed: group.some(r => r.groupChanged || r.labelChanged || r.conditionChanged || r.fieldChanged || r.pointsChanged || r.weightChanged),
    })
  }
  return terms
}

export function verifiedTotal(terms, base, total) {
  if (total == null || total === '' || !Number.isFinite(Number(total)) || terms.some(t => t.value === null)) return false
  const sum = terms.reduce((s, t) => s + t.value, Number(base))
  return Number.isFinite(sum) && Math.abs(sum - Number(total)) <= 1e-8
}
