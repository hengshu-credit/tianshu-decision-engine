export function validationRepairHint(issue) {
  const code = String(issue && issue.code || '')
  if (code === 'UNIQUE_CONFLICT') return '请调整这些规则行的重叠条件，或选择合适的命中策略，再执行测试。'
  if (/REFERENCE|DEPENDENCY|MISSING_.*ID/.test(code)) return '请在问题位置重新选择已启用的字段或依赖；引用使用 ID，修改显示名称不能修复失效引用。'
  if (/SCHEMA|FIELD|TYPE/.test(code)) return '请核对输入、输出字段的类型和必填要求，修改后重新校验当前修订。'
  if (/COMPILE|MODEL_JSON/.test(code)) return '请检查条件、动作和模型内容是否完整，修复后点击“编译”。未完成配置可先点击“保存”保留草稿。'
  return '请核对该位置的配置。修复后点击“保存”和“编译”，再返回生命周期重新校验。'
}

const pathLabels = {
  rules: '规则行', conditions: '条件', children: '条件', actions: '动作', actionData: '动作', branches: '分支',
  nodes: '节点', edges: '连线', scoreItems: '评分项', thresholds: '等级区间', dims: '维度',
  dimensionGroups: '维度组', dimensions: '维度', rowDimensions: '行维度', colDimensions: '列维度',
  segments: '分段', rowHeaders: '行标题', colHeaders: '列标题', cellOperands: '结果单元格',
}
const referenceLabels = { RULE: '规则', VARIABLE: '变量', CONSTANT: '常量', MODEL: '模型', MODEL_OUTPUT: '模型输出',
  FUNCTION: '函数', DATA_OBJECT: '对象字段', DATA_OBJECT_ROOT: '数据对象', EXTERNAL_API: '外数接口', LIST_LIBRARY: '名单库' }

export function validationPathLabel(path) {
  const text = String(path || '')
  if (text.startsWith('input.')) return '输入字段 ' + text.slice(6)
  if (text.startsWith('output.')) return '输出字段 ' + text.slice(7)
  if (text.startsWith('compiledScript')) return '编译脚本'
  if (text === '$.ruleCode') return '基本信息 · 规则编码'
  const parts = []
  for (const match of text.matchAll(/\.([A-Za-z]+)\[(\d+)\]/g)) {
    if (pathLabels[match[1]]) parts.push(`第 ${Number(match[2]) + 1} 个${pathLabels[match[1]]}`)
  }
  return parts.join(' / ') || '当前规则配置'
}

export function validationIssueLocation(issue) {
  const path = issue.path || '$'
  const type = issue.refType || issue.resourceType
  const parts = [validationPathLabel(path)]
  if (type && issue.resourceId != null) parts.push(`${referenceLabels[type] || type} #${issue.resourceId}`)
  if (issue.details?.dependencyRuleId) parts.push(`被调用规则 #${issue.details.dependencyRuleId}（${issue.details.dependencyPath}）`)
  return parts.join(' · ')
}

export function preflightDestination(issue) {
  const path = String(issue.path || '')
  if (/^REGRESSION_|^NO_REGRESSION_CASES$/.test(issue.code)) return { regression: true, label: '查看回归证据' }
  if (path.startsWith('input.') || /^\$\.input(FieldsJson|Schema)\b/.test(path)) return { tab: 'inputs', label: '定位输入字段' }
  if (path.startsWith('output.') || /^\$\.output(FieldsJson|Schema)\b/.test(path)) return { tab: 'outputs', label: '定位输出字段' }
  if (/openApiConfig/.test(path)) return { tab: 'open-api', label: '查看开放接口配置' }
  if (path === '$.ruleCode') return { basic: true, label: '查看规则编码' }
  return { label: '定位到规则设计' }
}

export function graphIssueTarget(model, path) {
  const match = String(path || '').match(/^\$\.(nodes|edges)\[(\d+)\](?:\.|$)/)
  if (!match) return null
  const item = model && model[match[1]] && model[match[1]][Number(match[2])]
  return item && item.id ? { elementId: item.id, baseType: match[1] === 'edges' ? 'edge' : 'node' } : null
}
