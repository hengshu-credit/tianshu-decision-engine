export const themes = {
  配置与发布: 'ABN',
  解释与追溯: 'CDEF',
  测试与评估: 'GHIM',
  运行与成本: 'JKL',
  教学与代办: 'OP',
}
const icons = [
  'SetUp',
  'DocumentChecked',
  'Reading',
  'Share',
  'Connection',
  'DataLine',
  'Notebook',
  'TrendCharts',
  'Odometer',
  'FirstAidKit',
  'Link',
  'Wallet',
  'Cpu',
  'Stamp',
  'Guide',
  'Finished',
]
export function readCatalog(text, demos = {}) {
  const groups = []
  for (const line of text.split(/\r?\n/)) {
    const title = line.match(/^## ([A-P]) (.+)$/)
    if (title) {
      const [, id, name] = title
      const theme = Object.keys(themes).find((key) => themes[key].includes(id))
      groups.push({ id, name, icon: icons[id.charCodeAt(0) - 65], theme, items: [] })
    }
    if (!/^\| [A-P]\d{2} \|/.test(line)) continue
    const group = groups.at(-1)
    const [id, label, question, source, result, priority] = line
      .split('|')
      .slice(1, -1)
      .map((s) => s.trim())
    if (!group || !id.startsWith(group.id) || !result || !/^P[012]$/.test(priority))
      throw Error('场景格式错误 ' + id)
    group.items.push({
      id,
      label,
      question,
      source,
      result,
      priority,
      category: group.name,
      icon: group.icon,
      demo: demos[id],
    })
  }
  return groups
}
