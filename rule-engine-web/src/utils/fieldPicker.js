import { pickerReferenceCategory } from './pickerCategories'
import { declaredContentType } from '@/constants/varTypes'
import { VARIABLE_SOURCE_OPTIONS } from '@/constants/variableSources'
import { RULE_MODEL_LABELS } from './ruleCallConfig'

export const FIELD_ROW_HEIGHT = 36
export const FIELD_PAGE_SIZES = [25, 30, 50, 100, 200, 500]

const numericTypes = new Set(['NUMBER', 'INTEGER', 'INT', 'LONG', 'FLOAT', 'DOUBLE', 'DECIMAL', 'BIGDECIMAL', 'PROBABILITY'])
export function pickerTypeMatches(actual, expected) {
  const type = String(actual || '').toUpperCase()
  const wanted = String(expected || '').toUpperCase()
  if (!wanted || wanted === 'ANY') return true
  if (numericTypes.has(wanted)) return numericTypes.has(type)
  if (wanted === 'LIST' || wanted === 'ARRAY') return ['LIST', 'ARRAY'].includes(type)
  return type === wanted
}

// Object/ANY 是函数的动态返回声明（如 arrGet），不等同于固定对象类型的字段。
export function pickerFunctionTypeMatches(actual, expected) {
  return ['', 'OBJECT', 'ANY'].includes(String(actual || '').toUpperCase()) || pickerTypeMatches(actual, expected)
}

const typeIcons = {
  STRING: 'Abc', TEXT: 'Abc', CHAR: 'a', ENUM: 'E',
  NUMBER: 'N', PROBABILITY: 'N', BYTE: '123', SHORT: '123', INTEGER: '123', INT: '123', LONG: '123',
  FLOAT: '1.2', DOUBLE: '1.0', DECIMAL: '1.2', BIGDECIMAL: '1.2', BOOLEAN: 'T/F', BOOL: 'T/F',
  DATE: 'D', LOCALDATE: 'D', DATETIME: 'DT', LOCALDATETIME: 'DT', TIMESTAMP: 'DT',
  LIST: '[]', ARRAY: '[]', COLLECTION: '[]', SET: '[]', VECTOR: '[]', OBJECT: '{}', MAP: '{k}',
  MODEL: 'M', FUNCTION: 'ƒ', RULE: 'R', OPERATOR: '∑', API: 'API', DATABASE: 'DB', SFTP: 'FTP',
  PROJECT: '项目', DATASOURCE: '外数', ANY: '动态', NULL: 'null', VOID: 'void',
}

export function fieldTypeIcon(type) {
  const name = String(type ?? '').trim()
  const key = name.toUpperCase()
  return Object.hasOwn(typeIcons, key) ? typeIcons[key] : name && name !== '?' ? name : '未声明'
}

export function fieldIdentity(item) {
  if (item._function) {
    const fn = item.function || {}
    return `FUNCTION:${fn.functionId ?? fn.id ?? item.varCode}`
  }
  const id = item._varId ?? item.refId ?? item.id ?? item.varObj?.id
  const type = item._refType || item.refType || item._ref?.refType || item.varObj?.refType || 'REF'
  const path = ['EXTERNAL_API', 'API_CONTEXT'].includes(type) ? `:${item.relativePath || ''}` : ''
  return id != null ? `${type}:${id}${path}` : `${pickerReferenceCategory(item)}:${item.varCode}`
}

function source(item) {
  if (item._resource) return null
  const ref = item._ref || {}
  const category = pickerReferenceCategory(item)
  if (item._refType === 'API_CONTEXT') return { key: `${category}:${ref.apiId || 'current'}`, code: '', label: ref.apiModuleLabel || ref.apiLabel || '当前 API', category, protocol: true }
  const prefix = { object: 'object', model: 'model', external: 'api' }[category]
  if (!prefix) return null
  const id = ref[`${prefix}Id`] ?? item[`${prefix}Id`] ?? item.varObj?.[`${prefix}Id`]
  const code = ref[`${prefix}Code`] || item[`${prefix}Code`] || String(item.varCode || '').split('.')[0]
  const label = ref[`${prefix}Label`] || ref[`${prefix}Name`] || item[`${prefix}Label`] || code
  return { key: `${category}:${id ?? code}`, id, code, label, category }
}

