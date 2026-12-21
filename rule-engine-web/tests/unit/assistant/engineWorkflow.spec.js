import request from '@/api/request'
import { ElMessageBox } from 'element-plus'
import { clearCurrentUser, setCurrentUser, setPermissionEnforcement } from '@/security/permissionState'
import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { parseExactJson } from '@/utils/exactJson'
import { inspectNative, prepareNative, restoreEngineChange, summaryOnly, testEvidence } from '@/assistant/engineActions'
import { buildOfflineRows, prepareTest } from '@/assistant/engineTestRuns'
import { canUseTool } from '@/assistant/engineGuide'
import book from '../../../../rule-engine-server/src/main/resources/ai/engine.json'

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
const run = '00000001-f16c-4848-8e1b-f8897872fe3a'
const approval = '00000002-f16c-4848-8e1b-f8897872fe3a'
const data = value => ({ data: value })
const guard = () => {}
const allow = permissions => {
  setPermissionEnforcement(true)
  setCurrentUser({ userId: 6, permissionVersion: 1, permissions: ['account:ai-use', ...permissions],
    projectAccessMode: 'SELECTED', projectIds: ['9'], globalAccessible: false })
}
beforeEach(() => request.mockClear())
afterEach(() => {
  clearCurrentUser()
  setPermissionEnforcement(false)
})

test('可见菜单、地址和技能与工作台一致，项目例外不泄漏其他资源', async () => {
  const all = await inspectNative('inspect_navigation', {})
  expect(all.pages.map(r => r.path)).toEqual(SIDEBAR_MENUS.filter(m => m.index !== '/ai' && m.index !== '/system/settings').map(m => m.index))
  for (const row of all.pages) {
    expect(new URL(row.url).hash).toBe('#' + row.path)
    expect(book.skills.some(s => s.id === row.skill)).toBe(true)
  }
  allow(['database:view'])
  expect((await inspectNative('inspect_navigation', { keyword: '数据库', projectId: '9' })).pages[0].path).toBe('/database')
  expect((await inspectNative('inspect_navigation', { keyword: '数据库', projectId: '4' })).pages).toEqual([])
  await expect(inspectNative('inspect_resources', { resourceType: 'FUNCTION', projectId: '9' })).rejects.toThrow('查看权限')
  expect(request).not.toHaveBeenCalled()
})

test.each([
  ['PROJECT', 'keyword'], ['RULE', 'keyword'], ['VARIABLE', 'keyword'], ['CONSTANT', 'keyword'],
  ['DATA_OBJECT', 'objectCode'], ['FIELD_VALIDATION', 'keyword'], ['LIST_LIBRARY', 'keyword'],
  ['MODEL', 'modelName'], ['FUNCTION', 'funcLabel'], ['EXPERIMENT', 'keyword'], ['DATABASE', 'datasourceName'],
  ['SFTP', 'datasourceName'], ['EXTERNAL_DATASOURCE', 'datasourceName'], ['EXTERNAL_API', 'apiName'],
  ['BILLING_CONFIG', 'billingCode'],
])('候选清单 %s 传原生检索条件并只公开白名单字段', async (resourceType, field) => {
  request.mockResolvedValueOnce(data({ records: [{ id: '9223372036854775806', password: 'unpublished', host: 'internal' }], total: 29 }))
  const result = await inspectNative('inspect_resources', { resourceType, keyword: 'Risk_v2', page: 2 })
  expect(result).toEqual({ records: [{ id: '9223372036854775806' }], total: 29, page: 2 })
  const args = request.mock.calls[0]
  expect((args[1] || args[0]).params).toMatchObject({ pageNum: 2, pageSize: 20, [field]: 'Risk_v2' })
  if (resourceType === 'CONSTANT') expect(args[0].params.varSource).toBe('CONSTANT')
})

test('账户授权不可经助手、历史复原或只读模式变更，预检有持久化副作用', async () => {
  const state = { permissionMode: 'read-only', settings: { builtinMcp: true, disabledTools: [] } }
  for (const key of ['inspect_preflight', 'inspect_rule_check', 'prepare_live', 'prepare_offline_row', 'prepare_review']) {
    const tool = book.tools.find(t => t.name === key)
    expect(canUseTool(state, { ...tool, engine: true })).toBe(false)
  }
  expect(book.tools.some(t => t.name === 'prepare_permissions')).toBe(false)
  await expect(prepareNative('prepare_permissions', { accountId: '7', overrides: {} })).rejects.toThrow()
  await expect(restoreEngineChange({ undo: { kind: 'permissions', accountId: '7', snapshot: {} } })).rejects.toThrow()
  expect(request).not.toHaveBeenCalled()
})

