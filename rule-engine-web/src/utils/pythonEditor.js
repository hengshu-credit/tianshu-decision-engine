import { isExactNumber } from './exactJson'

export const MAX_PACKAGE_TEXT_BYTES = 512 * 1024

const languages = {
  py: 'python', json: 'json', jsonc: 'json', yaml: 'yaml', yml: 'yaml', toml: 'toml', sql: 'sql', xml: 'xml',
  js: 'javascript', mjs: 'javascript', cjs: 'javascript', jsx: 'javascript', ts: 'typescript', tsx: 'typescript',
  md: 'markdown', markdown: 'markdown', html: 'html', htm: 'html', css: 'css', scss: 'scss', less: 'less',
  txt: 'plaintext', csv: 'plaintext', ini: 'plaintext', cfg: 'plaintext', lock: 'plaintext',
}

export function pythonFileLanguage(path) {
  const suffix = path.split('.').at(-1).toLowerCase()
  return Object.hasOwn(languages, suffix) ? languages[suffix] : undefined
}

export function packageTree(files) {
  const root = { children: new Map() }
  for (const file of files) {
    let parent = root
    let path = ''
    const parts = file.path.split('/')
    for (const [index, name] of parts.entries()) {
      path = path ? path + '/' + name : name
      if (!parent.children.has(name)) parent.children.set(name, { name, path, children: new Map() })
      parent = parent.children.get(name)
      if (index === parts.length - 1) parent.file = file
    }
  }
  const branch = node => Array.from(node.children.values()).sort((a, b) => Number(!!a.file) - Number(!!b.file) || a.name.localeCompare(b.name))
    .map(child => child.file ? { path: child.path, label: child.name, file: child.file }
      : { path: child.path, label: child.name, children: branch(child) })
  return branch(root)
}

// 仅生成独立模块，不读取或改写业务源码。标识符必须来自已保存入口。
const plainTypes = { integer: 'int', number: 'float', string: 'str', boolean: 'bool', null: 'None', object: 'dict', array: 'list' }
const bounds = { minimum: 'ge', exclusiveMinimum: 'gt', maximum: 'le', exclusiveMaximum: 'lt',
  minItems: 'min_length', maxItems: 'max_length', minLength: 'min_length', maxLength: 'max_length', pattern: 'pattern' }

function literal(value) {
  if (value === null) return 'None'
  if (typeof value === 'boolean') return value ? 'True' : 'False'
  if (typeof value === 'string') return JSON.stringify(value)
  if (isExactNumber(value) || typeof value === 'number' && Number.isFinite(value)) return String(value)
  if (Array.isArray(value)) return '[' + value.map(literal).join(', ') + ']'
  if (typeof value === 'object') return '{' + Object.entries(value).map(([k,v]) => literal(k) + ': ' + literal(v)).join(', ') + '}'
  throw new Error('契约值无法转为 Python 字面量')
}

function typeHint(schema) {
  if (schema.format || schema.enum || schema.const || schema.prefixItems || schema.properties && Object.keys(schema.properties).length)
    throw new Error('此字段包含结构化声明或专用格式。请在完整 Schema 中核对，或保留原函数声明生成适配器。')
  const variants = schema.anyOf || schema.oneOf
  if (variants) return variants.map(typeHint).join(' | ')
  if (Array.isArray(schema.type)) return schema.type.map(type => typeHint({ ...schema, type })).join(' | ')
  if (schema.type === 'array' && schema.items) return 'list[' + typeHint(schema.items) + ']'
  if (schema.type === 'object' && schema.additionalProperties && typeof schema.additionalProperties === 'object') return 'dict[str, ' + typeHint(schema.additionalProperties) + ']'
  return plainTypes[schema.type] || 'Any'
}

