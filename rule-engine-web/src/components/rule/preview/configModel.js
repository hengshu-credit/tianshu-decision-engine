import { findConditionOperator } from '@/constants/conditionOperators'
import { formatConditionTreeDescription } from '@/utils/expressionDisplay'
import { parseGroup, treeRoot } from '@/utils/previewGraph'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { changeLabels } from './previewChanges'

const change = lane => lane && lane.status !== 'unchanged' ? lane.status : ''

function asCondition(item, lane, side) {
  if (item.type === 'group') {
    return { kind: 'group', config: true, operator: item.op, change: change(lane),
      children: item.children.map((node, i) => asCondition(node,
        lane?.kind === 'condition' ? lane : lane?.children.find(v => v[side + 'Index'] === i), side)) }
  }
  const option = findConditionOperator(item.operator, item.leftOperand?.valueType, item.leftOperand || item)
  return { kind: 'condition', config: true, change: change(lane), contentOperand: item.leftOperand,
    hasThreshold: !option?.noValue, operatorText: option?.label || item.operator, thresholdOperand: item.rightOperand }
}

export function snapshotRows(section, model, lanes, side) {
  const lookup = new Map(lanes.map(lane => [lane[side + 'Index'], lane]))
  return section.nodes.map((node, i) => {
    const rule = model.rules[i] || {}
    const lane = lookup.get(i)
    const condition = node.children.find(field => field.group)
    const conditionLane = lane?.children.find(v => v.kind === 'condition-group' || v.kind === 'condition')
    return {
      key: i, ruleCode: rule.ruleCode || 'R' + (i + 1), ruleName: rule.ruleName || rule.name,
      priority: rule.priority, order: i + 1, disabled: rule.enabled === false || rule.status === 0,
      conditionTree: condition?.group?.children?.length ? asCondition(condition.group, conditionLane, side) : null,
      conditionText: condition?.group?.children?.length ? '' : '默认规则', change: change(lane),
      actions: node.children.filter(field => field.kind === 'action'),
    }
  })
}

export function snapshotTree(model, section, changes) {
  const root = treeRoot(model)
  if (!root) return null
  const byId = new Map(model.nodes.map((item, i) => [item.id, section.nodes[i]]))
  function visit(branch) {
    for (const child of branch.children || []) {
      const item = byId.get(child.id)
      child.items = (item?.children || []).filter(field => field.kind === 'action')
      child.change = changes.filter(c => c.id === String(c.kind === 'node' ? child.id : child.edgeId))
        .map(c => changeLabels[c.status] + (c.kind === 'node' ? '节点' : '连线')).join('、')
      visit(child)
    }
  }
  visit(root)
  return root
}

export function experimentTree(model, other, side) {
  const groups = model.groups || []
  const labels = { CHAMPION: '冠军组', CHALLENGER: '挑战组', TEST: '测试组' }
  const children = []
  for (const test of [false, true]) {
    const list = groups.filter(g => (g.groupType === 'TEST') === test)
    if (!list.length) continue
    const mode = test ? model.testRoutingMode : model.routingMode
    const label = mode === 'CONDITION' ? '条件分流' : mode === 'RATIO' ? '随机分流' : '分流方式未记录'
    children.push({ branchLabel: test ? '空跑测试组' : '生产组', label, status: 'config',
      conditionText: test ? '不影响生产结果' : '',
      children: list.map((group, i) => {
        const root = parseGroup(group.conditionConfig)
        let fallback = false
        try { fallback = parseMetadataResponse(group.conditionConfig)?.fallback === true } catch { /* 旧表达式配置 */ }
        const conditionText = mode === 'RATIO'
          ? group.trafficRatio == null ? '比例未记录' : group.trafficRatio + '%'
          : fallback ? '兜底' : root ? formatConditionTreeDescription(root) : group.conditionExpression || '未记录条件'
        const rule = group.ruleId == null ? '未绑定规则 ID' : (group.ruleName || group.ruleCode || '规则') + ' #' + group.ruleId
        const version = group.versionMode === 'FIXED' ? '固定版本 #' + (group.versionBindingId ?? '未记录') : group.versionMode === 'LATEST' ? '最新版本' : ''
        const paired = other?.groups?.find(g => group.id != null && String(g.id) === String(group.id))
        const missing = other && !paired && group.id != null && other.groups?.every(g => g.id != null)
        const changed = paired && Object.keys({ ...paired, ...group }).some(key => JSON.stringify(paired[key]) !== JSON.stringify(group[key]))
        return { status: 'config', branchLabel: [labels[group.groupType], group.groupName || group.groupCode || ('第 ' + (i + 1) + ' 组')].filter(Boolean).join(' · '),
          conditionText, taskName: '执行规则', label: [rule, version].filter(Boolean).join(' · '),
          change: missing ? side === 'left' ? '删除' : '新增' : changed ? '修改' : '' }
      }) })
  }
  return { label: '分流实验', children }
}
