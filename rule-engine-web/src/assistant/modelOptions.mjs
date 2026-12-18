const labels = {
  off: '关闭',
  minimal: '极低',
  low: '低',
  medium: '中',
  high: '高',
  xhigh: '极高',
  max: '最高',
}

export const effortLevels = Object.keys(labels)

export function orderedEfforts(levels) {
  return effortLevels.filter((level) => levels?.includes(level))
}

export function effortLabel(value) {
  return labels[value] || '默认'
}

export function effortFor(model, preferred) {
  const levels = model?.efforts || []
  if (levels.includes(preferred)) return preferred
  return levels.includes(model?.defaultEffort) ? model.defaultEffort : levels[0] || ''
}

export function groupModels(models) {
  const groups = new Map()
  for (const model of models) {
    const provider = model.provider || '其他模型'
    if (!groups.has(provider)) groups.set(provider, [])
    groups.get(provider).push(model)
  }
  return Array.from(groups, ([provider, items]) => ({ provider, items }))
}

// 只对搜索文本做归一化，选择和保存始终使用供应商返回的原始 ID。
function compactModelId(value) {
  return value.replace(/[-_./:]+/g, '')
}

export function matchingModels(names, query) {
  const input = query.trim()
  if (!input) return names
  const term = input.toLowerCase()
  const words = term.split(/\s+/).map(compactModelId).filter(Boolean)
  if (!words.length) return names.filter((name) => name.includes(term))
  const exact = []
  const compact = []
  const prefix = []
  const other = []
  for (const name of names) {
    const id = name.toLowerCase()
    const text = compactModelId(id)
    if (!words.every((word) => text.includes(word))) continue
    if (name === input) exact.unshift(name)
    else if (id === term) exact.push(name)
    else if (words.length === 1 && text === words[0]) compact.push(name)
    else if (text.startsWith(words[0])) prefix.push(name)
    else other.push(name)
  }
  return [...exact, ...compact, ...prefix, ...other]
}
