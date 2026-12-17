import { createExactNumber, isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { normalizeVarType } from '@/constants/conditionOperators'

/** 按精确数字格式解析输入。空文本视为空对象，拒绝数组和标量作为整个参数表。 */
export function inputObject(text) {
  const value = parseExactJson(text || '{}')
  if (!isObject(value)) throw new Error('输入参数必须是 JSON 对象')
  return value
}

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) && !isExactNumber(value)
}

/** 优先保留调用方已有的完整字段名。只有顶层不存在同名键时才把点号解释为嵌套路径。 */
function pathParts(input, name) {
  return Object.hasOwn(input, name) ? [name] : name.split('.')
}

/** 按字段原名或嵌套路径取值，缺少路径返回 undefined，保留显式 null。 */
export function inputAt(input, name) {
  return pathParts(input, name).reduce((value, key) =>
    isObject(value) && Object.hasOwn(value, key) ? value[key] : undefined, input)
}

/**
 * 修改表单中的单个输入并返回新的完整 JSON。缺失、显式空值和有值是三种不同的测试场景。
 *
 * @param {string} text 编辑器中的 JSON 原文
 * @param {object} field 使用 scriptName 定位字段，fieldType 决定输入转换方式
 * @param {string} mode MISSING 删除键，NULL 写入 null，其他模式按类型写入 raw
 * @param {string} raw 控件输入原文，布尔值传 true 或 false 的文本，数字不要预先转为 Number
 * @returns {string} 保留精确数值的参数文本
 * @throws {Error} 输入格式无效或父节点已是非对象值
 */
export function changeTestInput(text, field, mode, raw) {
  const input = inputObject(text)
  const parts = pathParts(input, field.scriptName)
  let parent = input
  for (const key of parts.slice(0, -1)) {
    if (!Object.hasOwn(parent, key)) {
      if (mode === 'MISSING') return text
      parent[key] = Object.create(null)
    }
    if (!isObject(parent[key])) throw new Error('父字段已有其他类型的值，请在 JSON 中修改')
    parent = parent[key]
  }
  const key = parts.at(-1)
  if (mode === 'MISSING') delete parent[key]
  else if (mode === 'NULL') parent[key] = null
  else {
    const type = normalizeVarType(field.fieldType)
    if (type === 'NUMBER') parent[key] = createExactNumber(raw)
    else if (type === 'BOOLEAN') {
      if (!['true', 'false'].includes(raw)) throw new Error('请选择 true 或 false')
      parent[key] = raw === 'true'
    } else if (['LIST', 'MAP', 'OBJECT'].includes(type)) {
      const value = parseExactJson(raw)
      if (type === 'LIST' ? !Array.isArray(value) : !isObject(value)) throw new Error(type === 'LIST' ? '请输入 JSON 数组' : '请输入 JSON 对象')
      parent[key] = value
    } else parent[key] = raw
  }
  return stringifyExactJson(input, 2)
}
