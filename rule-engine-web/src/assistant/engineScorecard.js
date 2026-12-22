import { getDefinition, getRuleReferenceCatalog } from '@/api/definition'
import { listVariablesByProject } from '@/api/variable'
import { findConditionOperator, normalizeVarType } from '@/constants/conditionOperators'
import { createLiteralOperand, createReferenceOperand, collectOperandReferences } from '@/utils/operand'
import { buildReferenceCatalog } from '@/utils/referenceCatalog'
import { createEmptyGroup, createEmptyLeaf, scoreConditionRoot, walkConditionLeaves } from '@/utils/decisionConditionTree'
import { isRangeOperator, isValidDecimalText, requireRangeBounds } from '@/utils/conditionRange'
import { requireExecutionIdentity } from '@/utils/ruleTestExecutionSource'
import { levelVarFromOperand, thresholdOperandKeys } from '@/utils/scorecardLevel'
import { check, engineId, plain, requireAction, same, unwrap } from './engineSafety'

function fields(input, allowed) {
  check(plain(input) && Object.keys(input).every(key => allowed.includes(key)),
    '评分配置只允许字段 ' + allowed.join('、'))
}

function number(value, min, max, label) {
  check(Number.isFinite(value) && value >= min && value <= max, label + '需要 ' + min + ' 至 ' + max + ' 的数值')
  return value
}

function weight(row) {
  return number(row.weight === undefined ? 1 : row.weight, 0, 2, '权重')
}

function label(value) {
  check(typeof value === 'string' && value.trim() && !/[\r\n]/.test(value), '请提供单行分组或维度名称')
  return value
}

// 复用设计器的来源与项目目录。历史制品中的同号 ID 不得拿本地变量解释。
export async function scorecardBindings(ruleId, revisionId) {
  const source = revisionId == null
    ? { sourceType: 'WORKSPACE', sourceId: ruleId }
    : { sourceType: 'REVISION', sourceId: revisionId }
  async function load() {
    const rule = await unwrap(getDefinition(ruleId))
    check(String(rule?.id) === ruleId && ['SCORE', 'SCORE_ADV'].includes(rule.modelType), '结构化评分操作仅适用评分卡')
    const project = rule.scope === 'GLOBAL' ? '0' : engineId(rule.projectId)
    requireAction('rule:edit', project)
    const catalog = await unwrap(getRuleReferenceCatalog(ruleId, source))
    requireExecutionIdentity(catalog?.executionIdentity, ruleId, source)
    check(catalog.status === 'AVAILABLE' && catalog.localEditingAllowed === true, '修订的本地引用尚未确认，不能新增绑定')
    const variables = await unwrap(listVariablesByProject(project))
    const refs = buildReferenceCatalog(variables.filter(v => v.scope === 'GLOBAL' || String(v.projectId) === project)).refs
    const byId = new Map(refs.filter(ref => ref.refType === 'VARIABLE').map(ref => [String(ref.id), ref]))
    function reference(id, output = false) {
      check(typeof id === 'string' || Number.isSafeInteger(id), '请使用真实变量 ID，大整数请传十进制字符串')
      const ref = byId.get(engineId(id))
      check(ref?.refCode && ref.varType, '变量不可用或不属于当前规则，请按项目查询变量 ID')
      check(!output || ref.varSource !== 'ENGINE', '引擎变量不能作为输出字段')
      return createReferenceOperand(ref)
    }
    return { type: rule.modelType, project, reference }
  }
  const current = await load()
  const used = new Map()
  return {
    type: current.type,
    reference(id, output) {
      const operand = current.reference(id, output)
      used.set(String(id), operand)
      return operand
    },
    async verify() {
      const latest = await load()
      same([current.type, current.project], [latest.type, latest.project])
      for (const [id, operand] of used) same(operand, latest.reference(id))
    },
  }
}

