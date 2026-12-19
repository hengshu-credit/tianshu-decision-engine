import {
  clearCurrentUser,
  setCurrentUser,
  setPermissionEnforcement,
  filterMenus,
  isProjectPermission,
} from '@/security/permissionState'
import { SIDEBAR_MENUS } from '@/layout/layoutState'
import {
  allowed, assistant, captureApproval, closeConversation, commands, contextFor, disposeAssistant,
  changeModel, locateReference, send, switchConversation,
  messageVersionCount, switchMessageVersion,
} from '@/assistant/session'
import { listSessions, loadHistory } from '@/assistant/sessions'
import { mcpRequest } from '@/assistant/mcp'
import { automatic, proposalTools } from '@/assistant/engineGuide'
import { aiHistory, askAssistant, stopChat, reviewSnapshot, decideReview } from '@/api/assistant'

// 使用实际的原生适配器，HTTP 仍由公共 setup 中的 request mock 隔离。
vi.unmock('@/api/variable')
vi.unmock('@/api/project')
vi.unmock('@/api/definition')
vi.unmock('@/api/function')
vi.unmock('@/api/experiment')
vi.unmock('@/api/model')
vi.unmock('@/api/datasource')
vi.unmock('@/api/dataObject')
vi.unmock('@/api/database')
vi.unmock('@/api/billing')
vi.unmock('@/api/sftp')
vi.unmock('@/api/ruleList')

