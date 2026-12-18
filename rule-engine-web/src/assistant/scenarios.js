import source from '../../../docs/product/2026-12-17-tianshu-ai-scenarios.md?raw'
import { readCatalog } from './catalog.mjs'

// 场景仅用于填写提问，不对引擎发请求，不隐式引用页面数据。
export const groups = readCatalog(source)
const byId = new Map(groups.flatMap((group) => group.items.map((item) => [item.id, item])))

export function filterScenarios(query, priority) {
  const words = query.trim().toLowerCase().split(/\s+/)
  return groups
    .map((group) => ({
      ...group,
      items: group.items.filter((item) => {
        if (priority && item.priority !== priority) return false
        const text = [group.theme, group.name, item.id, item.label, item.question, item.source, item.result]
          .join(' ')
          .toLowerCase()
        return words.every((word) => text.includes(word))
      }),
    }))
    .filter((group) => group.items.length)
}

// 先匹配当前设计器或具体页面，再匹配所在模块。首项是最常用的提问。
const pages = {
  DecisionFlow: 'C01 C02 B02 F04 G01 G04 B04 D02',
  DecisionTree: 'C01 B02 G01 F02 G04 E02 B03',
  DecisionTable: 'B02 F04 G01 G04 B03 B01',
  RuleSet: 'B02 H03 F04 B04 G04 B01',
  Scorecard: 'C03 F02 G01 I02 H02 G04',
  AdvancedScorecard: 'C03 E01 F02 G01 I02 H02',
  ScriptEditor: 'C04 F01 F04 B03 J01 G02',
  RuleDetail: 'B01 N02 N01 I03 N03 G04 B04 E02',
  ModelDetail: 'M01 E03 I02 J03 F01 D03',
  ApiDetail: 'K03 K02 K01 O03 K04 D03',
  ApprovalDetail: 'N02 B04 G04 N01 P01 N03',
  AccountProfile: ['修改登录密码前需要哪些权限？', '如何调整主题和菜单位置？', '忘记密码后如何找回？'],
}
const modules = {
  dashboard: 'H01 I01 I03 L04 P04 I04 H03 D03',
  project: 'A02 A04 N04 E04 O01 O04',
  designer: 'B02 G01 B03 G04 B01 E02',
  rule: 'A02 B01 B02 N02 O01 I03 G01 N01',
  variable: 'E01 A03 E02 F02 O02 E04 O03 B03',
  list: ['如何排查名单命中结果和预期不一致？', '名单更新后，怎样检查受影响的规则？', 'D04', 'B04', 'P03'],
  datasource: 'K01 K02 K03 K04 O03 D03 B04',
  database: ['怎样排查数据库查询超时？', '如何检查查询参数与返回字段的映射？', 'J04', 'E01', 'F02'],
  sftp: [
    '怎样把文件放入自己的 AI 专用目录？',
    'SFTP 文件已经上传，为什么无法引用？',
    '如何排查文件解析失败？',
    'J04',
  ],
  model: 'M01 E03 J03 I02 D03 F02',
  function: 'C04 B04 E02 F02 G01 J01',
  test: 'G01 G02 G03 G04 F01 F03 B04',
  lineage: 'E01 E02 E03 E04 B03 K02',
  experiment: 'M02 M03 M04 I04 I03 N03',
  log: 'D01 D02 D03 J01 F03 H04 D04 J02',
  billing: 'L01 L02 L03 L04 K02 K04',
  approval: 'N01 N02 B01 N03 P01 G04',
  ledger: ['如何整理今天的策略变更记录？', 'P04', 'P01', 'O04'],
  transfer: ['N04', '导入前要核对哪些资源绑定？', 'B03', 'N03'],
  account: [
    '如何给同事开通 AI 助手？',
    '为什么有菜单权限却看不到某个项目？',
    '怎样配置只读角色？',
    '如何核对账户的实际权限？',
  ],
  system: ['如何检查当前环境的服务连通性？', '怎样核对配置变更记录？', 'J03', 'J02'],
  expression: 'C04 B03 F02 G01',
}
export function recommendations(name, path, ref, position = '') {
  const items = pages[name] || modules[path?.split('/')[1]] || ['这个页面可以完成哪些操作？', 'O01', 'O04']
  const selected = ref?.label || ''
  let first = []
  if (/^节点/.test(selected)) first = ['C01', 'G04']
  else if (/^(连线|阈值)/.test(selected)) first = ['怎样理解这条分支的判断条件和边界？', 'G01', 'H02']
  else if (/^(指标|图表)/.test(selected)) first = ['这个指标的统计口径是什么，出现波动时应该先核对什么？']
  else if (/^操作/.test(selected)) first = ['使用这个操作需要哪些权限和前置条件？']
  else if (selected) first = ['这个字段是什么意思，如何核对它的取值？']
  else if (/入参|输入字段|请求参数/.test(position)) first = ['F01', 'F02', 'B03']
  else if (/出参|输出字段|返回参数/.test(position)) first = ['F04', 'A04', 'B03']
  else if (/执行日志|调用日志|执行记录/.test(position)) first = ['D01', 'D02', 'D03']
  else if (/生命周期|发布检查|版本对比/.test(position)) first = ['N02', 'B01', 'N01']
  else if (/外数|供应商/.test(position)) first = ['K01', 'K03', 'K02']
  const ids = Array.isArray(items) ? items : items.split(' ')
  return [...new Set([...first, ...ids])].map((id) => byId.get(id)?.question || id)
}
