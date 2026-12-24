import { executeTransferTask } from '@/api/transferTask'
import { getFile } from '@/api/sftpFiles'
import { migration, planSet, resumeImport } from '@/assistant/engineTransfer'
import { runNativeAction } from '@/assistant/nativeActions'
import { mcpRequest } from '@/assistant/mcp'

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
vi.mock('@/api/transferTask', () => ({
  startActivity: () => ({ controller: new AbortController() }),
  executeTransferTask: vi.fn(),
}))
vi.mock('@/api/sftpFiles', () => ({ getFile: vi.fn() }))
vi.mock('@/assistant/mcp', () => ({ mcpRequest: vi.fn(), engineService: {} }))

const project = (code, name) => ({
  code, resources: 3, installationBound: true,
  reviewRows: [
    { member: code, key: 'PROJECT:1', resourceCode: code, resourceName: name, resourceType: 'PROJECT' },
    { member: code, key: 'VARIABLE:4', resourceType: 'VARIABLE', builtIn: true, targetId: '12' },
    { member: code, key: 'RULE:8', resourceType: 'RULE', resourceCode: 'Keep_Case', sourceLatest: true },
  ],
})
const report = () => ({ digest: 'sealed', ready: true, projects: [project('Alpha', '授信'), project('Beta', '上游')] })
const original = () => new File(['fixture'], 'two.project-set.zip')
const answer = data => executeTransferTask.mockResolvedValueOnce({ data })
beforeEach(() => {
  getFile.mockReset()
  executeTransferTask.mockReset()
  mcpRequest.mockReset()
})

test('合集使用同一份个人原件预检和送审，按成员区分同号引用并保留原项目名', async () => {
  getFile.mockResolvedValue({ data: new Blob(['archive']) })
  answer({ ...report(), digest: 'initial' })
  answer(report())
  answer({ planId: '12', approvalRequestId: '38', planStatus: 'PENDING', digest: 'archive' })
  const signal = new AbortController().signal
  const prepared = await migration({ packagePath: '/ai/文件/two.project-set.zip', delivery: 'PUBLISH' }, null, signal)
  expect(getFile).toHaveBeenCalledWith({ source: 'ENGINE' }, 'ai/文件/two.project-set.zip', false, signal)
  expect(prepared.preview).toMatchObject({ submitAllowed: true, selected: 6, publish: 4, reuse: 2 })
  const mark = vi.fn()
  const result = await prepared.commit(mark)
  expect(mark).toHaveBeenCalledOnce()
  expect(result.data).toMatchObject({ planId: '12', approvalRequestId: '38', planStatus: 'PENDING',
    confirmationDigest: 'sealed', packageDigest: 'archive', skipTestCases: false })
  expect(result.data).not.toHaveProperty('digest')
  const calls = executeTransferTask.mock.calls
  expect(calls.map(([task]) => task.operation)).toEqual(['SET_PREVIEW', 'SET_PREVIEW', 'SET_PLAN_SUBMIT'])
  expect(new Set(calls.map(([, file]) => file)).size).toBe(1)
  const { options, digest } = calls[2][0]
  expect(digest).toBe('sealed')
  expect(options.skipTestCases).toBe(false)
  expect(options).not.toHaveProperty('updateFunctions')
  expect(options).not.toHaveProperty('setOverwriteSelections')
  expect(options.decisions.rows.filter(row => row.key === 'RULE:8')).toMatchObject([
    { targetVersion: null, latest: true }, { targetVersion: null, latest: true },
  ])
  expect(options.decisions.projects).toEqual({
    Alpha: { mode: 'NEW', code: 'Alpha', name: '授信' }, Beta: { mode: 'NEW', code: 'Beta', name: '上游' },
  })
  expect(options.decisions.rows.filter(r => r.key === 'RULE:8').map(r => [r.member, r.action, r.targetCode]))
    .toEqual([['Alpha', 'NEW_VERSION', 'Keep_Case'], ['Beta', 'NEW_VERSION', 'Keep_Case']])
})