/** Build a display index once per catalogue change. References always retain their original IDs. */
export function buildFieldTree(items) {
  const roots = []
  const nodes = new Map()
  const groups = new Map()
  for (const item of items) {
    const key = fieldIdentity(item)
    if (nodes.has(key)) continue
    const group = source(item)
    const node = { key, item, name: item.varLabelText || item.varLabel || item.varCode || '', code: item.varCode || '', type: declaredContentType(item), category: item._function ? 'function' : pickerReferenceCategory(item), parent: null, children: [], selectable: !item.disabled }
    nodes.set(key, node)
    if (!group) { roots.push(node); continue }
    if (!groups.has(group.key)) {
      const ref = item._ref || {}
      const parent = { key: `group:${group.key}`, name: group.label, code: group.code, category: group.category, protocol: group.protocol, type: group.category === 'model' ? 'MODEL' : 'OBJECT', item: null, version: ref.modelVersion ?? ref.objectVersion, catalogMode: item.catalogMode, parent: null, children: [], selectable: false }
      if (group.id != null && ['model', 'object'].includes(group.category)) parent.item = {
        _versionGroup: true, _varId: group.id, _refType: group.category === 'model' ? 'MODEL' : 'DATA_OBJECT_ROOT',
        versionOwnerId: group.id, varCode: group.code, varLabel: group.label, varType: parent.type,
        _ref: { category: group.category, modelVersion: ref.modelVersion, objectVersion: ref.objectVersion,
          modelFormat: ref.modelFormat, objectType: ref.objectType }, ...item._groupVersion,
        catalogMode: item.catalogMode,
      }
      // 数据对象/模型根节点也可作为整体字段引用；类型过滤仍会按目标类型收紧 selectable。
      parent.selectable = !!parent.item && item.groupSelectable !== false
      groups.set(group.key, { parent, fields: [] })
      if (!group.protocol) { nodes.set(parent.key, parent); roots.push(parent) }
    }
    if (item.rootReference || group.category === 'external' && item.relativePath === '$') {
      const parent = groups.get(group.key).parent
      nodes.delete(parent.key)
      parent.key = key
      parent.item = { ...item, _versionGroup: ['object', 'model'].includes(group.category) }
      parent.type = node.type
      parent.selectable = !item.disabled
      nodes.set(key, parent)
      continue
    }
    groups.get(group.key).fields.push(node)
    if (node.name.startsWith(group.label + '/')) node.name = node.name.slice(group.label.length + 1)
  }
  for (const { parent, fields } of groups.values()) {
    const byId = new Map(fields.map(node => [String(node.item._varId ?? node.item.id), node]))
    const byCode = new Map(fields.map(node => [node.code, node]))
    for (const node of fields) {
      const parentId = node.item.parentFieldId ?? node.item.varObj?.parentFieldId ?? node.item._ref?.varObj?.parentFieldId
      let owner = parentId != null ? byId.get(String(parentId)) : null
      // Protocol paths and model schemas have no parent IDs: prefixes are only display hierarchy.
      if (!owner) {
        let path = node.code
        while (path.includes('.') || path.includes('[')) {
          path = path.slice(0, Math.max(path.lastIndexOf('.'), path.lastIndexOf('[')))
          const candidate = byCode.get(path)
          if (candidate && ['OBJECT', 'LIST', 'ARRAY', 'MAP'].includes(candidate.type.toUpperCase())) { owner = candidate; break }
        }
      }
      // A malformed/cyclic source schema must not make the picker recurse forever.
      let ancestor = owner
      const seen = new Set([node.key])
      while (ancestor && !seen.has(ancestor.key)) { seen.add(ancestor.key); ancestor = ancestor.parent }
      if (ancestor) owner = null
      // 当前 API 的模块已在分类栏，不再增加一个需要点击的目录层。
      node.parent = owner || (parent.protocol ? null : parent)
      if (node.parent) node.parent.children.push(node)
      else roots.push(node)
    }
  }
  return { roots, nodes }
}

export function fieldAncestors(node) {
  const parents = []
  let parent = node?.parent
  while (parent) { parents.unshift(parent); parent = parent.parent }
  return parents
}

const subtypeLabels = {
  standalone: { ...Object.fromEntries(VARIABLE_SOURCE_OPTIONS.map(option => [option.value, option.label])), ENGINE: '引擎内部字段' },
  constant: { SYSTEM: '系统常量', CUSTOM: '自定义常量' },
  object: { INPUT: '输入对象', OUTPUT: '输出对象', INOUT: '输入输出' },
  model: { ONNX: 'ONNX', PMML: 'PMML' },
  rule: RULE_MODEL_LABELS,
  list: { BLACK: '黑名单', WHITE: '白名单', GREY: '灰名单', OTHER: '其他' },
  function: { SCRIPT: 'QL 脚本', JAVA: 'Java 类', BEAN: 'Spring Bean' },
}

