import { resourcePermission, moduleViews } from './builtinPermissions'
import { hasPermission } from './permissionState'
import { operationPagePath, recordConsoleActivity } from './operationActivity'

const modules = { LEDGER_ARTICLE: 'ledger', SYSTEM_SETTING: 'system', VARIABLE: 'variable', CONSTANT: 'constant', DATA_OBJECT_ROOT: 'object', DATA_OBJECT: 'object', DATA_FIELD: 'object', DATA_OBJECT_FIELD: 'object', FIELD_VALIDATION: 'validation', MODEL: 'model', MODEL_OUTPUT: 'model', FUNCTION: 'function', EXTERNAL_API: 'datasource', EXTERNAL_DATASOURCE: 'datasource', DATABASE: 'database', SFTP: 'sftp', RULE: 'rule', RULE_PROJECT_BINDING: 'rule', LIST: 'list', LIST_LIBRARY: 'list', LIST_RECORD_BATCH: 'list', PROJECT: 'project', BILLING_CONFIG: 'billing', BILLING_POLICY: 'billing', EXPERIMENT: 'experiment' }
const types = { standalone: 'VARIABLE', constant: 'CONSTANT', object: 'DATA_OBJECT', model: 'MODEL', external: 'EXTERNAL_API', rule: 'RULE', list: 'LIST_LIBRARY', database: 'DATABASE', sftp: 'SFTP', function: 'FUNCTION' }

export function resourceViewPermission(type) { if (type === 'TRANSFER_PLAN') return 'transfer:view'; return ['variable','constant','object','validation','function'].includes(modules[type]) ? moduleViews(modules[type]) : modules[type] ? modules[type] + ':view' : '' }
export function resourceActionPermission(type, action, owner) {
  if (type === 'PYTHON_ENVIRONMENT') return 'model:' + action
  if (type === 'TRANSFER_PLAN') return action === 'view' ? 'transfer:view' : 'transfer:import'
  if (owner && ['variable','constant','object','validation','function'].includes(modules[type])) return resourcePermission(modules[type], owner, action)
  if (['variable','constant','object','validation','function'].includes(modules[type])) {
    const options = [modules[type], 'builtin-' + modules[type]]
    if (type === 'VARIABLE') options.push('constant', 'builtin-constant')
    return options.map(module => module + ':' + action)
  }
  return modules[type] ? modules[type] + ':' + action : ''
}

function identity(item) {
  const rawType = item._refType || item.refType || item._ref?.refType || (item._function ? 'FUNCTION' : types[item._ref?.category])
  const type = ({ EXTERNAL: 'EXTERNAL_API', OBJECT: 'DATA_OBJECT' })[rawType] || rawType
  const id = item._varId ?? item.refId ?? item.id ?? item.varObj?.id ?? item.function?.functionId ?? item.function?.id
  return { type, id }
}

export function canViewPickerItem(item) {
  const { type, id } = identity(item)
  // 无持久化 ID 的内置运算和当前编辑对象的局部协议字段不属于资源目录。
  if (type === 'API_CONTEXT' || type === 'FUNCTION' && id == null) return type !== 'FUNCTION' || hasPermission('builtin-function:view')
  if (type === 'MOCK_RULE') return hasPermission(item.builtin ? 'builtin-mock:view' : 'mock:view', item)
  const row = item.varObj || item.function || item._ref || item
  if (['variable','constant','object','function'].includes(modules[type]) && (row.scope || row.builtIn != null || row.systemConstant))
    return hasPermission(resourcePermission(modules[type], row, 'view'))
  return hasPermission(resourceViewPermission(type))
}

export function recordPickerActivity(action, item, pagePath) {
  const { type, id } = identity(item)
  if (id == null || !modules[type] || !canViewPickerItem(item)) return
  const number = item.version ?? item.resource?.currentVersion ?? item.function?.version
  const version = number != null ? `v${number}` : item.versionId != null ? `ID ${item.versionId}` : undefined
  recordConsoleActivity({ action, pagePath: typeof pagePath === 'string' ? pagePath : operationPagePath(pagePath), resourceType: type, resourceId: String(id), name: item.varLabelText || item.varLabel || item.varCode || item.function?.funcName, ...(version ? { version } : {}) })
}
