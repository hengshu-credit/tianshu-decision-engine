function nameOf(field) {
  return field?.label || field?.varLabel || field?.code || field?.varCode || ''
}

function predicate(row) {
  if (row.formulaText) return row.formulaText
  return [nameOf(row.field) || row.label, row.operator, row.threshold].filter(v => v != null && v !== '').join(' ')
}

// 复杂卡的同一维度按 if/else if 取首个满足项，后续分段不能再次加分。
function firstMatch(rules) {
  const result = []
  let depth = 0
  let fallback = '0'
  for (const row of rules) {
    if (row.unconditional) {
      fallback = String(row.score)
      break
    }
    result.push('IF(' + predicate(row) + ', ' + row.score + ', ')
    depth++
  }
  return result.join('') + fallback + ')'.repeat(depth)
}

export function scoreTerms(rows, advanced) {
  if (!advanced) return rows.map(row => ({
    key: row.key, text: 'IF(' + predicate(row) + ', ' + row.score + ', 0) × ' + row.weight,
    changed: row.conditionChanged || row.fieldChanged || row.pointsChanged || row.weightChanged,
  }))
  const terms = []
  for (let i = 0; i < rows.length;) {
    const first = rows[i]
    const end = Math.min(rows.length, i + (first.groupSpan || 1))
    const dimensions = []
    let changed = !!first.groupChanged
    for (; i < end;) {
      const row = rows[i]
      const count = row.fieldSpan || 1
      const rules = rows.slice(i, i + count)
      dimensions.push(firstMatch(rules) + ' × ' + row.weight)
      changed ||= rules.some(r => r.conditionChanged || r.fieldChanged || r.pointsChanged || r.weightChanged)
      i += count
    }
    terms.push({ key: first.key, label: first.group.groupLabel || first.group.groupName || '维度组 ' + (terms.length + 1),
      text: (first.group.weight ?? 1) + ' × (' + dimensions.join(' + ') + ')', changed })
  }
  return terms
}

export function substitutedScore(rows, base, total) {
  if (total == null || rows.some(r => r.status === 'missing')) return ''
  const terms = []
  let sum = Number(base)
  for (const row of rows) {
    if (row.status !== 'hit') continue
    const value = Number(row.record.score)
    if (!Number.isFinite(value) || Math.abs(value - row.weighted) > 1e-8) return ''
    terms.push('(' + row.factors.join(' × ') + ')')
    sum += value
  }
  if (!Number.isFinite(sum) || !Number.isFinite(Number(total)) || Math.abs(sum - Number(total)) > 1e-8) return ''
  return [base, ...terms].join(' + ') + ' = ' + total
}
