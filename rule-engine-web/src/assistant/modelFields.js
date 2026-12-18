import { buildReferenceCatalog } from '@/utils/referenceCatalog'
import { operandFromReferenceFields } from '@/utils/operand'
import { loadPagedCatalog } from '@/utils/pagedCatalog'
import { getVariableTree } from '@/api/dataObject'
import { listVariablesByProject, listVariables } from '@/api/variable'
import { hasPermission } from '@/security/permissionState'
import { readFieldSheet } from '@/api/assistant'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { pythonField, PYTHON_PACKAGE } from '@/utils/pythonModel'

const aliases = {
  direction: ['方向', '输入输出', '输入/输出'],
  fieldName: ['模型字段', '模型字段名', '字段名', '原始名称'],
  refType: ['引用类型', '资源类型'],
  varId: ['引用ID', '变量ID', '资源ID', '字段ID'],
  fieldLabel: ['字段说明', '中文名称', '字段标签'],
  fieldType: ['字段类型', '类型'],
  defaultValue: ['默认值'],
  sampleValue: ['示例值', '样例值', '测试值'],
  recordResult: ['记录结果'],
}
const safe = (key) => !['__proto__', 'prototype', 'constructor'].includes(key)
const id = (value) => /^[1-9]\d{0,18}$/.test(String(value)) && BigInt(value) <= 9223372036854775807n
export function tableRows(rows) {
  if (!Array.isArray(rows) || rows.length < 2 || rows.length > 5001)
    throw Error('字段表应包含一行表头和 1 至 5000 行数据')
  const keys = rows[0].map((c) => {
    const label = String(c).trim()
    return Object.keys(aliases).find((k) => k === label || aliases[k].includes(label))
  })
  if (!keys.includes('fieldName')) throw Error('字段表需要 fieldName 或“模型字段名”列')
  const headers = keys.filter(Boolean)
  if (new Set(headers).size !== headers.length) throw Error('存在重复的字段表列')
  return rows
    .slice(1)
    .filter((row) => row.some((v) => String(v).trim()))
    .map((row) => {
      const item = {}
      keys.forEach((key, i) => {
        if (key && row[i] != null && row[i] !== '') item[key] = row[i]
      })
      return item
    })
}
export function delimited(text, separator = ',') {
  const result = []
  let row = [],
    value = '',
    quoted = false
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (c === '"') {
      if (quoted && text[i + 1] === '"') {
        value += '"'
        i++
      } else if (quoted || !value) quoted = !quoted
      else throw Error('CSV 引号不完整')
    } else if (!quoted && c === separator) {
      row.push(value)
      value = ''
    } else if (!quoted && (c === '\r' || c === '\n')) {
      if (c === '\r' && text[i + 1] === '\n') i++
      if (value || row.length) result.push([...row, value])
      row = []
      value = ''
    } else value += c
  }
  if (quoted) throw Error('CSV 引号没有闭合')
  if (value || row.length) result.push([...row, value])
  return tableRows(result)
}
export async function readMapping(file) {
  if (!file) return []
  if (!file.size || file.size > 5242880) throw Error('请选择 5 MiB 以内的字段表')
  if (/\.xlsx$/i.test(file.name)) return tableRows((await readFieldSheet(file)).data)
  const raw = (await file.text()).replace(/^\uFEFF/, '')
  if (/\.json$/i.test(file.name)) {
    const rows = parseMetadataResponse(raw)
    if (!Array.isArray(rows) || !rows.length || rows.length > 5000)
      throw Error('JSON 字段表须为 1 至 5000 项的数组')
    return rows
  }
  if (!/\.(csv|tsv)$/i.test(file.name)) throw Error('仅支持 XLSX、CSV、TSV、JSON 字段表')
  return delimited(raw, /\.tsv$/i.test(file.name) ? '\t' : ',')
}
export async function referenceFields(projectId) {
  const p = projectId || 0
  const [vars, constants, tree] = await Promise.all([
    listVariablesByProject(p),
    hasPermission(['constant:view', 'builtin-constant:view'])
      ? loadPagedCatalog(listVariables, { projectId: p, varSource: 'CONSTANT' })
      : null,
    getVariableTree(p),
  ])
  const list = (resp) => (Array.isArray(resp?.data) ? resp.data : resp?.data?.records || [])
  const catalog = buildReferenceCatalog([...list(vars), ...list(constants)], tree?.data?.tree || list(tree))
  return catalog.refs.filter(
    (r) =>
      id(r.id) &&
      r.varObj?.status !== 0 &&
      (!r.varObj?.projectId || String(r.varObj.projectId) === '0' || String(r.varObj.projectId) === String(p)),
  )
}
const numeric = /^(NUMBER|INTEGER|INT|LONG|DOUBLE|FLOAT|DECIMAL|BIGDECIMAL|SHORT|BYTE|PROBABILITY)$/
function family(type) {
  const key = String(type || '').toUpperCase()
  if (numeric.test(key)) return 'NUMBER'
  if (['CHAR', 'STRING', 'ENUM'].includes(key)) return 'STRING'
  if (['MAP', 'OBJECT'].includes(key)) return 'OBJECT'
  if (['VECTOR', 'LIST', 'ARRAY', 'TENSOR'].includes(key)) return 'LIST'
  if (['BOOLEAN', 'BOOL'].includes(key)) return 'BOOLEAN'
  return key
}
function compatible(t, u) {
  return Boolean(t && u && family(t) === family(u))
}
function normalizeRow(row, model) {
  if (!row || typeof row.fieldName !== 'string' || !row.fieldName.trim() || !safe(row.fieldName))
    throw Error('模型字段名不能为空，且必须保留原始大小写')
  let direction = String(row.direction || '').toUpperCase()
  if (['输入', '入参'].includes(direction)) direction = 'INPUT'
  if (['输出', '出参'].includes(direction)) direction = 'OUTPUT'
  if (!direction) {
    const input = model.inputFields?.some((f) => f.fieldName === row.fieldName)
    const output = model.outputFields?.some((f) => f.fieldName === row.fieldName)
    if (Boolean(input) === Boolean(output)) throw Error('请核对字段名称并明确输入输出方向 · ' + row.fieldName)
    direction = input ? 'INPUT' : 'OUTPUT'
  }
  if (!['INPUT', 'OUTPUT'].includes(direction)) throw Error('方向必须为 INPUT 或 OUTPUT')
  const refType = row.refType ? String(row.refType).toUpperCase() : ''
  const varId = String(row.varId ?? '')
  if (
    (refType || varId) &&
    (!id(varId) || !['VARIABLE', 'CONSTANT', 'DATA_OBJECT', 'DATA_OBJECT_ROOT'].includes(refType))
  )
    throw Error('引用类型及 ID 必须同时提供 · ' + row.fieldName)
  if (direction === 'OUTPUT' && refType === 'CONSTANT') throw Error('不能将模型结果写入常量')
  return { ...row, direction, refType, varId }
}
function sample(value, type) {
  if (typeof value !== 'string' || family(type) === 'STRING') return value
  if (family(type) === 'NUMBER' && !/^-?(0|[1-9]\d*)(\.\d+)?([Ee][+-]?\d+)?$/.test(value))
    throw Error('数值测试样例无效')
  if (family(type) === 'BOOLEAN' && !/^(true|false)$/.test(value)) throw Error('布尔测试样例应为 true 或 false')
  return ['NUMBER', 'BOOLEAN', 'OBJECT', 'LIST'].includes(family(type)) ? parseExactJson(value) : value
}
export function modelConfig(model) {
  const c = model.modelConfig
  if (!c) return {}
  return typeof c === 'string' ? parseExactJson(c) : c
}
function operand(ref) {
  return JSON.stringify(
    operandFromReferenceFields({
      varCode: ref.refCode,
      _varId: ref.id,
      _refType: ref.refType,
      varLabel: ref.refLabel?.label || ref.refCode,
      varType: ref.varType,
    }),
  )
}
export function mapFields(model, rows, refs) {
  if (!Array.isArray(rows) || rows.length > 5000) throw Error('请检查字段表内容和数量')
  const byField = new Map()
  for (const source of rows) {
    const row = normalizeRow(source, model)
    const key = row.direction + ':' + row.fieldName
    if (byField.has(key)) throw Error('字段表存在重复项 · ' + key)
    byField.set(key, row)
  }
  const result = { ...model },
    changes = [],
    issues = [],
    unmatched = [],
    bindings = [],
    testInput = {}
  const python = model.modelFormat === PYTHON_PACKAGE ? modelConfig(model) : null
  for (const dir of ['INPUT', 'OUTPUT']) {
    const input = dir === 'INPUT',
      key = input ? 'inputFields' : 'outputFields'
    const operandKey = input ? 'sourceOperand' : 'targetOperand'
    const seen = new Set()
    result[key] = (model[key] || []).map((field) => {
      const name = field.fieldName
      if (!name || !safe(name) || seen.has(name)) throw Error('模型中的字段名缺失或不唯一，请检查原始契约')
      seen.add(name)
      const lookup = dir + ':' + name
      const row = byField.get(lookup)
      byField.delete(lookup)
      const type = field.fieldType || field.dataType
      if (row?.fieldType && !compatible(row.fieldType, type)) issues.push(lookup + ' · 字段表类型与模型不一致')
      const next = { ...field }
      const explicit = Boolean(row?.varId)
      if (explicit || (!field.varId && !field[operandKey] && (!rows.length || row))) {
        const matches = explicit
          ? refs.filter((r) => r.refType === row.refType && String(r.id) === row.varId)
          : refs.filter((r) => r.refCode === name && (input || r.refType !== 'CONSTANT'))
        if (matches.length === 1) {
          const ref = matches[0]
          const current =
            typeof field[operandKey] === 'string' && field[operandKey]
              ? JSON.parse(field[operandKey])
              : field[operandKey]
          if (!compatible(type, ref.varType))
            issues.push(lookup + ' · 引用类型不兼容 ' + type + ' / ' + ref.varType)
          else if (current && !['REFERENCE', 'PATH'].includes(current.kind))
            issues.push(lookup + ' · 已有复杂表达式，请在原页面处理')
          else if (current?.kind === 'PATH' && explicit)
            issues.push(lookup + ' · 保留已有路径表达式，请在原页面核对')
          else if (
            String(field.varId) !== String(ref.id) ||
            field.refType !== ref.refType ||
            !field[operandKey]
          ) {
            Object.assign(next, {
              varId: ref.id,
              refType: ref.refType,
              scriptName: ref.refCode,
              [operandKey]: operand(ref),
            })
            bindings.push({
              direction: dir,
              fieldName: name,
              varId: String(ref.id),
              refType: ref.refType,
              refCode: ref.refCode,
              method: explicit ? '字段表 ID' : '唯一候选，待确认',
            })
            changes.push({
              field: lookup,
              before: field.varId ? field.refType + ' #' + field.varId : '未绑定',
              after: ref.refCode + ' · ' + ref.refType + ' #' + ref.id,
            })
          }
        } else if (explicit || matches.length > 1)
          issues.push(
            lookup + (explicit ? ' · 指定引用不可见或已失效' : ' · 存在同名候选，请补充 refType 和 varId'),
          )
        else unmatched.push(lookup)
      }
      const set = (k, v) => {
        if (v === undefined || v === field[k]) return
        next[k] = v
        changes.push({ field: lookup + ' · ' + k, before: field[k], after: v })
      }
      if (row) {
        if (row.fieldLabel != null) set('fieldLabel', String(row.fieldLabel))
        if (input && row.defaultValue !== undefined) {
          if (field.defaultOperand) issues.push(lookup + ' · 已有默认表达式，请先在模型详情核对')
          else
            set(
              'defaultValue',
              typeof row.defaultValue === 'string' ? row.defaultValue : stringifyExactJson(row.defaultValue),
            )
        }
        if (input && row.sampleValue !== undefined) {
          const val = sample(row.sampleValue, type)
          if (python && val === null && pythonField(python, dir, name).nullable === false)
            issues.push(lookup + ' · Python 契约不接受 null')
          testInput[next.scriptName || name] = val
        }
        if (!input && row.recordResult !== undefined) {
          if (!/^(true|false|是|否|0|1)$/i.test(String(row.recordResult))) throw Error('记录结果只支持是或否')
          set('recordResult', /^(true|是|1)$/i.test(String(row.recordResult)))
        }
      }
      return next
    })
  }
  for (const key of byField.keys()) issues.push(key + ' · 原始模型中不存在此字段')
  return { result, changes, issues, unmatched, bindings, testInput }
}