test.each([['variable','INPUT'],['constant','CONSTANT']])('%s 新建和修改调用正确的写接口，既有草稿摘要不可替换', async (kind, varSource) => {
  const args = { projectId: '9', changes: { varCode: 'Risk_v2', varLabel: '风险', varType: 'STRING' } }
  const plan = await prepareNative('prepare_' + kind, args)
  expect(request).not.toHaveBeenCalled()
  await plan.commit(guard)
  const [url, body] = request.mock.calls[0]
  expect(url).toBe('/rule/governance/drafts')
  expect(body).toMatchObject({ action: 'CREATE', resourceType: 'VARIABLE', projectId: '9' })
  expect(JSON.parse(body.snapshotJson)).toMatchObject({ ...args.changes, varSource })
  const before = { ...args.changes, id: '16', projectId: '9', varSource }
  request.mockClear()
  for (let i = 0; i < 2; i++) request.mockResolvedValueOnce(data(null)).mockResolvedValueOnce(data(before))
  await (await prepareNative('prepare_' + kind, { id: '16', changes: { varLabel: '风险级别' } })).commit(guard)
  expect(request.mock.calls[1][0].url).toBe('/rule/variable/16')
  expect(request.mock.calls[4][1]).toMatchObject({ action: 'UPDATE', resourceId: '16' })
  request.mockClear()
  for (const snapshotDigest of ['original', 'stale'])
    request.mockResolvedValueOnce(data({ id: '99', snapshotDigest, draftSnapshotJson: JSON.stringify(before) }))
  const change = await prepareNative('prepare_' + kind, { id: '16', changes: { varLabel: '另一名称' } })
  await expect(change.commit(guard)).rejects.toThrow('重新预览')
  expect(request).toHaveBeenCalledTimes(2)
})

test('脚本引用按数字主键原精度保存，新建 SFTP 保留所属项目', async () => {
  for (let i = 0; i < 2; i++) request.mockResolvedValueOnce(data({ id: '7', projectId: '9', modelType: 'SCRIPT' }))
    .mockResolvedValueOnce(data([]))
  const draft = await prepareNative('prepare_initial_design', { ruleId: '7', modelJson: { script: 'return x;',
    scriptVarRefs: [{ refCode: 'x', refType: 'VARIABLE', varId: '9223372036854775806' }] } })
  await draft.commit(guard)
  expect(request.mock.calls[4][0].data.modelJson).toContain('"varId":9223372036854775806')
  const sftp = await prepareNative('prepare_sftp', { projectId: '9', changes: { datasourceCode: 'Store_A', datasourceName: '文件', host: 'example.invalid', username: 'reader', port: 22 } })
  await sftp.commit(guard)
  expect(JSON.parse(request.mock.calls.at(-1)[1].snapshotJson)).toMatchObject({ scope: 'PROJECT', projectId: '9' })
})

test('边界批次保留嵌套、空值、缺失与原字段名，每一行使用独立追踪号', () => {
  const schema = { inputs: [{ scriptName: 'A.Score' }, { scriptName: 'flag' }], sampleParams: { A: { Score: 3 }, flag: false } }
  const { rows } = buildOfflineRows({ boundary: { field: 'A.Score', values: [0,1,2,null], includeMissing: true } }, schema)
  expect(rows.map(r => r.A)).toEqual([{ Score: 0 }, { Score: 1 }, { Score: 2 }, { Score: null }, {}])
  expect(rows.every(r => r.flag === false)).toBe(true)
  expect(new Set(rows.map(r => r.trace_id)).size).toBe(5)
  expect(schema.sampleParams.A.Score).toBe(3)
  expect(buildOfflineRows({ rows: [{}] },schema).rows[0]).not.toHaveProperty('flag')
  expect(() => buildOfflineRows({ rows: [{ trace_id: 'X' }, { trace_id: 'X' }] }, schema)).toThrow('重复')
  expect(() => buildOfflineRows({ rows: [{ a: 1 }] }, schema)).toThrow('未声明')
})