function fieldSubtype(category, item) {
  if (!item) return null
  const ref = item._ref || {}
  const raw = item.resource || item.function || item.rule || item.varObj || ref.varObj || {}
  switch (category) {
    case 'standalone': {
      const source = item.varSource ?? ref.varSource ?? raw.varSource
      return source === 'DATABASE' ? 'DB' : source
    }
    case 'constant': {
      const system = item.systemConstant ?? raw.systemConstant
      if (typeof system !== 'boolean') return null
      return system ? 'SYSTEM' : 'CUSTOM'
    }
    case 'object': return item.objectType ?? ref.objectType ?? raw.objectType
    case 'model': return item.modelFormat ?? ref.modelFormat ?? raw.modelFormat
    case 'rule': return item.modelType ?? raw.modelType
    case 'list': return item.listType ?? raw.listType
    case 'function': return item.implType ?? raw.implType
    default: return null
  }
}

/** 二级目录只接受已知业务类型。实例名称、编码和未知类型都保留在右侧。 */
export function fieldCategoryGroups(tree) {
  const groups = new Map()
  for (const root of tree.roots) {
    const code = fieldSubtype(root.category, root.item)
    if (code == null || !Object.hasOwn(subtypeLabels[root.category], code)) continue
    const key = `${root.category}:${code}`
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(root)
  }
  const result = []
  for (const [category, labels] of Object.entries(subtypeLabels)) {
    for (const [code, label] of Object.entries(labels)) {
      const key = `${category}:${code}`
      const roots = groups.get(key)
      if (roots) result.push({ key, category, label, roots, count: roots.length })
    }
  }
  return result
}

export function filterFieldTree(tree, expectedType) {
  if (!expectedType) return tree
  const nodes = new Map()
  const keep = node => {
    node.children = node.children.filter(keep)
    const compatible = node.item && (node.item._function ? pickerFunctionTypeMatches(node.type, expectedType) : pickerTypeMatches(node.type, expectedType))
    node.selectable = node.selectable && !!compatible
    if (!compatible && !node.children.length) return false
    nodes.set(node.key, node)
    return true
  }
  return { roots: tree.roots.filter(keep), nodes }
}

/** Query matching preserves ancestors without materializing any DOM. */
export function visibleFieldRows(tree, expanded, category, query, expandAll = false) {
  const keyword = String(query || '').trim().toLowerCase()
  const searchFields = node => [node.name, node.code, node.item?.searchText || '']
  const matches = new Set()
  const ranks = new Map()
  if (keyword) {
    for (const node of tree.nodes.values()) {
      if (category !== 'all' && node.category !== category) continue
      if (searchFields(node).some(value => value.toLowerCase().includes(keyword))) {
        matches.add(node.key)
        const rank = [node.name, node.code].some(value => value.toLowerCase().startsWith(keyword)) ? 1 : 2
        ranks.set(node.key, Math.min(ranks.get(node.key) || 3, rank))
        fieldAncestors(node).forEach(parent => { matches.add(parent.key); ranks.set(parent.key, Math.min(ranks.get(parent.key) || 3, rank)) })
      }
    }
  }
  const result = []
  const ordered = nodes => keyword ? nodes.slice().sort((a, b) => (ranks.get(a.key) || 3) - (ranks.get(b.key) || 3)) : nodes
  const visit = (node, depth, inheritedMatch = false) => {
    if (category !== 'all' && node.category !== category) return
    if (keyword && !inheritedMatch && !matches.has(node.key)) return
    const ownMatch = inheritedMatch || (keyword && searchFields(node).some(value => value.toLowerCase().includes(keyword)))
    // 全目录列筛选必须区分全局搜索命中的内容和仅供定位的祖先。
    result.push(expandAll && keyword && !ownMatch ? { node, depth, contextOnly: true } : { node, depth })
    if (expandAll || keyword || expanded.has(node.key)) ordered(node.children).forEach(child => visit(child, depth + 1, ownMatch))
  }
  ordered(tree.roots).forEach(node => visit(node, 0))
  return result
}
