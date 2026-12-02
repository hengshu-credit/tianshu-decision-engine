import { hasPermission } from './permissionState'

export const fieldTabs = { list: 'variable', objects: 'object', constants: 'constant', validations: 'validation', mock: 'mock' }
export const moduleViews = module => [module + ':view', 'builtin-' + module + ':view']
export const fieldViews = Object.values(fieldTabs).flatMap(moduleViews)

// 历史全局记录未标明来源时，同时要求业务和内置授权，与服务端行级过滤一致。
export function resourcePermission(module, row, action) {
  if (row?.varSource === 'CONSTANT' && module === 'variable') module = 'constant'
  const base = module + ':' + action
  const builtin = 'builtin-' + base
  const scope = { projectId: row?.projectId, scope: row?.scope }
  if (row?.systemConstant || row?.builtIn || row?.builtin) return { ...scope, code: builtin }
  if (row?.id && row.scope === 'GLOBAL' && row.builtIn == null && ['variable', 'constant', 'object', 'function'].includes(module))
    return { ...scope, allOf: [base, builtin] }
  return { ...scope, code: base }
}

export function canViewFieldTab(tab) {
  return !!fieldTabs[tab] && hasPermission(moduleViews(fieldTabs[tab]))
}
