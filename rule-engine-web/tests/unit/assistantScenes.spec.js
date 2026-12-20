import { filterScenarios, groups, recommendations } from '@/assistant/scenarios'
import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { installPicker } from '@/assistant/picker'

test('工作台与原型共用 16 类场景，可按编号、问题、来源和优先级交叉搜索', () => {
  expect(groups).toHaveLength(16)
  const items = groups.flatMap((group) => group.items)
  expect(new Set(items.map((item) => item.id)).size).toBe(64)
  expect(filterScenarios('l02', '')[0].items[0].question).toContain('多收了 18 笔')
  expect(filterScenarios('账单 多收', '')[0].items).toHaveLength(1)
  expect(filterScenarios('l02', 'P2')).toHaveLength(0)
  expect(filterScenarios('无此场景', '')).toEqual([])
})

test('每个一级业务模块有推荐提问，当前资源和点选目标优先', () => {
  for (const { index } of SIDEBAR_MENUS.filter((m) => m.index !== '/ai')) {
    const questions = recommendations('', index)
    expect(questions.length).toBeGreaterThanOrEqual(3)
    expect(questions).not.toContain('这个页面可以完成哪些操作？')
    expect(questions.every((q) => q.length > 5)).toBe(true)
  }
  expect(recommendations('ExecutionLog', '/log')[0]).toContain('拒绝')
  expect(recommendations('BillingList', '/billing')[0]).toContain('费用')
  expect(recommendations('ModelDetail', '/model/1')[0]).toContain('模型')
  expect(recommendations('DecisionFlow', '/designer/flow/1')[0]).toContain('当前节点')
  expect(recommendations('DecisionFlow', '/designer/flow/1', { label: '阈值 · 450' })[0]).toContain('边界')
})

test('点选收集可见业务摘要，不读取密码或触发原操作', () => {
  const router = {
    currentRoute: { value: { name: 'DashboardHome', params: {}, matched: [] } },
    beforeEach: () => vi.fn(),
  }
  const send = vi.fn()
  const picker = installPicker(router, send)
  const root = document.createElement('div')
  root.innerHTML =
    '<input type="password" placeholder="密码" value="example"><button data-sensitive>授权</button>' +
    '<div class="dashboard-metric"><span>通过率</span><strong>98.01%</strong></div>'
  document.body.append(root)
  const original = vi.fn()
  root.addEventListener('click', original)
  try {
    picker.begin('pick')
    root.querySelector('input').click()
    root.querySelector('button').click()
    expect(send).not.toHaveBeenCalled()
    root.querySelector('strong').click()
    expect(original).not.toHaveBeenCalled()
    expect(send).toHaveBeenCalledWith(
      'picked',
      expect.objectContaining({
        ref: expect.objectContaining({
          label: '指标 · 通过率',
          businessData: expect.objectContaining({ kind: 'METRIC', text: expect.stringContaining('98.01%') }),
        }),
      }),
    )
    expect(JSON.stringify(send.mock.calls)).not.toMatch(/example/)
    expect(document.querySelector('.ts-pick-box')).toBeNull()
  } finally {
    picker.dispose()
    root.remove()
  }
})
