import { cloneOperand, collectOperandReferences, operandDisplay, operandFromReferenceFields } from './operand'
import { addCode } from './testSampleParams'

export function levelVarFromOperand(operand) {
  return {
    operand: operand || null,
    varCode: (operand && (operand.code || operand.value)) || '',
    varLabel: (operand && (operand.label || operand.code || operand.value)) || '',
    varType: (operand && operand.valueType) || '',
    _varId: operand && operand.refId != null ? operand.refId : null,
    _refType: (operand && operand.refType) || null,
  }
}

export function normalizeScorecardLevelVar(model) {
  let target = model.levelVar
  if (!Object.hasOwn(model, 'levelVar')) {
    const legacy = model.thresholds && model.thresholds[0]
    if (legacy && legacy.resultVar) {
      target = { varCode: legacy.resultVar, _varId: legacy._varId, _refType: legacy._refType }
    }
  }
  if (!target) return levelVarFromOperand(null)
  return { ...target, operand: target.operand || operandFromReferenceFields(target) }
}

export const thresholdOperandKeys = ['minOperand', 'maxOperand', 'nullOperand', 'resultOperand']

export function thresholdCondition(row, display = operandDisplay) {
  if (row.operator === 'is_null' || row.operator === 'not_null') {
    const subject = row.nullOperand ? display(row.nullOperand) : '分数'
    return subject + (row.operator === 'is_null' ? '为空' : '不为空')
  }
  const boundary = row.rangeBoundary || '[)'
  const value = side => row[side + 'Operand'] ? display(row[side + 'Operand']) : row[side] ?? '未设置'
  const lower = row.minInfinite ? '(-∞' : boundary[0] + value('min')
  const upper = row.maxInfinite ? '+∞)' : value('max') + boundary[1]
  return lower + ', ' + upper
}

// 下一档沿用前一档有限上界，并在共用端点上采用互补开闭方式。
export function nextThreshold(rows) {
  const last = rows.at(-1)
  if (!last || last.maxInfinite || last.operator === 'is_null' || last.operator === 'not_null') return { min: 0, max: 50 }
  const min = last.max ?? 0
  const rangeBoundary = last.rangeBoundary?.endsWith(']') ? '()' : '[)'
  if (last.maxOperand) return { minOperand: cloneOperand(last.maxOperand), max: null, rangeBoundary }
  return { min, max: Number(min) + 50, rangeBoundary }
}

export function addThresholdInputs(model, codes) {
  if (!model.levelVar?.operand && !model.levelVar?.varCode) return
  for (const row of model.thresholds || []) {
    for (const key of thresholdOperandKeys) {
      collectOperandReferences(row[key]).forEach(ref => addCode(codes, ref.code || ref.path))
    }
  }
}

export function changeThreshold(row, patch) {
  Object.assign(row, patch)
}

// 等级按已执行的 if / else if 链定位。没有判定证据时，不能用当前字段值重算历史结果。
export function scoreLevelTrace(model, statements) {
  const initial = statements.findIndex(s => s?.token === '=' && s.value === '未知')
  let branch = initial < 0 ? null : statements[initial + 1]
  return (model.thresholds || []).map(row => {
    const test = branch?.type === 'IF' ? branch.children?.[0] : null
    const status = test?.evaluated === false ? 'skipped'
      : typeof test?.value !== 'boolean' ? 'missing' : test.value ? 'hit' : 'miss'
    const actual = []
    function capture(node) {
      if (!node || node.evaluated === false) return
      if (node.token === '=' && /^_scoreBound_*\d+_(min|max)$/.test(node.children?.[0]?.token)) {
        const side = node.children[0].token.endsWith('_min') ? '下界' : '上界'
        actual.push(side + ' ' + (node.value === null ? '空' : node.value ?? '未记录'))
      }
      node.children?.forEach(capture)
    }
    if (status === 'hit' || status === 'miss') {
      capture(test)
      if (row.nullOperand && test.children?.[0]?.evaluated !== false) {
        const value = test.children?.[0]?.value
        if (value !== undefined) actual.push('实际值 ' + (value === null ? '空' : value))
      }
    }
    const next = branch?.children?.[2]
    branch = next?.type === 'IF' ? next : next?.children?.find(item => item.type === 'IF')
    return { status, actual: actual.join('，') }
  })
}