function declaration(config, direction) {
  const schema = config[direction + 'Schema'] || {}
  const parts = []
  for (const [name, definition] of Object.entries(schema.properties || {})) {
    const path = '/' + name.replaceAll('~', '~0').replaceAll('/', '~1')
    const meta = (config.fieldCatalog || []).find(col => col.direction === direction.toUpperCase() && col.publicPath === path)
    const native = meta?.nativePath?.slice(1).replaceAll('~1','/').replaceAll('~0','~') || name
    const args = [typeHint(definition)]
    if (name !== native) args.push('alias=' + literal(name))
    if (direction === 'input' && meta?.aliases?.length) args.push('aliases=' + literal(meta.aliases))
    args.push('required=' + literal(Boolean(schema.required?.includes(name))))
    if (direction === 'input' && Object.hasOwn(definition, 'default')) args.push('default=' + literal(definition.default))
    if (definition.title) args.push('label=' + literal(definition.title))
    if (definition.description) args.push('description=' + literal(definition.description))
    for (const [key, arg] of Object.entries(bounds)) if (Object.hasOwn(definition, key)) args.push(arg + '=' + literal(definition[key]))
    parts.push('    ' + literal(native) + ': field(' + args.join(', ') + '),')
  }
  if (!parts.length) throw new Error('当前契约未登记可生成的字段')
  return '{\n' + parts.join('\n') + '\n}'
}

export function pythonAdapter(entrypoint, config = {}, directions = []) {
  const match = /^([a-zA-Z_]\w*(?:\.[a-zA-Z_]\w*)*):([a-zA-Z_]\w*)$/.exec(entrypoint?.target || '')
  if (!match) throw new Error('请选择有效的模块和入口，再生成适配器')
  if (match[1] === 'tianshu_adapter') throw new Error('当前入口已指向接入适配器')
  const initial = 'from ' + match[1] + ' import ' + match[2] + ' as _original\n'
  if (entrypoint.kind === 'FACTORY') {
    if (directions.length) throw new Error('工厂入口的字段声明应放在实例的实际调用方法上')
    return initial + '\n\ndef create_model():\n    return _original()\n'
  }
  const selected = [...new Set(directions)].filter(item => ['input','output'].includes(item))
  const declares = selected.map(key => '_contract[' + literal(key + 's') + '] = ' + declaration(config, key))
  const imports = declares.length ? 'from tianshu import field, model\n' + (declares.some(line => /\bAny\b/.test(line)) ? 'from typing import Any\n' : '') : ''
  const metadata = declares.length ? '_contract = dict(getattr(_original, "__tianshu_contract__", {}))\n' + declares.join('\n') + '\n\n@model(**_contract)\n' : ''
  return 'from functools import wraps\n' + imports + initial + '\n\n' + metadata + '@wraps(_original)\ndef predict(*args, **kwargs):\n    return _original(*args, **kwargs)\n'
}

