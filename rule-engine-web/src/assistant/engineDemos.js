import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { hasPermission } from '@/security/permissionState'
import { withProjectContext } from '@/utils/projectContext'

// 模型只能转交指引链接。页面、额外操作权限和演示目标由控制台固定，打开时再次复核。
const demos = {
  '/rule': { id: 'create-rule', title: '新建规则', permission: 'rule:create' },
  '/test': { id: 'offline-test', title: '单笔离线测试', permission: 'rule:edit' },
  '/log': { id: 'trace', title: '按 Trace ID 排查执行结果' },
  '/lineage': { id: 'lineage', title: '查看上游依赖与下游影响' },
}

export function availableDemo(path, scope) {
  const demo = demos[path]
  const menu = SIDEBAR_MENUS.find(item => item.index === path)
  if (demo && menu && hasPermission('account:ai-use') && hasPermission(menu.permission, scope)
    && hasPermission(demo.permission, scope)) return demo
}

export function menuLink(path, projectId, demo) {
  const target = withProjectContext(path, projectId)
  const query = new URLSearchParams(target.query)
  if (demo) query.set('aiGuide', demo.id)
  return location.origin + location.pathname + '#' + path + (query.size ? '?' + query : '')
}

export function demoOptions(projectId) {
  const scope = projectId ? { projectId } : undefined
  return SIDEBAR_MENUS.flatMap(({ index, label }) => {
    const demo = availableDemo(index, scope)
    return demo ? [{ id: menuLink(index, projectId, demo), label: demo.title, detail: label }] : []
  })
}
