import { isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'

export const PYTHON_PACKAGE = 'PYTHON_PACKAGE'
export const pythonFileAccept = '.py,.zip,.7z,.tar,.tar.gz,.tgz,.tar.bz2,.tbz2,.tar.xz,.txz'
const pythonExtensions = pythonFileAccept.split(',')
export const isPythonPackageFile = name => pythonExtensions.some(extension => String(name || '').toLowerCase().endsWith(extension))
export const modelFormatLabel = format => format === PYTHON_PACKAGE ? 'Python 模型包' : format
export const supportsModelExecution = format => ['PMML', 'ONNX', PYTHON_PACKAGE].includes(format)

export function createPythonConfigForm() {
  return { environmentVersionId: '', kind: 'FUNCTION', target: '', method: '', inputMode: 'PAYLOAD', warmupJson: '', workers: undefined }
}

export function pythonConfigJson(form) {
  if (!form.environmentVersionId) throw new Error('请选择已就绪的 Python 环境版本')
  const target = form.target.trim()
  if (!target) throw new Error('请填写 Python 执行入口，例如 credit.score:evaluate')
  const entrypoint = { kind: form.kind, target, inputMode: form.inputMode }
  if (form.kind === 'FACTORY' && form.method.trim()) entrypoint.method = form.method.trim()
  const warmupCases = parseExactJson((form.warmupJson || '').trim() || '[]')
  if (!Array.isArray(warmupCases) || warmupCases.some(item => !item || typeof item !== 'object' || Array.isArray(item)
      || !Object.hasOwn(item, 'input') || !Object.hasOwn(item, 'expected') || !item.input
      || typeof item.input !== 'object' || Array.isArray(item.input) || isExactNumber(item.input))) {
    throw new Error('验分用例应为 JSON 数组，每项需要输入对象 input 和已确认的预期结果 expected')
  }
  return stringifyExactJson({ environmentVersionId: form.environmentVersionId, entrypoint, warmupCases, workers: form.workers })
}

export function schemaTypes(schema = {}) {
  if (schema.anyOf || schema.oneOf) return [...new Set((schema.anyOf || schema.oneOf).flatMap(schemaTypes))]
  return Array.isArray(schema.type) ? schema.type : [schema.type || 'any']
}

export function pythonField(config, direction, name = '') {
  const path = '/' + name.replaceAll('~','~0').replaceAll('/','~1')
  const entry = config.fieldCatalog?.find(item => item.direction === direction && item.publicPath === path)
  const schema = (direction === 'INPUT' ? config.inputSchema : config.outputSchema) || {}
  const property = schema.properties?.[name] ?? entry?.schema
  return { ...entry, required: schema.required?.includes(name) ?? entry?.required ?? false,
    types: schemaTypes(property), schema: property || {}, nullable: schemaAllowsNull(property, schema) }
}

// 必填约束判断字段是否出现，null 则由该字段的类型和取值范围决定。
export function schemaAllowsNull(property, root, depth = 0) {
  if (!property || depth > 32) return undefined
  if (property.$ref) {
    if (!property.$ref.startsWith('#/$defs/')) return undefined
    const target = property.$ref.slice(2).split('/').reduce((node, key) =>
      node?.[key.replaceAll('~1', '/').replaceAll('~0', '~')], root)
    return schemaAllowsNull(target, root, depth + 1)
  }
  if (Object.hasOwn(property, 'const') && property.const !== null) return false
  if (Array.isArray(property.enum) && !property.enum.includes(null)) return false
  const branches = property.anyOf || property.oneOf
  if (Array.isArray(branches)) {
    const values = branches.map(branch => schemaAllowsNull(branch, root, depth + 1))
    if (values.includes(true)) return true
    return values.includes(undefined) ? undefined : false
  }
  if (property.properties) return false
  const types = schemaTypes(property)
  return types.includes('null') || types.includes('any')
}

export function pythonValidationLabel(config, direction, name) {
  const { required, nullable } = pythonField(config, direction, name)
  if (nullable == null) return '查看契约'
  return (required ? '必填' : '可省略') + (nullable ? ' · 可传 null' : ' · 不可传 null')
}