// 首次设计没有修订号。只接受稳定 ID 作为绑定依据，变量元数据和引用结构由同一个设计器目录生成。
export function initialScorecard(input, bindings) {
  const advanced = bindings.type === 'SCORE_ADV'
  const list = advanced ? 'dimensionGroups' : 'scoreItems'
  const target = input.resultVar
  const ref = target?.operand
  const ids = [input.resultVarId, target?._varId, target?.varId, target?.refId, ref?.refId].filter(v => v != null)
  check(ids.length && ids.every(v => (typeof v === 'string' || Number.isSafeInteger(v)) && engineId(v) === engineId(ids[0])),
    '首版评分卡必须指定唯一的总分变量 resultVarId，不能通过名称或编码绑定')
  check([target?._refType, target?.refType, ref?.refType].every(v => v == null || v === 'VARIABLE') &&
    (!ref || ref.kind === 'REFERENCE' && !ref.relativePath && ref.versionMode !== 'FIXED'),
  '总分必须绑定普通变量，不能覆盖固定版本或表达式')
  const total = bindings.reference(ids[0], true)
  const max = advanced ? 10000 : 1000
  const model = {
    initialScore: number(input.initialScore ?? (advanced ? 100 : 0), -max, max, '初始分'),
    resultVar: levelVarFromOperand(total),
    levelVar: levelVarFromOperand(null),
    thresholds: [],
  }
  const rows = input[list] ?? []
  check(Array.isArray(rows), list + ' 必须为数组')
  if (input.resultVarId != null) {
    fields(input, ['initialScore', 'resultVarId', list, 'thresholds'])
    check(input.thresholds === undefined || Array.isArray(input.thresholds) && !input.thresholds.length,
      '非空等级映射请使用完整的设计器格式')
    model[list] = rows.map(row => advanced ? group(row, bindings) : scoreItem(row, bindings))
  } else {
    // 兼容已有设计器 JSON，包括仅给出 resultVar._varId 的旧请求。
    Object.assign(model, input, { resultVar: model.resultVar })
    model[list] = rows
  }
  checkScoreBindings(model)
  return model
}

function condition(input, bindings) {
  fields(input, ['varId', 'operator', 'value'])
  const leftOperand = bindings.reference(input.varId)
  const type = normalizeVarType(leftOperand.valueType)
  const { operator, value } = input
  const spec = findConditionOperator(operator, type, leftOperand)
  check(spec && !spec.rightContext && !spec.rightValueType && operator !== '*', '请选用该变量类型支持的普通比较、区间或空值运算符')
  const leaf = { ...createEmptyLeaf(), leftOperand, operator }
  if (spec.noValue) {
    check(value === undefined, '该运算符无需比较值')
    return leaf
  }
  check(['string', 'number', 'boolean'].includes(typeof value), '比较值须为常量，区间用逗号分隔')
  if (isRangeOperator(operator)) requireRangeBounds(value, type)
  else if (type === 'NUMBER') {
    const parts = ['in', 'not_in'].includes(operator) ? String(value).split(',') : [value]
    check(parts.every(isValidDecimalText), '比较值必须是有效数值')
  } else if (type === 'BOOLEAN') check(['true', 'false'].includes(String(value)), '布尔值必须为 true 或 false')
  else check(['STRING', 'DATE', 'ENUM'].includes(type), '请选择可直接比较的标量变量')
  leaf.rightOperand = createLiteralOperand(value, type)
  return leaf
}

function scoreRule(input, bindings) {
  fields(input, ['score', 'conditions', 'op', 'otherwise'])
  const score = number(input.score, -9999, 9999, '分值')
  check(input.otherwise === undefined || typeof input.otherwise === 'boolean', 'otherwise 必须为布尔值')
  if (input.otherwise === true) {
    check(input.conditions === undefined && input.op === undefined, '兜底分箱不能指定条件')
    return { score, conditionRoot: createEmptyGroup() }
  }
  const op = input.op ?? 'AND'
  check(['AND', 'OR'].includes(op) && Array.isArray(input.conditions) && input.conditions.length, '分箱需要非空条件或明确 otherwise:true')
  return { score, conditionRoot: { ...createEmptyGroup(op), children: input.conditions.map(row => condition(row, bindings)) } }
}