test('批次逐行取证，后页订单、未执行、零耗时、失败和未采集追踪分开', async () => {
  const record = { id: run, rowCount: 21, mode: 'PRODUCTION', status: 'INTERRUPTED', batch: true,
    results: Array.from({ length: 21 },(_, i) => ({ success: i < 20, result: false, executeTimeMs: 0 })),
    rowMeta: Array.from({ length: 21 },(_, i) => ({ rowNo: i + 1, status: i === 20 ? 'QUEUED' : 'SUCCEEDED' })) }
  expect(testEvidence(record).nextPage).toBe(2)
  expect(testEvidence(record, { page: 2 }).orders[0]).toMatchObject({ rowNo: 21, status: 'QUEUED', success: undefined, result: undefined })
  request.mockResolvedValueOnce(data(record)).mockResolvedValueOnce(data({ rowNo: 2, traceInfo: '[{"events":[{"type":"API","status":"TIMEOUT","durationMs":8}]}]' }))
  const order = await inspectNative('inspect_test', { id: run, rowNo: 2 })
  expect(request.mock.calls[1][0].url).toBe('/rule/test-runs/' + run + '/rows/2/trace')
  expect(order).toMatchObject({ rowNo: 2, result: false, executeTimeMs: 0, analysis: { firstError: { type: 'API' } } })
  expect(testEvidence(record, { rowNo: 3 }).analysis).toBeUndefined()
  expect(summaryOnly({ password: 'never', phone: 'never' })).toEqual({})
})

test('生产联调必须确认，取消不发请求，使用原审批精度和单行参数', async () => {
  const proof = { id: run, mode: 'OFFLINE', status: 'COMPLETED', batch: true, rowCount: 1, summary: { success: 1 }, request: { rows: [{}] } }
  const approved = { id: approval, mode: 'PRODUCTION', status: 'APPROVED', batch: false,
    request: { rows: [parseExactJson('{"amount":0.123456789012345678}')] } }
  request.mockResolvedValueOnce(data(proof)).mockResolvedValueOnce(data(approved))
  const plan = await prepareTest('live', { offlineRunId: run, rowNo: 1, id: approval })
  const confirm = vi.spyOn(ElMessageBox, 'confirm')
  try {
    confirm.mockRejectedValueOnce('cancel')
    await expect(plan.commit(guard)).rejects.toBe('cancel')
    expect(request).toHaveBeenCalledTimes(2)
    confirm.mockResolvedValueOnce('confirm')
    await plan.commit(guard)
    const call = request.mock.calls.at(-1)[0]
    expect(call.url).toBe('/rule/ai/tests/execute')
    expect(call.data).toContain('"amount":0.123456789012345678')
    expect(JSON.parse(call.data)).toMatchObject({ approvalId: approval, offlineRunId: run, confirmed: true, rowNo: 1 })
  } finally { confirm.mockRestore() }
})

test('数据库按详情页规则构造地址，拒绝缺失的目标和潜藏的连接参数', async () => {
  const changes = { datasourceCode: 'Db1', datasourceName: '只读库', dbType: 'MYSQL', port: 3306,
    host: 'db.example.invalid', databaseName: 'Risk_DB' }
  const plan = await prepareNative('prepare_database', { projectId: '9', changes })
  await plan.commit(guard)
  expect(JSON.parse(request.mock.calls[0][1].snapshotJson).jdbcUrl).toBe('jdbc:mysql://db.example.invalid:3306/Risk_DB')
  for (const host of ['', 'dummy/path', 'host?user=other'])
    await expect(prepareNative('prepare_database', { projectId: '9', changes: { ...changes, host } })).rejects.toThrow()
  expect(request).toHaveBeenCalledTimes(1)
})

test('分流绑定按真实规则 ID 解析，提交前再次核实，不能依靠调用方给的编码', async () => {
  const group = { groupName: '冠军', groupType: 'CHAMPION', groupCode: 'champion', ruleId: '8', trafficRatio: 100 }
  const args = { projectId: '9', changes: { groups: [group] } }
  request.mockResolvedValueOnce(data({ id: '8', ruleCode: 'Risk_V1' }))
    .mockResolvedValueOnce(data({ id: '8', ruleCode: 'Risk_V2' }))
  const plan = await prepareNative('prepare_experiment', args)
  expect(plan.preview.changes[0].after[0]).toMatchObject({ ruleId: '8', ruleCode: 'Risk_V1' })
  await expect(plan.commit(guard)).rejects.toThrow('规则编码')
  expect(request).toHaveBeenCalledTimes(2)
})