const snippet = (label, detail, code, dependency = '') => ({ label, detail, code, dependency, snippet: true, kind: 'SNIPPET' })
const resource = (name, detail, dependency, code) => snippet('ts-' + name, detail, 'from tianshu import resource\n' + code, dependency)
export const pythonSnippets = [
  snippet('ts-model', '整体对象入口', 'from tianshu import model\n\n@model(input_mode="PAYLOAD", outputs={"score": float})\ndef ${1:predict}(data):\n    return {"score": float(data[${2:"score"}])}\n$0'),
  snippet('ts-model-params', '独立参数入口', 'from tianshu import model\n\n@model(input_mode="PARAMETERS", outputs={"score": float})\ndef ${1:predict}(score: float):\n    return {"score": score}\n$0'),
  snippet('ts-factory', '模型工厂', 'class ${1:Scorer}:\n    def predict(self, data):\n        return {"score": data["score"]}\n$0'),
  snippet('ts-field', '字段约束', 'field(${1:float}, ge=${2:0})$0'),
  snippet('ts-union', '联合类型', 'field(${1:int} | ${2:str})$0'),
  snippet('ts-optional', '可省略与可空字段', 'field(${1:str} | None, default=None)$0'),
  snippet('ts-alias', '输入字段别名', 'field(${1:int}, alias="${2:publicName}", aliases=["${3:oldName}"])$0'),
  snippet('ts-kwargs', '附加参数', 'def ${1:predict}(**options: float):\n    return {"score": sum(options.values())}\n$0'),
  resource('resource', '常驻只读资源', '', '\n@resource\ndef ${1:mapping}():\n    return {"low": 1, "high": 2}\n$0'),
  resource('joblib', '加载 Joblib 模型', 'joblib', 'import joblib\n\n@resource\ndef estimator():\n    return joblib.load("${1:models/model.joblib}")\n$0'),
  resource('xgboost', '加载 XGBoost 模型', 'xgboost', 'from xgboost import Booster\n\n@resource\ndef estimator():\n    model = Booster()\n    model.load_model("${1:models/model.ubj}")\n    return model\n$0'),
  resource('lightgbm', '加载 LightGBM 模型', 'lightgbm', 'from lightgbm import Booster\n\n@resource\ndef estimator():\n    return Booster(model_file="${1:models/model.txt}")\n$0'),
  resource('catboost', '加载 CatBoost 模型', 'catboost', 'from catboost import CatBoost\n\n@resource\ndef estimator():\n    model = CatBoost()\n    model.load_model("${1:models/model.cbm}")\n    return model\n$0'),
  resource('torch', '加载 TorchScript 模型', 'torch', 'import torch\n\n@resource\ndef estimator():\n    return torch.jit.load("${1:models/model.pt}", map_location="cpu").eval()\n$0'),
  snippet('ts-pyg', '创建 PyG 图输入', 'from torch_geometric.data import Data\n\ngraph = Data(x=${1:node_features}, edge_index=${2:edge_index})\n$0', 'torch-geometric'),
  resource('onnx', '加载 ONNX 会话', 'onnxruntime', 'from onnxruntime import InferenceSession\n\n@resource\ndef estimator():\n    return InferenceSession("${1:models/model.onnx}", providers=["CPUExecutionProvider"])\n$0'),
  resource('pmml', '加载 PMML 评估器', 'jpmml-evaluator · JPype1 · 兼容 JVM', 'from jpmml_evaluator import make_evaluator\n\n@resource\ndef estimator():\n    return make_evaluator("${1:models/model.pmml}").verify()\n$0'),
  resource('csv', '加载只读 CSV', 'pandas', 'import pandas as pd\n\n@resource\ndef dataset():\n    return pd.read_csv("${1:data/mapping.csv}")\n$0'),
  resource('parquet', '加载只读 Parquet', 'pandas · pyarrow', 'import pandas as pd\n\n@resource\ndef dataset():\n    return pd.read_parquet("${1:data/mapping.parquet}")\n$0'),
  resource('json', '加载 JSON 映射', '', 'import json\nfrom pathlib import Path\n\n@resource\ndef mapping():\n    return json.loads(Path("${1:data/mapping.json}").read_text(encoding="utf-8"))\n$0'),
  resource('numpy', '只读内存映射', 'numpy', 'import numpy as np\n\n@resource\ndef dataset():\n    return np.load("${1:data/array.npy}", mmap_mode="r", allow_pickle=False)\n$0'),
  snippet('ts-risk-pipeline', '依次应用两个评分函数', 'def ${1:predict}(data):\n    score = ${2:application_score}(data) + ${3:behavior_score}(data)\n    return {"score": score}\n$0'),
  snippet('ts-warmup', '预热已登记的资源', 'from tianshu import warmup\n\n@warmup\ndef prepare():\n    ${1:estimator}()\n$0'),
  snippet('ts-shutdown', '释放常驻资源', 'from tianshu import shutdown\n\n@shutdown\ndef close():\n    ${1:reader}().close()\n$0'),
]

export function plainPythonSnippet(value) { return value.replace(/\$\{\d+:([^}]*)\}/g, '$1').replace(/\$0/g, '') }