function checkOrder(rules) {
  for (const rule of rules.slice(0, -1)) {
    const root = scoreConditionRoot(rule)
    check(root.children?.length, '首命中评分中兜底分箱只能放在最后，请使用 insert 插在兜底前')
  }
}

function dimension(input, bindings) {
  fields(input, ['varLabel', 'weight', 'subScoreVarId', 'rules'])
  check(Array.isArray(input.rules) && input.rules.length, '维度需要至少一个分箱')
  const rules = input.rules.map(row => scoreRule(row, bindings))
  checkOrder(rules)
  return { varLabel: label(input.varLabel), weight: weight(input), rules,
    subScoreOperand: input.subScoreVarId == null ? null : bindings.reference(input.subScoreVarId, true) }
}

function group(input, bindings) {
  fields(input, ['groupLabel', 'weight', 'dimensions'])
  check(Array.isArray(input.dimensions) && input.dimensions.length, '分组需要至少一个维度')
  return { groupLabel: label(input.groupLabel), weight: weight(input), dimensions: input.dimensions.map(row => dimension(row, bindings)) }
}

function setItemVariable(item, operand) {
  item.leftOperand = operand
  item.condVar = operand.code
  item.condVarType = operand.valueType
  item._varId = operand.refId
  item._refType = operand.refType
  delete item.condition
}

function scoreItem(input, bindings) {
  fields(input, ['conditionLabel', 'score', 'weight', 'varId', 'operator', 'value'])
  const { varId, operator, value } = input
  const leaf = condition({ varId, operator, value }, bindings)
  const item = { conditionLabel: input.conditionLabel === undefined ? '' : label(input.conditionLabel),
    score: number(input.score, -9999, 9999, '分值'), weight: weight(input),
    condOperator: operator, condValue: leaf.rightOperand?.value ?? '', rightOperand: leaf.rightOperand }
  setItemVariable(item, leaf.leftOperand)
  return item
}

