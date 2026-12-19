import { shallowReactive } from 'vue'

// 对齐 dsh-better-sidebar 的 registerTab 思路。组件通过注册标签接入右侧宿主，
// 不需要修改 AiRightSidebar 的布局代码。注册函数返回清理函数，便于按插件生命周期卸载。
const tabs = shallowReactive([])

export function registerAiSidebarTab(tab) {
  if (!tab?.id || !tab.component) throw new Error('AI 侧栏标签缺少 id 或 component')
  const current = tabs.findIndex(item => item.id === tab.id)
  const normalized = { order: 100, ...tab }
  if (current >= 0) tabs.splice(current, 1, normalized)
  else tabs.push(normalized)
  tabs.sort((a, b) => a.order - b.order || a.id.localeCompare(b.id))
  return () => unregisterAiSidebarTab(normalized.id, normalized.component)
}

export function unregisterAiSidebarTab(id, component) {
  const index = tabs.findIndex(item => item.id === id && (!component || item.component === component))
  if (index >= 0) tabs.splice(index, 1)
}

export function aiSidebarTabs() {
  return tabs
}