vi.mock('@/assistant/mcp', () => ({ engineService: {}, mcpRequest: vi.fn() }))
vi.mock('@/api/assistant', () => ({
  reviewSnapshot: vi.fn(),
  decideReview: vi.fn(),
  aiHistory: vi.fn(),
  saveConversationVersions: vi.fn().mockResolvedValue({}),
  askAssistant: vi.fn(),
  aiOptions: vi.fn(),
  stopChat: vi.fn().mockResolvedValue({}),
}))
const ai = 'account:ai-use'
function login(userId, permissions) {
  setPermissionEnforcement(true)
  setCurrentUser({
    userId,
    username: 'user' + userId,
    permissionVersion: 1,
    permissions,
    defaultPermissions: permissions,
  })
}
afterEach(() => {
  disposeAssistant()
  clearCurrentUser()
  setPermissionEnforcement(false)
  vi.clearAllMocks()
})
test('助手使用权不能由项目覆盖或未登录模式获得', () => {
  clearCurrentUser()
  setPermissionEnforcement(false)
  expect(allowed()).toBe(false)
  expect(filterMenus(SIDEBAR_MENUS).some((m) => m.index === '/ai')).toBe(false)
  expect(isProjectPermission(ai)).toBe(false)
  login(5, ['rule:view', 'account:manage'])
  expect(allowed()).toBe(false)
  login(5, [ai])
  expect(allowed()).toBe(true)
  expect(filterMenus(SIDEBAR_MENUS).some((m) => m.index === '/ai')).toBe(true)
  expect(contextFor({ name: 'ModelDetail', params: { id: '6' }, path: '/model/6' })).toBe(null)
  expect(contextFor({ name: 'RuleDetail', params: { id: '6' }, path: '/rule/6' })).toBe(null)
})
test('授权助手仅提交真实对象和修订标识，账户切换清空上下文', async () => {
  login(2, [ai, 'rule:view'])
  const context = contextFor({
    name: 'DecisionFlow',
    params: { id: '18' },
    path: '/designer/flow/18',
    query: { sourceType: 'REVISION', sourceId: '125', projectId: '999' },
  })
  expect(context).toEqual({ type: 'RULE', id: '18', revisionId: '125' })
  const s = assistant()
  s.model = 'example'
  s.page = true
  s.text = '分析'
  s.files = [{ file: new File(['hello'], 'sample.txt'), name: 'sample.txt' }, { name: 'report.md' }]
  askAssistant.mockResolvedValue({ data: { answer: '真实回执', finish: 'completed', elapsedMs: 100 } })
  await send(s, context)
  const [payload, files] = askAssistant.mock.calls[0]
  expect(payload.context).toEqual(context)
  expect(payload.sftp).toEqual(['report.md'])
  expect(files[0].name).toBe('sample.txt')
  expect(s.messages[0].answer).toBe('真实回执')
  expect(s.messages[0].steps).toEqual(['读取已授权的规则', '扫描并解析 2 份附件', '获取 example 的回答'])
  login(3, [ai])
  expect(assistant().messages).toHaveLength(0)
  s.text = '不能重放'
  await send(s, context)
  expect(askAssistant).toHaveBeenCalledTimes(1)
})
test('首次打开和重复新建会话不显示空白记录，保留已发送的同名会话和附件草稿', async () => {
  login(2, [ai])
  const s = assistant()
  expect(listSessions(s)).toEqual([])
  s.text = '  \n '
  expect(listSessions(s, '新会话')).toEqual([])
  s.model = 'example'
  s.text = '新会话'
  const sentId = s.conversation
  askAssistant.mockResolvedValueOnce({ data: { answer: '回复', elapsedMs: 100 } })
  await send(s, null)
  closeConversation(s)
  closeConversation(s)
  expect(listSessions(s).map((row) => row.id)).toEqual([sentId])
  expect(listSessions(s, '新会话').map((row) => row.id)).toEqual([sentId])
  s.files = [{ name: '汇总.csv' }]
  closeConversation(s)
  expect(listSessions(s).map((row) => row.title)).toEqual(['新会话', '汇总.csv'])
})
test('流式正文跟随同一个会话，重试覆盖旧片段，只有最终回执生效，换模型不归档', async () => {
  login(2, [ai])
  const s = assistant()
  s.models = [{ key: 'one' }, { key: 'two', efforts: ['high'] }]
  s.model = 'one'
  s.text = '继续分析'
  const id = s.conversation
  let resolve
  const promise = new Promise((complete) => { resolve = complete })
  askAssistant.mockReturnValueOnce(promise)
  const pending = send(s, null)
  const delta = askAssistant.mock.calls[0][7]
  const trace = askAssistant.mock.calls[0][12]
  trace({ id: 'root-1', type: 'turn/start', label: '开始 Harness 轮次', status: 'running', offsetMs: 0 })
  expect(s.messages[0].trace).toHaveLength(1)
  expect(s.messages[0].status).toBe('正在执行 · 开始 Harness 轮次')
  delta('首段', true)
  delta('正文', false)
  expect(assistant().messages[0]).toMatchObject({ partial: '首段正文', pending: true })
  expect(listSessions(s).map((item) => item.id)).toEqual([id])
  changeModel(s, 'two')
  expect(s.model).toBe('one')
  delta('新尝试', true)
  expect(s.messages[0].partial).toBe('新尝试')
  resolve({ data: { answer: '核对后的回答', elapsedMs: 100 } })
  await pending
  delta('迟到的片段', false)
  s.text = '草稿'
  changeModel(s, 'two')
  expect(s.messages[0]).toMatchObject({ partial: '', answer: '核对后的回答', modelId: 'one', pending: false })
  expect(s.conversation).toBe(id)
  expect(s.archives).toHaveLength(0)
  expect(s.text).toBe('草稿')
  expect(s.effort).toBe('high')
  expect(stopChat).not.toHaveBeenCalled()
})
test('编辑问题从原位置建立版本分支，并保留每个版本之后的全部问答', async () => {
  login(2, [ai])
  const s = assistant()
  s.model = 'example'
  askAssistant
    .mockResolvedValueOnce({ data: { answer: '回答一', elapsedMs: 1 } })
    .mockResolvedValueOnce({ data: { answer: '回答二', elapsedMs: 1 } })
    .mockResolvedValueOnce({ data: { answer: '修改回答', elapsedMs: 1 } })
    .mockResolvedValueOnce({ data: { answer: '后续回答', elapsedMs: 1 } })
  s.text = '原问题'
  await send(s, null)
  const original = s.messages[0]
  s.text = '后续问题'
  await send(s, null)
  expect(s.messages.map((message) => message.text)).toEqual(['原问题', '后续问题'])

  s.text = '修改问题'
  await send(s, null, undefined, undefined, undefined, original)
  expect(s.messages.map((message) => message.text)).toEqual(['修改问题'])
  expect(messageVersionCount(original)).toBe(2)

  s.text = '修改后的后续问题'
  await send(s, null)
  expect(s.messages.map((message) => message.text)).toEqual(['修改问题', '修改后的后续问题'])
  expect(switchMessageVersion(s, original, 0)).toBe(true)
  expect(s.messages.map((message) => message.text)).toEqual(['原问题', '后续问题'])
  expect(switchMessageVersion(s, original, 1)).toBe(true)
  expect(s.messages.map((message) => message.text)).toEqual(['修改问题', '修改后的后续问题'])
})
test('恢复历史会话时重建版本树和每个版本的后续问答', async () => {
  login(2, [ai])
  const s = assistant()
  const first = 'a'.repeat(32)
  const oldTail = 'b'.repeat(32)
  const edited = 'c'.repeat(32)
  const newTail = 'd'.repeat(32)
  const versions = {
    visible: [edited, newTail],
    roots: [{
      rootId: first,
      current: {
        turnId: edited,
        versionIndex: 1,
        versions: [
          { message: { turnId: first }, tail: [{ turnId: oldTail }] },
          { message: { turnId: edited }, tail: [{ turnId: newTail }] },
        ],
      },
    }],
  }
  const entry = (turnId, text, answer, time, extra = {}) => ({
    conversation: 'persisted', turnId, text, answer, modelId: 'example', model: '示例', elapsedMs: 10, time,
    ...extra,
  })
  aiHistory.mockResolvedValueOnce({ data: [
    entry(first, '原问题', '旧回答', 1, { versions }),
    entry(oldTail, '旧后续', '旧后续回答', 2),
    entry(edited, '修改问题', '新回答', 3),
    entry(newTail, '新后续', '新后续回答', 4),
  ] })
  await loadHistory(s, () => true)
  switchConversation(s, 'persisted')
  expect(s.messages.map((message) => message.text)).toEqual(['修改问题', '新后续'])
  expect(messageVersionCount(s.messages[0])).toBe(2)
  expect(switchMessageVersion(s, s.messages[0], 0)).toBe(true)
  expect(s.messages.map((message) => message.text)).toEqual(['原问题', '旧后续'])
  expect(switchMessageVersion(s, s.messages[0], 1)).toBe(true)
  expect(s.messages.map((message) => message.text)).toEqual(['修改问题', '新后续'])
})
test('恢复多模型历史时选中最后一轮模型，各轮标记保持原样', async () => {
  login(3, [ai])
  const s = assistant()
  s.models = [{ key: 'one' }, { key: 'two', efforts: ['low', 'high'] }]
  const row = { conversation: 'same', text: '问题', answer: '结果', elapsedMs: 10 }
  aiHistory.mockResolvedValueOnce({ data: [
    { ...row, modelId: 'one', model: '甲', time: 1 },
    { ...row, modelId: 'two', model: '乙', time: 2, effort: 'high' },
  ] })
  await loadHistory(s, () => true)
  switchConversation(s, 'same')
  expect(s.model).toBe('two')
  expect(s.effort).toBe('high')
  expect(s.messages.map((m) => m.model)).toEqual(['甲', '乙 · 思考强度 高'])
})
test('打开历史和编辑草稿保持侧栏与搜索顺序，追问开始运行即置顶', async () => {
  login(2, [ai])
  const s = assistant()
  s.models = [{ key: 'example', efforts: [] }]
  const entry = (conversation, time) => ({
    conversation, time, text: '问题' + conversation, answer: '历史回答', modelId: 'example', elapsedMs: 100,
  })
  aiHistory.mockResolvedValueOnce({ data: [entry('a', 10), entry('b', 20), entry('c', 30)] })
  await loadHistory(s, () => true)
  const ids = (query) => listSessions(s, query).map((row) => row.id)
  const order = ['c', 'b', 'a']
  expect(ids('历史回答')).toEqual(order)
  switchConversation(s, 'a')
  expect(s.messages[0].text).toBe('问题a')
  expect(ids()).toEqual(order)
  s.text = '继续分析'
  switchConversation(s, 'b')
  expect(ids('历史回答')).toEqual(order)
  switchConversation(s, 'a')
  expect(s.text).toBe('继续分析')
  expect(ids()).toEqual(order)
  expect(askAssistant).not.toHaveBeenCalled()
  askAssistant.mockResolvedValueOnce({ data: { answer: '分析完成', elapsedMs: 100 } })
  const running = send(s, null)
  expect(s.messages.at(-1).pending).toBe(true)
  expect(ids()).toEqual(['a', 'c', 'b'])
  await running
  switchConversation(s, 'b')
  expect(ids('历史回答')).toEqual(['a', 'c', 'b'])
})
test('同一时间的历史记录和未发送的草稿反复切换不改变顺序', () => {
  login(2, [ai])
  const s = assistant()
  s.archives = ['a', 'b'].map((conversation) => ({ conversation, updated: 10, messages: [{ text: conversation }] }))
  s.text = '草稿一'
  closeConversation(s)
  s.text = '草稿二'
  const rows = () => listSessions(s).map(({ id, updated }) => ({ id, updated }))
  const before = rows()
  expect(before.map((row) => row.updated)).toEqual([10, 10, 0, 0])
  for (const { id } of before.toReversed()) {
    switchConversation(s, id)
    expect(rows()).toEqual(before)
  }
})
test('SFTP 附件按来源、项目及相对路径发送，工具确认后不能替换引用', async () => {
  login(7, [ai, 'builtin-sftp:download', 'sftp:view', 'sftp:download'])
  const s = assistant()
  s.text = '比对资料'
  s.model = 'example'
  const project = { source: 'ENGINE', projectId: '9007199254740993', path: '核对/月报.csv' }
  const external = { source: '42', projectId: null, path: '校验/清单.txt' }
  s.files = [{ name: '月报.csv', sftp: { ...project } }, { name: '清单.txt', sftp: external }]
  const verify = captureApproval(s, null)
  s.files[0].sftp.path = '其他/月报.csv'
  expect(() => verify(null)).toThrow('重新确认')
  s.files[0].sftp.path = project.path
  askAssistant.mockResolvedValue({ data: { answer: '已核对', elapsedMs: 100 } })
  await send(s, null)
  const [payload, files] = askAssistant.mock.calls[0]
  expect(payload.sftp).toEqual([project, external])
  expect(files).toEqual([])
  expect(s.files).toEqual([])
})
test('在引擎原画布中按稳定 ID 定位，修订变化或无权查看时停止', async () => {
  login(2, [ai, 'rule:view'])
  const view = {
    contentLoaded: true,
    viewRevision: { id: '5', lockVersion: 1 },
    graphDataForTools: () => ({ nodes: [], edges: [{ id: 'new' }, { id: 'edge-a' }] }),
    locateGraphElement: vi.fn(),
  }
  const route = { name: 'DecisionFlow', params: { id: '18' }, matched: [{ instances: { default: view } }] }
  const router = { currentRoute: { value: route } }
  const ref = { page: 'DecisionFlow', objectId: '18', revision: '5', lockVersion: 1, elementId: 'edge-a' }
  await locateReference(router, ref)
  expect(view.locateGraphElement).toHaveBeenCalledWith({ baseType: 'edge', elementId: 'edge-a' })
  view.viewRevision.lockVersion++
  await expect(locateReference(router, ref)).rejects.toThrow('修订已变化')
  login(2, [ai])
  await expect(locateReference(router, ref)).rejects.toThrow('原位置不可用')
  expect(view.locateGraphElement).toHaveBeenCalledTimes(1)
})
test('外部工具仅可使用确认时的目标、参数和文件，换账户后授权失效', () => {
  login(2, [ai])
  const s = assistant()
  s.tool = 'review'
  s.tools = [{ id: 'review', url: 'https://example.org/mcp', oauth: true }]
  s.files = [{ name: 'sample.md' }]
  const verify = captureApproval(s, null)
  expect(() => verify(null)).not.toThrow()
  s.tools[0].url = 'https://another.example.org/mcp'
  expect(() => verify(null)).toThrow('重新确认')
  const second = captureApproval(s, null)
  s.args = '{"id":12}'
  expect(() => second(null)).toThrow('重新确认')
  const third = captureApproval(s, null)
  s.files = [{ name: 'sample.md' }]
  expect(() => third(null)).toThrow('重新确认')
  const fourth = captureApproval(s, null)
  login(3, [ai])
  assistant()
  expect(() => fourth(null)).toThrow('重新确认')
})
test('快捷命令包含 DSH 计划、压缩和目标控制，禁止授予全盘权限', () => {
  const names = commands.map((c) => c[0])
  expect(names).toEqual(
    expect.arrayContaining(['/plan', '/plan off', '/goal', '/goal pause', '/compact', '/attach', '/sftp', '/mcp']),
  )
  expect(names).not.toContain('/permission danger-full-access')
})

