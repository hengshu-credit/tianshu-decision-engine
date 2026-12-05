import { isExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'

export const PYTHON_PACKAGE = 'PYTHON_PACKAGE'
export const pythonFileAccept = '.py,.zip,.tar,.tar.gz'
export const isPythonPackageFile = name => /\.(?:py|zip|tar|tar\.gz)$/i.test(name || '')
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
  const warmupCases = parseExactJson(form.warmupJson.trim() || '[]')
  if (!Array.isArray(warmupCases) || !warmupCases.length || warmupCases.some(item => !item || typeof item !== 'object' || Array.isArray(item)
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
  return { ...entry, required: Boolean(schema.required?.includes(name)), types: schemaTypes(schema.properties?.[name]),
    schema: schema.properties?.[name] || {} }
}
