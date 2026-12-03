import { createExactNumber, isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { normalizeVarType } from '@/constants/conditionOperators'

export function inputObject(text) {
  const value = parseExactJson(text || '{}')
  if (!isObject(value)) throw new Error('输入参数必须是 JSON 对象')
  return value
}

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) && !isExactNumber(value)
}

function pathParts(input, name) {
  return Object.hasOwn(input, name) ? [name] : name.split('.')
}

export function inputAt(input, name) {
  return pathParts(input, name).reduce((value, key) =>
    isObject(value) && Object.hasOwn(value, key) ? value[key] : undefined, input)
}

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
