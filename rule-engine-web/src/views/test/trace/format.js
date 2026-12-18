const names = {
  FLOW: '决策流', TREE: '决策树', RULE_SET: '规则集', TABLE: '决策表', CROSS: '交叉表', CROSS_ADV: '复杂交叉表',
  SCORE: '评分卡', SCORE_ADV: '复杂评分卡', SCRIPT: 'QL 脚本', EXPERIMENT: '分流实验',
  rule: '规则', result: '汇总判定', module: '模块', gate: '判断', branch: '分支', item: '规则项', condition: '条件',
  conditionGroup: '条件组', action: '动作', line: '表达式', dimension: '维度', group: '维度组', band: '档位',
  cell: '单元格', stage: '阶段', variant: '分流组', unknown: '来源节点未记录',
}
export const reports = {
  TREE: '叶子与分支', FLOW: '路径分布', RULE_SET: '规则项统计', TABLE: '决策行统计', CROSS: '落格分布',
  CROSS_ADV: '多级落格分布', SCORE: '评分分布', SCORE_ADV: '评分分布与各档贡献', SCRIPT: '脚本执行分布', EXPERIMENT: '分组分布',
}
export const typeName = node => (node.kind === 'rule' && names[node.modelType]) || names[node.kind] || '未记录类型'
export const isRouteStage = node => node?.kind === 'stage' && node.site === 'ROUTE'
export const isCall = node => ['rule', 'module', 'variant'].includes(node.kind) || isRouteStage(node)
export const fmt = value => value == null ? '—' : Number(value).toLocaleString('zh-CN', { maximumFractionDigits: 2 })
export const ms = value => value == null ? '—' : fmt(value) + ' ms'
export const rate = (value, base) => value == null || !(base > 0) ? '—' : Number((100 * value / base).toFixed(2)) + '%'

export const revision = n => [n.ruleVersion != null ? 'v' + n.ruleVersion : '', n.revisionId != null ? '修订 ' + n.revisionId : ''].filter(Boolean).join(' · ')
export const treeCount = n => n.evaluated > 0 && n.hit != null && !isCall(n) ? n.hit : n.calls
export const label = n => n.name || typeName(n)
export const description = n => [label(n), typeName(n), revision(n), n.site && n.site !== 'root' ? n.site : '',
  n.evaluated > 0 ? '命中 ' + fmt(n.hit) + ' / 判定 ' + fmt(n.evaluated) : '调用 ' + fmt(n.calls) + ' 次',
  '涉及 ' + fmt(n.rootCount) + ' 笔', n.failed > 0 ? '失败 ' + fmt(n.failed) + ' 次' : ''].filter(Boolean).join(' · ')

export function downloadSummary(index) {
  const rows = [['调用路径', '类型', '版本', '位置', '调用次数', '涉及笔数', '判定', '命中', '未命中', '跳过', '未记录', '命中率', '失败', '平均耗时 ms', 'P95 ms', '计分样本', '平均分或贡献']]
  for (const entry of index.values()) {
    const chain = [], n = entry.node
    for (let parent = entry; parent; parent = parent.parent) chain.unshift(label(parent.node))
    rows.push([chain.join(' / '), typeName(n), revision(n), n.site, n.calls, n.rootCount, n.evaluated,
      n.evaluated ? n.hit : null, n.evaluated ? n.miss : null, n.skip, n.unknown, rate(n.hit, n.evaluated),
      isCall(n) ? n.failed : null, n.avgMs, n.p95Ms, n.scoreCount, n.avgScore])
  }
  const cell = value => {
    const text = String(value ?? '')
    const prefix = typeof value === 'string' && /^\s*[=+@-]/.test(text) ? "'" : ''
    return '"' + prefix + text.replaceAll('"', '""') + '"'
  }
  const csv = rows.map(row => row.map(cell).join(',')).join('\r\n')
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob(['\uFEFF', csv], { type: 'text/csv;charset=utf-8' }))
  link.download = '执行追踪统计.csv'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