test.each(['../two.zip', 'ai/../two.zip', '/ai//two.zip', 'ai/a%2Fb.zip', 'ai/a\\b.zip',
  'D:/two.zip', 'https://x/ai/two.zip', 'ai/raw.txt', '/@project-5/two.zip'])('禁止读取工作区以外或无效的迁移引用 %s', async packagePath => {
  await expect(migration({ packagePath })).rejects.toThrow('个人 ai/')
  expect(getFile).not.toHaveBeenCalled()
  expect(executeTransferTask).not.toHaveBeenCalled()
})

test('原生会话仅预检时无提交动作，模型也不接收文件内容', async () => {
  const args = { packagePath: 'ai/two.project-set.zip', previewOnly: true }
  const action = { tool: 'prepare_import', mode: 'import', arguments: args }
  mcpRequest.mockResolvedValue({ ...action, operation: action.tool, executed: false })
  getFile.mockResolvedValue({ data: new Blob(['private-fixture']) })
  answer(report())
  answer(report())
  const result = await runNativeAction(action, () => {}, new AbortController().signal)
  expect(result.data).toMatchObject({ submitAllowed: false, submitted: false, selected: 6, issues: [] })
  expect(JSON.stringify(result)).not.toContain('private-fixture')
  expect(executeTransferTask.mock.calls.map(([task]) => task.operation)).toEqual(['SET_PREVIEW','SET_PREVIEW'])
})

test.each([
  { overwriteCandidates: [{}] }, { missingPythonEnvironments: ['缺少环境'] }, { skippedResources: [{}] },
  { resources: 4 }, { problems: [{ message: '权限已变化' }] }, { associations: [{ resolved: false }] },
])('遇到不完整清单、覆盖、未绑定、跳过或预检问题时禁止提交 %o', async problem => {
  const first = report()
  Object.assign(first.projects[0], problem)
  answer(first)
  const prepared = await migration({}, original())
  expect(prepared.preview.submitAllowed).toBe(false)
  await expect(prepared.commit(vi.fn())).rejects.toThrow('预检未通过')
  expect(executeTransferTask).toHaveBeenCalledOnce()
})

test('外部凭据未绑定时禁止发布，不能把另一个成员的确认结果带到本项目', () => {
  const first = report()
  const group = first.projects[0]
  group.reviewRows[2].resourceType = 'SFTP'
  group.installationBound = false
  expect(planSet(first, 'PUBLISH').issues[0].reason).toContain('凭据绑定')
  expect(planSet(first, 'DRAFT').issues).toEqual([])
  group.reviewRows[2].member = 'Beta'
  expect(() => planSet(first, 'DRAFT')).toThrow('归属不一致')
})

test('复核须比较资源标识，不能仅比较成员数量。单包还须比较两轮摘要', async () => {
  const changed = report()
  changed.projects[0].reviewRows[2].key = 'RULE:7'
  answer(report())
  answer(changed)
  await expect(migration({}, original())).rejects.toThrow('重新预览')
  const single = { packageDigest: 'digest', resources: [{ key: 'RULE:1', resourceType: 'RULE', resourceCode: 'X' }] }
  answer(single)
  answer({ ...single, packageDigest: 'changed' })
  await expect(migration({ projectCode: 'Keep', projectName: '新项目' }, new File(['zip'], 'single.zip')))
    .rejects.toThrow('重新预览')
  expect(executeTransferTask.mock.calls.map(([task]) => task.operation)).toEqual(['SET_PREVIEW','SET_PREVIEW','PREVIEW','PREVIEW'])
})

test('分开预检与送审时保留上次确认依据，摘要变化后不能送审', async () => {
  answer(report())
  answer(report())
  const plan = await migration({ confirmationDigest: 'prior' }, original())
  expect(plan.preview.submitAllowed).toBe(false)
  expect(plan.preview.issues.at(-1)).toContain('上次确认')
  await expect(plan.commit(vi.fn())).rejects.toThrow('预检未通过')
  expect(executeTransferTask).toHaveBeenCalledTimes(2)
})

test('恢复必须有失败标识和修复依据，过期会话在发出请求前停止', async () => {
  const args = { planId: '88', failureStamp: 'fresh', reason: '授权文件已补齐' }
  expect(() => resumeImport({ ...args, failureStamp: '' })).toThrow('原计划')
  expect(() => resumeImport({ ...args, reason: ' ' })).toThrow('修复依据')
  expect(() => resumeImport(args).commit(() => { throw Error('权限已变化') })).toThrow('权限已变化')
})
