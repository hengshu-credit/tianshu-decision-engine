import request from '@/api/request'
import { inspectNative } from '@/assistant/engineActions'
import { clearCurrentUser, setCurrentUser, setPermissionEnforcement } from '@/security/permissionState'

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

const search = args => inspectNative('inspect_resources', args)
const respond = (records, total = records.length) => request.mockResolvedValueOnce({ data: { records, total } })

beforeEach(() => request.mockClear())
afterEach(() => {
  clearCurrentUser()
  setPermissionEnforcement(false)
})

test('项目规则只取可用清单，区分项目自有和已关联全局规则的同码候选', async () => {
  const projectId = '9223372036854775806'
  const shared = { id: '9223372036854775807', ruleCode: 'Risk_A', scope: 'GLOBAL', projectId: 0 }
  const owned = { id: '2', ruleCode: 'Risk_A', scope: 'PROJECT', projectId }
  respond([{ ...shared, inputFields: 'private' }, { ...owned, outputFields: 'private' }])
  const result = await search({ resourceType: 'RULE', projectId, code: 'Risk_A' })
  expect(request).toHaveBeenCalledTimes(1)
  expect(request.mock.calls[0][0]).toMatchObject({
    url: '/rule/definition/project-list/' + projectId,
    params: { ruleCode: 'Risk_A', includeFields: false, pageNum: 1, pageSize: 20 },
  })
  expect(request.mock.calls[0][0].params).not.toHaveProperty('projectId')
  expect(result.records).toEqual([{ ...shared, exactCodeMatch: true }, { ...owned, exactCodeMatch: true }])
  expect(result.exactOnPage).toBe(2)
  expect(result.next).toContain('ID')
})

test('规则编码逐字核对，模糊结果和翻页结果都不能单独认定唯一目标', async () => {
  const candidates = Array.from({ length: 20 }, (_, i) => ({ id: i + 1, ruleCode: 'risk_A_' + i }))
  candidates[0].ruleCode = 'Risk_A'
  candidates[1].ruleCode = 'risk_A'
  candidates[2].ruleCode = 'RiskXA'
  respond(candidates, 21)
  respond([{ id: 21, ruleCode: 'Risk_A' }], 21)
  const args = { resourceType: 'RULE', code: 'Risk_A' }
  const first = await search(args)
  expect(request.mock.calls[0][0].url).toBe('/rule/definition/list')
  expect(first).toMatchObject({ total: 21, page: 1, nextPage: 2, exactOnPage: 1 })
  expect(first.records.filter(r => r.exactCodeMatch).map(r => r.id)).toEqual([1])
  expect(first.next).toContain('其他页')
  const last = await search({ ...args, page: first.nextPage })
  expect(request.mock.calls[1][0].params).toEqual({ ruleCode: 'Risk_A', pageNum: 2, pageSize: 20 })
  expect(last).toMatchObject({ total: 21, page: 2, nextPage: null, exactOnPage: 1 })
  expect(last.next).toContain('其他页')
})

test.each([
  ['PROJECT', 'projectCode'], ['RULE', 'ruleCode'], ['VARIABLE', 'varCode'], ['CONSTANT', 'varCode'],
  ['DATA_OBJECT', 'objectCode'], ['FIELD_VALIDATION', 'keyword'], ['LIST_LIBRARY', 'keyword'],
  ['MODEL', 'modelCode'], ['FUNCTION', 'funcCode'], ['EXPERIMENT', 'keyword'], ['DATABASE', 'datasourceCode'],
  ['SFTP', 'datasourceCode'], ['EXTERNAL_DATASOURCE', 'datasourceCode'], ['EXTERNAL_API', 'apiCode'],
  ['BILLING_CONFIG', 'billingCode'],
])('按编码搜索 %s 使用实际接口筛选参数，区分变量与常量', async (resourceType, key) => {
  respond([])
  const result = await search({ resourceType, code: 'Risk_v2' })
  const [first, options] = request.mock.calls[0]
  const extra = resourceType === 'VARIABLE' ? { standaloneOnly: true }
    : resourceType === 'CONSTANT' ? { varSource: 'CONSTANT' } : {}
  expect((options || first).params).toEqual({ [key]: 'Risk_v2', pageNum: 1, pageSize: 20, ...extra })
  expect(result).toMatchObject({ total: 0, exactOnPage: 0, nextPage: null, records: [] })
})

test('仅支持关键词的接口按实际编码核对，不把同名或大小写不同的记录当作命中', async () => {
  respond([{ id: 1, listCode: 'risk', listName: 'Risk' }, { id: 2, listCode: 'Risk_extra' }])
  const result = await search({ resourceType: 'LIST_LIBRARY', code: 'Risk' })
  expect(result.exactOnPage).toBe(0)
  expect(result.records.map(r => r.exactCodeMatch)).toEqual([false, false])
  expect(result.next).toContain('编码')
})

test('项目权限和查询条件先于候选请求校验，空授权不能通过项目入口查询', async () => {
  setPermissionEnforcement(true)
  setCurrentUser({ userId: 7, permissions: ['account:ai-use', 'rule:view'], projectAccessMode: 'SELECTED',
    projectIds: ['8', '9'], projectPermissionOverrides: { 9: { 'rule:view': 'DENY' } } })
  const args = { resourceType: 'RULE', code: 'Rule1' }
  await expect(search({ ...args, projectId: '7' })).rejects.toThrow('查看权限')
  await expect(search({ ...args, projectId: '9' })).rejects.toThrow('查看权限')
  await expect(search({ ...args, projectId: '8', keyword: '规则' })).rejects.toThrow('任选一个')
  expect(request).not.toHaveBeenCalled()
})
