import { inspectNative } from '@/assistant/engineActions'
import { demoOptions } from '@/assistant/engineDemos'
import { runNativeAction } from '@/assistant/nativeActions'
import { engineTopics } from '@/assistant/engineTopics'
import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { clearCurrentUser, setCurrentUser, setPermissionEnforcement } from '@/security/permissionState'
import book from '../../../../rule-engine-server/src/main/resources/ai/engine.json'
import { RULE_MODEL_LABELS } from '@/utils/ruleCallConfig'

vi.unmock('@/api/project')
vi.unmock('@/api/definition')
vi.unmock('@/api/variable')
vi.unmock('@/api/dataObject')
vi.unmock('@/api/ruleList')
vi.unmock('@/api/model')
vi.unmock('@/api/function')
vi.unmock('@/api/experiment')
vi.unmock('@/api/database')
vi.unmock('@/api/sftp')
vi.unmock('@/api/datasource')
vi.unmock('@/api/billing')

const navigate = (keyword, projectId) => inspectNative('inspect_navigation', { keyword, projectId })
const grants = ['rule:view', 'rule:edit', 'rule:create', 'lineage:view', 'log:view', 'database:view', 'variable:view']
function login(permissions, extra = {}) {
  setPermissionEnforcement(true)
  setCurrentUser({ userId: 17, permissions: ['account:ai-use', ...permissions], ...extra })
}
beforeEach(() => login(grants))
afterEach(() => {
  clearCurrentUser()
  setPermissionEnforcement(false)
})

test('所有一级菜单均有对应手册、原因和操作指引，空查询只给精简目录', async () => {
  expect(Object.keys(engineTopics).sort()).toEqual(SIDEBAR_MENUS.map(menu => menu.index).sort())
  for (const topic of Object.values(engineTopics)) {
    expect(book.skills.some(skill => skill.id === topic.skill)).toBe(true)
    expect(topic.why).toBeTruthy()
    expect(topic.steps.length).toBeGreaterThanOrEqual(2)
  }
  const { pages } = await navigate('')
  expect(pages.map(p => p.path)).toContain('/rule')
  expect(pages.some(p => p.steps || p.demoUrl || p.terms)).toBe(false)
})

test.each([
  ['请演示一下怎样新建一条规则', '/rule', '规则编码', 'create-rule'],
  ['在哪里配置决策表', '/rule', '模型类型', 'create-rule'],
  ['怎么做单笔离线测试', '/test', '版本来源', 'offline-test'],
  ['这笔为什么被拒绝', '/log', '表达式追踪树', 'trace'],
  ['按 TRACE id 查日志', '/log', '时间范围', 'trace'],
  ['修改变量会影响哪些下游规则', '/lineage', '关系方向', 'lineage'],
  ['查库 SQL 查询', '/database', '执行查询'],
  ['规则怎么发布', '/rule', '提交评审'],
  ['怎样批量测试规则', '/test', '下载模板'],
  ['生产调用怎么做', '/test', '提交审批'],
])('%s 优先匹配目标，操作步骤和演示不能串到同页其他任务', async (question, path, action, demo) => {
  const { pages } = await navigate(question)
  expect(pages[0].path).toBe(path)
  expect(pages[0].why).toBeTruthy()
  expect(pages[0].steps.join('')).toContain(action)
  if (demo) expect(new URL(pages[0].demoUrl).hash).toBe('#' + path + '?aiGuide=' + demo)
  else expect(pages[0]).not.toHaveProperty('demoUrl')
  expect(pages[0]).not.toHaveProperty('terms')
})

test('规则模型选型按名称返回用途、示例与校验方法，不混淆复杂和普通类型', async () => {
  for (const label of Object.values(RULE_MODEL_LABELS)) {
    const { pages } = await navigate(label + '是什么')
    expect(pages[0].models).toEqual([{ label, purpose: expect.any(String), example: expect.any(String), check: expect.any(String) }])
  }
  const comparison = (await navigate('复杂评分卡和评分卡有什么区别')).pages[0].models
  expect(comparison.map(m => m.label)).toEqual(['复杂评分卡', '评分卡'])
  expect(comparison[0].purpose).toContain('分段')
  expect(comparison[1].purpose).toContain('权重')
  expect((await navigate('九种规则怎么选')).pages[0].models).toHaveLength(9)
})

test('项目、菜单及操作权限分别判断，关键词不能控制演示路径', async () => {
  login(grants, { projectAccessMode: 'SELECTED', projectIds: ['7', '8'],
    projectPermissionOverrides: { 7: { 'rule:create': 'DENY' }, 8: { 'rule:view': 'DENY' } } })
  const { pages } = await navigate('/rule', '7')
  expect(pages).toHaveLength(1)
  expect(new URL(pages[0].url).hash).toBe('#/rule?projectId=7')
  expect(pages[0]).not.toHaveProperty('demoUrl')
  expect((await navigate('新建规则', '8')).pages).toEqual([])
  expect((await navigate('/test', '9')).pages).toEqual([])
  expect((await navigate('/test?aiGuide=create-rule')).pages).toEqual([])
  const link = (await navigate('单笔测试 https://elsewhere.invalid', '7')).pages[0].demoUrl
  expect(new URL(link).origin).toBe(location.origin)
  expect(new URL(link).hash).toBe('#/test?projectId=7&aiGuide=offline-test')
})

test('超长项目 ID 只在独立标识字段返回，避免链接中出现脱敏占位符', async () => {
  const projectId = '9223372036854775807'
  const { pages } = await navigate('/rule', projectId)
  expect(pages[0].projectId).toBe(projectId)
  expect(new URL(pages[0].demoUrl).hash).toBe('#/rule?aiGuide=create-rule')
  expect(pages[0].notice).toContain('核对')
})

test('快捷命令和助手只返回当前项目可见的演示，切换身份不沿用旧选项', async () => {
  const links = demoOptions(7)
  expect(links.map(item => item.detail)).toEqual(['规则管理', '规则测试', '血缘分析', '执行日志'])
  for (const { id, label } of links) {
    const path = new URL(id).hash.slice(1).split('?')[0]
    const { pages } = await navigate(path, '7')
    expect(pages[0]).toMatchObject({ demoUrl: id, demo: label })
  }
  login(['rule:view', 'rule:create'], { projectPermissionOverrides: { 7: { 'rule:create': 'DENY' } } })
  expect(demoOptions(7)).toEqual([])
  expect(demoOptions(8).map(item => item.label)).toEqual(['新建规则'])
})

test('已派发的菜单查询不重复发起网络请求，返回前重新核验身份，凭据不进入查询', async () => {
  const action = { tool: 'inspect_navigation', mode: 'inspect', arguments: { keyword: '新建规则' } }
  const guard = vi.fn().mockImplementationOnce(() => {}).mockImplementationOnce(() => { throw Error('身份改变') })
  const network = vi.spyOn(globalThis, 'fetch').mockRejectedValue(new Error('意外发起网络请求'))
  try {
    const { signal } = new AbortController()
    await expect(runNativeAction(action, guard, signal)).rejects.toThrow('身份改变')
    const receipt = await runNativeAction(action, () => {}, signal)
    expect(receipt.data.pages[0].demo).toBe('新建规则')
    await expect(runNativeAction({ ...action, arguments: { password: 'invalid' } }, () => {}, signal))
      .rejects.toThrow('操作参数不允许')
    expect(network).not.toHaveBeenCalled()
  } finally {
    network.mockRestore()
  }
})
