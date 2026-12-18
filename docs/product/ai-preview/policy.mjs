// 固定的两份离线结果，只汇总记录，不用浏览器执行规则或根据用户输入推演任意阈值。
const snapshots = [
  [300, 399, 92, '拒绝', '拒绝'],
  [400, 449, 128, '拒绝', '拒绝'],
  [450, 499, 36, '通过', '拒绝'],
  [500, 549, 169, '通过', '通过'],
  [550, 599, 235, '通过', '通过'],
  [600, 649, 303, '通过', '通过'],
  [650, 699, 176, '通过', '通过'],
  [700, 850, 117, '通过', '通过'],
  [null, null, 24, '人工复核', '人工复核'],
]
const records = snapshots.flatMap(([min, max, count, original, candidate]) =>
  Array.from({ length: count }, (_, i) => ({
    score: min == null ? null : min + Math.round((i * (max - min)) / (count - 1)),
    outcomes: { 450: original, 500: candidate },
  })),
)
export const logs = records.map((_, i) => ({
  id: 'TS' + (2612170001 + i),
  ...records[(i * 177 + 241) % records.length],
}))
export const rate = (n) => ((n * 100) / logs.length).toFixed(2) + '%'
export const valid = (v) => Number.isInteger(v) && v >= 300 && v <= 850
export function compare(base, goal) {
  if (![base, goal].every((value) => [450, 500].includes(value))) throw new RangeError('没有对应的历史结果')
  const metrics = (t) =>
    ['通过', '拒绝', '人工复核'].map((label) => logs.filter((r) => r.outcomes[t] === label).length)
  const before = metrics(base),
    after = metrics(goal)
  const changed = logs.filter((row) => row.outcomes[base] !== row.outcomes[goal])
  return { base, goal, before, after, changed, delta: after[0] - before[0] }
}

export function intent(text, mode, base) {
  const targets = {
    执行日志: '/log',
    模型: '/model',
    阈值: '/condition',
    规则详情: '/lifecycle',
    规则测试: '/test',
    审批管理: '/approval',
    变量管理: '/variable',
    决策流: '/rule',
    规则管理: '/rule',
  }
  if (/打开|跳转|切换|进入|前往/.test(text)) {
    const title = Object.keys(targets).find((name) => text.includes(name))
    if (title) return { kind: 'navigate', target: targets[title], title }
  }
  if (/模型/.test(text)) return { kind: 'model' }
  if (/变量/.test(text)) return { kind: 'variable' }
  if (/发布|审批|送审/.test(text)) return { kind: 'lifecycle' }
  const nums = text.match(/-?\d+(?:\.\d+)?/g) || []
  const threshold = Number(nums.at(-1) ?? (base === 500 ? 480 : 500))
  const target = text.match(/TS\d{10}/i)?.[0]?.toUpperCase()
  if (target || /这笔|这条|拒绝原因|为何拒绝|日志|追踪/.test(text)) return { kind: 'log', target }
  if (/报告|报表|Excel|导出/i.test(text)) return { kind: 'report' }
  if (/测试|试算|边界|用例/.test(text)) return { kind: 'test' }
  if (/排查|诊断|异常|报错|失败/.test(text) || mode === 'Debug') return { kind: 'debug' }
  if (
    /阈值|调整|改到|改为|调到|改成|变更|影响|低于|小于|分以下|提高到|降到|上调|下调|设置为|设为/.test(text) &&
    nums.length
  ) {
    return valid(threshold) ? { kind: 'compare', threshold } : { kind: 'invalid' }
  }
  if (/阈值|调整|改分/.test(text)) return { kind: 'condition' }
  if (/解释|分析|逻辑|条件|节点|规则|分支|评分|通过率/.test(text)) return { kind: 'explain' }
  return { kind: 'help' }
}