test('修改对象字段按 ID 合并，不丢失其他字段、字段选项与未改设置', async () => {
  const content = { id: '42', projectId: '9', fields: [
    { id: '51', varCode: 'Age', varLabel: '原值', options: [{ code: 'v' }] }, { id: '52', varCode: 'Name' },
  ] }
  const draft = { id: '7', snapshotDigest: 'original', draftSnapshotJson: JSON.stringify(content) }
  request.mockResolvedValueOnce(data(draft)).mockResolvedValueOnce(data(draft))
  const plan = await prepareNative('prepare_object', { id: '42', changes: { fields: [{ id: '51', varLabel: '年龄' }] } })
  await plan.commit(guard)
  const [url, payload] = request.mock.calls[2]
  expect(url).toBe('/rule/governance/requests/7/draft')
  expect(payload.expectedSnapshotDigest).toBe('original')
  expect(JSON.parse(payload.snapshotJson).fields).toEqual([{ ...content.fields[0], varLabel: '年龄' }, content.fields[1]])
})

test('试算失败与仅完成任务不混同，分流实验批次不发送规则修订或生产授权', async () => {
  const schema = { executionIdentity: { sourceType: 'LATEST' }, inputs: [{scriptName:'__route_random'}] }
  request.mockResolvedValueOnce(data({ id: '8', projectId: '9' }))
    .mockResolvedValueOnce(data(schema)).mockResolvedValueOnce(data(schema))
  await (await prepareTest('offline', { experimentId: '8', rows: [{ __route_random: 0 }, { __route_random: 99.99 }] })).commit(guard)
  const requestCall = request.mock.calls.at(-1)[0]
  const body = JSON.parse(requestCall.data)
  expect(requestCall.url).toBe('/rule/test-runs/execute')
  expect(body.request).toMatchObject({mode:'OFFLINE',targetType:'EXPERIMENT',targetId:'8',batch:true})
  expect(body.request.executionSource).toBeUndefined()
  expect(body.approvalId).toBeUndefined()
  const receipt = testEvidence({mode:'OFFLINE',status:'COMPLETED',results:[{success:false,errorMessage:'校验失败'}]})
  expect(receipt).toMatchObject({status:'COMPLETED',success:false,error:'校验失败'})
})

test('外数工作草稿保留 V2 执行策略，预览不发外呼或返回鉴权信息', async () => {
  const before = { id: '1', datasourceId: '9', executionConfig: JSON.stringify({
    version: 2, requestFields: [], retryBranches: [], samples: [{ amount: 100 }],
  }) }
  const draft = { id: '19', snapshotDigest: 'old', draftSnapshotJson: JSON.stringify(before) }
  const fields = [{ id: 'A', location: 'JSON', path: 'age', value: 18 }]
  request.mockResolvedValueOnce(data(draft)).mockResolvedValueOnce(data({projectId: '9'})).mockResolvedValueOnce(data(draft))
  const update = await prepareNative('prepare_api', { id: '1', changes: { executionConfig: { requestFields: fields } } })
  await update.commit(guard)
  const [url, payload] = request.mock.calls.at(-1)
  expect(url).toBe('/rule/governance/requests/19/draft')
  expect(JSON.parse(JSON.parse(payload.snapshotJson).executionConfig)).toMatchObject({
    version: 2, requestFields: fields, samples: [{ amount: 100 }],
  })
  request.mockResolvedValueOnce(data(draft)).mockResolvedValueOnce(data({ projectId: '9' }))
    .mockResolvedValueOnce(data({ networkCalled: false, body: { age: 18, secret: 'private' }, headers: { Authorization: 'private' } }))
  const preview = await inspectNative('inspect_api_preview', { id: '1' })
  expect(request.mock.calls.at(-1)[0].url).toBe('/rule/datasource/api-config/1/request-preview')
  expect(preview).toMatchObject({ networkCalled: false, body: { age: 18 } })
  expect(JSON.stringify(preview)).not.toContain('private')
  request.mockResolvedValueOnce(data(draft)).mockResolvedValueOnce(data({projectId: '9'}))
  await expect(prepareNative('prepare_api', {id:'1',changes:{executionConfig:{requestFields:[...fields,...fields]}}}))
    .rejects.toThrow('重复')
})

test('试算与预检必须保留各自动作的权限语义', () => {
  const modes = Object.fromEntries(book.tools.map(t => [t.name, t.mode]))
  expect(modes).toMatchObject({ prepare_model_trial: 'trial', prepare_live: 'live', inspect_test: 'inspect',
    prepare_offline: 'test', inspect_rule_check: 'check', inspect_api_preview: 'inspect' })
})
