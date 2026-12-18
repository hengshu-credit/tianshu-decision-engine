import { readCatalog as parse } from '../../../rule-engine-web/src/assistant/catalog.mjs'
export { themes } from '../../../rule-engine-web/src/assistant/catalog.mjs'

const demos = {
  A01: ['定位拒绝条件', '在天枢决策流设计器中选中低分拒绝连线，直接用原条件编辑器调整。', 'condition'],
  B01: ['检查草稿', '打开该规则的生命周期，核对草稿和发布检查项。', 'lifecycle'],
  C01: ['查看判断依据', '对照天枢设计器中的原分支条件。', 'explain'],
  D01: ['查看对应执行日志', '按示例项目与 Trace ID 定位天枢执行记录。', 'log'],
  G01: ['进入规则测试', '在该修订的设计器内打开原生测试执行窗口。', 'test'],
  H02: ['查看样本对比', '查看固定样本的两份结果，修改时定位到天枢原分支。', 'compare'],
  M01: ['查看模型字段', '前往示例模型的天枢详情页，使用原有字段映射工具。', 'model'],
  N01: ['查看发布准备', '打开天枢的规则详情，由原生命周期入口处理。', 'lifecycle'],
  P01: ['打开评审表', '导出已提供的两份样例结果。', 'report'],
  P02: ['打开执行日志', '在天枢执行日志中查看指定记录。', 'log'],
}
export function readCatalog(text) {
  return parse(text, demos)
}

export function openDemo(u, id) {
  const action = demos[id]?.[2]
  if (!action) return
  if (action === 'report') return u.review()
  if (action === 'compare' || action === 'explain') {
    u.workspace()
    u.switchTo(u.sessions.find((s) => s.example === 'compare'))
    if (action === 'explain') u.send('解释准入分数判断节点', 'Ask')
    return
  }
  u.openEngine(action)
}
