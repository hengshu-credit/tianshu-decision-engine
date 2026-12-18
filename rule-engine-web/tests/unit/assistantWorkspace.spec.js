import { setCurrentUser, clearCurrentUser, setPermissionEnforcement } from '@/security/permissionState'
import { generatedFiles, historyFiles, safeFilename, canAttach } from '@/assistant/conversationFiles'
import { browserOrigins, workspaceProposal, workspaceTask } from '@/assistant/workspaceTools'
import { assistant, disposeAssistant, executeWorkspace, prepareWorkspace, send } from '@/assistant/session'
import { askAssistant, runWorkspace } from '@/api/assistant'

vi.mock('@/api/assistant', () => ({ askAssistant: vi.fn(), runWorkspace: vi.fn() }))

function configure() {
  setPermissionEnforcement(true)
  setCurrentUser({ userId: 7, username: 'test', permissionVersion: 1, permissions: ['account:ai-use'] })
  const s = assistant()
  s.workspace = { terminal: true, browserOrigins: ['https://example.org'] }
  s.model = 'sample'
  return s
}
afterEach(() => {
  disposeAssistant()
  clearCurrentUser()
  setPermissionEnforcement(false)
  vi.clearAllMocks()
})

test('自定义后缀、无扩展名和二进制原件可下载，上传解析范围独立，历史不保存二进制', async () => {
  const delivery = { kind: 'BINARY', name: '结果.zzz', data: 'AAH/', size: 3, status: 'SAVED', savedName: '结果.zzz' }
  const files = generatedFiles('```file:工具.py\nprint(1)\n```\n```file:Makefile\nall:\n```', [delivery])
  expect(files.map((f) => f.name)).toEqual(['工具.py', 'Makefile', '结果.zzz'])
  expect(await files[0].file.text()).toBe('print(1)')
  expect(canAttach(files[0].name)).toBe(false)
  expect([...new Uint8Array(await files[2].file.arrayBuffer())]).toEqual([0, 1, 255])
  expect(files[2].binary).toBe(true)
  const restored = historyFiles({ answer: '文件', deliveries: [{ ...delivery, data: undefined }] })
  expect(restored[0].sftp.path).toBe('ai/结果.zzz')
  expect(restored[0].file).toBeUndefined()
  expect(generatedFiles('', [{ ...delivery, data: 'invalid' }])).toEqual([])
  for (const name of ['../file', 'nul.txt', 'foo.', 'c:bad', 'dir\\cmd', 'bad\u202ex']) expect(safeFilename(name)).toBe(false)
})

test('不同来源、重复提案、只读、计划及缺少部署授权时不执行', () => {
  const s = configure()
  const proposal = '```tianshu-browser\n{"url":"https://example.org/"}\n```'
  expect(workspaceProposal(s, 'browser', proposal).task.steps).toEqual([])
  expect(workspaceProposal(s, 'terminal', proposal)).toBeNull()
  expect(workspaceProposal(s, 'browser', proposal + '\n' + proposal)).toBeNull()
  expect(() => workspaceTask(s, 'browser', { url: 'https://example.org.evil' })).toThrow()
  s.planning = true
  expect(workspaceProposal(s, 'browser', proposal)).toBeNull()
  s.planning = false
  s.permissionMode = 'read-only'
  expect(() => prepareWorkspace(s, 'terminal', 'pwd')).toThrow()
  s.permissionMode = 'danger-full-access'
  s.workspace.terminal = false
  expect(() => prepareWorkspace(s, 'terminal', 'pwd')).toThrow()
  expect(runWorkspace).not.toHaveBeenCalled()
})

test('工作区写入须确认，完全访问只执行明确选中的完整提案一次', async () => {
  const s = configure()
  askAssistant.mockResolvedValue({ data: { answer: '```tianshu-terminal\n{"command":"pwd"}\n```', finish: 'completed' } })
  runWorkspace.mockResolvedValue({ data: { exitCode: 0, stdout: '/tmp' } })
  s.text = '测试'
  s.workspaceTool = 'terminal'
  await send(s)
  const item = s.messages[0]
  expect(askAssistant.mock.calls[0][9]).toBe('terminal')
  expect(runWorkspace).not.toHaveBeenCalled()
  expect(s.workspaceTool).toBe('')
  await executeWorkspace(s, item)
  await executeWorkspace(s, item)
  expect(runWorkspace).toHaveBeenCalledTimes(1)
  expect(item.workspaceAction.result.stdout).toBe('/tmp')
  s.workspace.auto = false
  s.permissionMode = 'danger-full-access'
  for (const [tool, finish] of [['', 'completed'], ['terminal', 'cancelled'], ['terminal', 'completed']]) {
    s.text = '重试'
    s.workspaceTool = tool
    askAssistant.mockResolvedValueOnce({ data: { answer: '```tianshu-terminal\n{"command":"echo ok"}\n```', finish } })
    await send(s)
  }
  expect(runWorkspace).toHaveBeenCalledTimes(2)
  expect(runWorkspace.mock.calls[1][0]).toEqual({
    conversation: s.conversation, permissionMode: 'danger-full-access', command: 'echo ok', kind: 'terminal', networkAccess: false,
  })
})

test('完全访问模式自动选择服务器浏览器并把回执交回模型继续理解', async () => {
  const s = configure()
  s.permissionMode = 'danger-full-access'
  s.workspaceTool = ''
  const fence = String.fromCharCode(96).repeat(3)
  askAssistant
    .mockResolvedValueOnce({
      data: {
        answer: '正在修改页面\n' + fence + 'tianshu-browser\n' +
          '{"url":"https://example.org/","steps":[{"action":"fill","selector":"#title","value":"已更新"},{"action":"click","selector":"button.save"}]}\n' +
          fence,
        finish: 'completed',
      },
    })
    .mockResolvedValueOnce({ data: { answer: '页面已修改并完成核对。', finish: 'completed' } })
  runWorkspace.mockResolvedValueOnce({
    data: { title: '示例', url: 'https://example.org/', text: '已更新', requests: 3, blocked: 0, screenshot: '' },
  })
  s.text = '打开页面并更新标题'
  await send(s)
  expect(askAssistant.mock.calls[0][9]).toBe('auto')
  expect(runWorkspace).toHaveBeenCalledTimes(1)
  expect(askAssistant).toHaveBeenCalledTimes(2)
  expect(askAssistant.mock.calls[1][4]).toContain('已更新')
  expect(s.messages).toHaveLength(2)
  expect(s.messages.at(-1).answer).toContain('页面已修改')
})

test('外网开关只扩大到服务端登记的外部来源，关闭时仍可读取本机来源', () => {
  const s = configure()
  s.workspace = {
    terminal: false,
    browserOrigins: ['http://localhost:8080', 'https://example.org'],
    localBrowserOrigins: ['http://localhost:8080'],
    externalBrowserOrigins: ['https://example.org'],
    externalNetwork: true,
  }
  expect(browserOrigins(s)).toEqual(['http://localhost:8080'])
  expect(workspaceProposal(s, 'browser', '```tianshu-browser\n{"url":"http://localhost:8080"}\n```')).not.toBeNull()
  expect(workspaceProposal(s, 'browser', '```tianshu-browser\n{"url":"https://example.org"}\n```')).toBeNull()
  s.networkAccess = true
  expect(browserOrigins(s)).toEqual(s.workspace.browserOrigins)
  expect(workspaceProposal(s, 'browser', '```tianshu-browser\n{"url":"https://example.org"}\n```')).not.toBeNull()
})