// 路径只定位白名单内的容器。AI 不能直接注入原始 operand、脚本或替换已有数组。
export function changeScorecard(model, change, bindings) {
  const { op, path, before, after, index } = change
  fields(change, ['op', 'path', 'before', 'after', ...(op === 'insert' ? ['index'] : [])])
  const advanced = bindings.type === 'SCORE_ADV'
  check(path.every(part => Number.isInteger(part) || typeof part === 'string' && /^[a-zA-Z]+$/.test(part)), '评分路径无效')
  const key = path.at(-1)
  let parent = model
  for (const part of path.slice(0, -1)) {
    check((Array.isArray(parent) ? Number.isInteger(part) : plain(parent) && typeof part === 'string') &&
      Object.hasOwn(parent, part), '分组、维度或条件位置已变化，请重新读取修订')
    parent = parent[part]
  }
  check(plain(parent), '评分路径未对应有效对象')
  const pattern = path.map(part => Number.isInteger(part) ? '#' : part).join('.')
  const dim = 'dimensionGroups.#.dimensions.#'
  if (op === 'bind') {
    const result = pattern === 'resultVar' || pattern === 'levelVar'
    const sub = advanced && pattern === dim + '.subScoreOperand'
    const item = !advanced && pattern === 'scoreItems.#.leftOperand'
    const leaf = advanced && /^dimensionGroups\.#\.dimensions\.#\.rules\.#\.conditionRoot(?:\.children\.#)*\.leftOperand$/.test(pattern) && parent.type === 'leaf'
    check(result || sub || item || leaf, '绑定路径须为总分、等级、子分或条件左值')
    const holder = result ? parent[key] : item ? parent : null
    const old = result ? holder?.operand : parent[key]
    check(!holder?._refType || holder._refType === 'VARIABLE', '旧绑定并非普通变量，请先在设计器核对引用类型')
    check(!old || old.kind === 'REFERENCE' && old.refType === 'VARIABLE' && !old.relativePath && old.versionMode !== 'FIXED',
      '仅支持换绑普通变量，不能覆盖表达式、固定版本或对象路径')
    check(!item || old || !parent.condition, '请先在设计器确认旧评分项表达式')
    const oldId = old?.refId ?? holder?._varId
    same(oldId == null ? null : String(oldId), before === null ? null : engineId(before))
    const ref = bindings.reference(after, result || sub)
    check(String(ref.refId) !== String(oldId), '变量绑定没有变化')
    if (result || sub) {
      if (key !== 'levelVar') check(normalizeVarType(ref.valueType) === 'NUMBER', '总分与子分必须使用数值变量')
      parent[key] = result ? levelVarFromOperand(ref) : ref
    } else {
      const oldType = old?.valueType || holder?.condVarType
      check(!oldType || normalizeVarType(oldType) === normalizeVarType(ref.valueType), '换绑条件变量必须保持类型一致')
      check(findConditionOperator(item ? parent.condOperator : parent.operator, ref.valueType, ref), '新变量不支持此条件')
      if (item) setItemVariable(parent, ref)
      else parent.leftOperand = ref
    }
    return
  }
  check(op === 'append' || op === 'insert', '仅支持 append、insert、bind 或标量变更')
  const build = advanced
    ? new Map([['dimensionGroups', group], ['dimensionGroups.#.dimensions', dimension], [dim + '.rules', scoreRule]]).get(pattern)
    : pattern === 'scoreItems' && scoreItem
  check(build, '请选择对应评分卡的 dimensionGroups、dimensions、rules 或 scoreItems 列表')
  const rows = parent[key] ?? []
  check(Array.isArray(rows) && before === rows.length, 'before 必须是当前列表长度，请重新读取修订')
  const position = op === 'append' ? rows.length : index
  check(Number.isInteger(position) && position >= 0 && position <= rows.length, '插入位置超出范围')
  const additions = Array.isArray(after) ? after : [after]
  check(additions.length, '缺少新增评分配置')
  rows.splice(position, 0, ...additions.map(row => build(row, bindings)))
  if (key === 'rules') checkOrder(rows)
  parent[key] = rows
}

export function checkScoreBindings(model) {
  const inputs = new Set()
  const read = operand => {
    if (!operand) return
    for (const ref of collectOperandReferences(operand)) if (ref.refType === 'VARIABLE') inputs.add(String(ref.refId))
  }
  const outputs = new Set()
  function output(ref, numeric) {
    if (!ref || ref.refType !== 'VARIABLE') return
    const id = String(ref.refId)
    check(!numeric || normalizeVarType(ref.valueType) === 'NUMBER', '总分与子分需要数值变量')
    check(!outputs.has(id), '总分、等级和各维度子分不能使用相同的输出变量')
    outputs.add(id)
  }
  output(model.resultVar?.operand, true)
  if (model.thresholds?.length) output(model.levelVar?.operand, false)
  for (const row of model.thresholds || []) thresholdOperandKeys.forEach(key => read(row[key]))
  const visit = leaf => { read(leaf.leftOperand); read(leaf.rightOperand) }
  for (const item of model.scoreItems || []) visit(item)
  for (const g of model.dimensionGroups || []) {
    for (const d of g.dimensions || []) {
      read(d.operand)
      output(d.subScoreOperand, true)
      for (const rule of d.rules || []) walkConditionLeaves(scoreConditionRoot(rule), visit)
    }
  }
  for (const id of outputs) check(!inputs.has(id), '评分输出不能覆盖输入变量')
}