function reviewSession() {
  login(2, [ai, 'approval:approve', 'approval:view'])
  const s = assistant()
  s.model = 'example'
  s.skill = 'builtin/review'
  s.builtins = [{ id: 'review', tools: ['prepare_review', 'approval_diff'] }]
  s.tools = ['prepare_review', 'approval_diff', 'prepare_rule'].map((name, i) => ({
    engine: true, id: 'engine:' + name, tool: name, mode: ['review', 'read', 'create'][i],
  }))
  s.text = '通过审批单 23'
  return s
}
function proposedReview(finish = 'completed') {
  return { data: {
    answer: '```tianshu-action\n{"tool":"prepare_review","arguments":{"id":"23","decision":"APPROVE","comment":"已核对"}}\n```',
    elapsedMs: 1, finish,
  } }
}
function autoReview() {
  const s = reviewSession()
  s.permissionMode = 'danger-full-access'
  mcpRequest.mockResolvedValue({ operation: 'prepare_review', mode: 'review', executed: false })
  reviewSnapshot.mockResolvedValue({ data: { id: '23', stamp: 'bound' } })
  return s
}
test('只有本技能中已启用的工具可执行，计划和只读模式禁止审批', async () => {
  const s = reviewSession()
  const modes = () => proposalTools(s, s.skill).map((t) => t.mode)
  expect(automatic(s)).toBe(false)
  expect(modes()).toEqual(['review', 'read'])
  s.permissionMode = 'read-only'
  expect(modes()).toEqual(['read'])
  s.permissionMode = 'danger-full-access'
  expect(automatic(s)).toBe(true)
  s.settings.disabledTools = ['engine:prepare_review']
  expect(modes()).toEqual(['read'])
  s.settings.disabledTools = []
  s.text = '/plan'
  s.skill = ''
  askAssistant.mockResolvedValueOnce({ data: { answer: '计划', elapsedMs: 1, finish: 'completed' } })
  await send(s, null)
  expect(automatic(s)).toBe(false)
  s.skill = 'builtin/review'
  expect(modes()).toEqual(['read'])
  closeConversation(s)
  expect(s.permissionMode).toBe('workspace-write')
  expect(s.planning).toBe(false)
})
test('完全访问遇到审批快照变化时终止，不能写入或自动重新预览', async () => {
  const s = autoReview()
  askAssistant.mockResolvedValueOnce(proposedReview())
  reviewSnapshot.mockResolvedValueOnce({ data: { id: '23', stamp: 'before' } })
  await send(s, null)
  expect(s.messages[0].engineAction.error).toContain('重新预览')
  expect(decideReview).not.toHaveBeenCalled()
  expect(askAssistant).toHaveBeenCalledTimes(1)
})
test('完全访问仅接受完成的回答，提交后回执丢失不能自动重试', async () => {
  const s = autoReview()
  askAssistant.mockResolvedValueOnce(proposedReview('aborted'))
  await send(s, null)
  expect(s.messages[0].engineAction).toBeUndefined()
  expect(mcpRequest).not.toHaveBeenCalled()
  s.text = '通过审批单 23'
  s.skill = 'builtin/review'
  askAssistant.mockResolvedValueOnce(proposedReview())
  decideReview.mockRejectedValueOnce(Error('断开'))
  await send(s, null)
  expect(s.messages[1].engineAction).toMatchObject({ started: true, status: '执行状态需核对' })
  expect(decideReview).toHaveBeenCalledTimes(1)
  expect(askAssistant).toHaveBeenCalledTimes(2)
})
test('完全访问下模型重复相同审批决定时保留首次回执且仅提交一次', async () => {
  const s = autoReview()
  askAssistant.mockResolvedValueOnce(proposedReview()).mockResolvedValueOnce(proposedReview())
  decideReview.mockResolvedValueOnce({ data: { id: '23', state: 'APPROVED' } })
  await send(s, null)
  expect(s.messages[0].engineAction.result.state).toBe('APPROVED')
  expect(s.messages[1].engineAction.error).toContain('重复')
  expect(decideReview).toHaveBeenCalledTimes(1)
  expect(mcpRequest).toHaveBeenCalledTimes(1)
})

test('完全访问提交前收回工具时中断，不能沿用先前授权', async () => {
  const s = autoReview()
  askAssistant.mockResolvedValueOnce(proposedReview())
  reviewSnapshot.mockResolvedValueOnce({ data: { id: '23', stamp: 'bound' } })
    .mockImplementationOnce(async () => {
      s.settings.disabledTools.push('engine:prepare_review')
      return { data: { id: '23', stamp: 'bound' } }
    })
  await send(s, null)
  expect(reviewSnapshot).toHaveBeenCalledTimes(2)
  expect(s.messages[0].engineAction.error).toContain('授权已变化')
  expect(decideReview).not.toHaveBeenCalled()
  expect(askAssistant).toHaveBeenCalledTimes(1)
})
