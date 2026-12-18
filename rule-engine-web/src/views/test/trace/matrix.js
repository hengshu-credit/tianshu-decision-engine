import { scoreComparison } from '@/components/rule/preview/scoreFormula'

export const cellCount = cell => cell.landed ?? cell.hit ?? cell.calls

function segment(item, fallback) {
  if (!item) return fallback
  if (item.operator === 'range') {
    const [left, right] = item.rangeBoundary || '[)'
    return left + (item.min ?? '—') + ', ' + (item.max ?? '—') + right
  }
  if (item.value == null && !['is_null','not_null','is_true','is_false'].includes(item.operator)) return fallback
  if (!item.operator || item.operator === '==') return String(item.value)
  const { symbol, threshold } = scoreComparison(item,item.operator,item.value)
  return [symbol,threshold].join(' ').trim()
}

function segments(levels, key, fallback) {
  if (!Number.isInteger(key) || !levels?.length || !levels.every(level => level.length)) return []
  const parts = []
  for (let i = levels.length - 1; i >= 0; i--) {
    const list = levels[i], position = key % list.length
    parts.unshift({ index: key, text: segment(list[position], levels.length === 1 ? fallback : '第 ' + (position+1) + ' 项') })
    key = Math.floor(key / list.length)
  }
  return key === 0 ? parts : []
}

export function cellContext(cell, matrix) {
  const rows = segments(matrix.rowLevels,cell.rowIndex,cell.rowLabel)
  const cols = segments(matrix.colLevels,cell.columnIndex,cell.columnLabel)
  if (!rows.length || !cols.length) return cell
  const labels = (entries,fields) => entries.map((item,i) => [fields?.[i],item.text].filter(Boolean).join(' '))
  return { ...cell, coordinate: cell.name, name: rows.map(v => v.text).join(' / ') + ' × ' + cols.map(v => v.text).join(' / '),
    axes: [...labels(rows,matrix.rowFields),...labels(cols,matrix.colFields)] }
}

// 最后一层维度变化最快。使用编译时的坐标，不能按显示名或配置结果合并同名格。
function axis(source, levels, fields, fallback) {
  const layered = levels?.length && levels.every(level => level.length) && [...source.keys()].every(Number.isInteger)
  const names = layered ? levels.map((_, i) => fields?.[i] || fallback + (i + 1)) : [fields?.join(' / ') || fallback]
  const entries = [...source.values()]
  if (layered) entries.sort((a,b) => a.key - b.key)
  const heads = []
  for (const item of entries) {
    item.labels = [item.label]
    item.spans = [1]
    if (!layered) continue
    const parts = segments(levels,item.key,item.label)
    if (!parts.length) {
      item.labels = names.map(() => item.label)
      item.spans = names.map(() => 1)
      heads.length = 0
      continue
    }
    for (const [level,{ index, text }] of parts.entries()) {
      item.labels[level] = text
      if (heads[level]?.index === index) {
        heads[level].item.spans[level]++
        item.spans[level] = 0
      } else {
        heads[level] = { index, item }
        item.spans[level] = 1
      }
    }
  }
  return { entries, names }
}

export function matrixGrid(node) {
  const rows = new Map(), columns = new Map(), included = new Set()
  let total = 0, peak = 1, duplicate = false
  for (const cell of node.children || []) {
    const r = cell.rowIndex ?? cell.rowLabel, c = cell.columnIndex ?? cell.columnLabel
    if (cell.kind !== 'cell' || r == null || c == null) continue
    if (!rows.has(r)) rows.set(r,{ key: r, label: cell.rowLabel, total: 0, cells: new Map() })
    if (!columns.has(c)) columns.set(c,{ key: c, label: cell.columnLabel, total: 0 })
    const row = rows.get(r)
    if (row.cells.has(c)) duplicate = true
    row.cells.set(c,cell)
    const hits = cellCount(cell)
    row.total += hits
    columns.get(c).total += hits
    total += hits
    peak = Math.max(peak,hits)
    included.add(cell.pathId)
  }
  const r = axis(rows,node.rowLevels,node.rowFields,'行条件')
  const c = axis(columns,node.colLevels,node.colFields,'列条件')
  return { rows: r.entries, rowFields: r.names, columns: c.entries, colFields: c.names, peak, total, included,
    compact: !duplicate && rows.size > 0 && columns.size * rows.size <= 2500 }
}
