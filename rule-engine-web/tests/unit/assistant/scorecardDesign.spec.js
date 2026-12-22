import request from '@/api/request'
import { prepareNative, patchDesign } from '@/assistant/engineActions'
import { setPermissionEnforcement, setCurrentUser, clearCurrentUser } from '@/security/permissionState'
import { parseExactJson } from '@/utils/exactJson'

vi.unmock('@/api/variable')
vi.unmock('@/api/definition')
vi.unmock('@/api/dataObject')
vi.unmock('@/api/project')
vi.unmock('@/api/function')
vi.unmock('@/api/experiment')
vi.unmock('@/api/model')
vi.unmock('@/api/datasource')
vi.unmock('@/api/database')
vi.unmock('@/api/billing')
vi.unmock('@/api/sftp')
vi.unmock('@/api/ruleList')

const id = '9007199254740993'
const revision = { id: '31', definitionId: '21', lockVersion: 4, state: 'DRAFT' }
const source = { sourceType: 'REVISION', sourceId: '31', definitionId: '21', lockVersion: 4 }
const dimension = { varLabel: '年龄', weight: 0.5, subScoreVarId: '4', rules: [
  { score: 20, conditions: [{ varId: id, operator: '>=', value: 18 }, { varId: id, operator: '<', value: 60 }] },
  { score: -5, otherwise: true },
] }
const group = { op: 'append', path: ['dimensionGroups'], before: 0, after: { groupLabel: '客户', dimensions: [dimension] } }
const bind = { op: 'bind', path: ['resultVar'], before: null, after: '3' }
const start = { path: ['initialScore'], before: 100, after: 300 }
const prepare = (...changes) => prepareNative('prepare_design', { ruleId: '21', revisionId: '31', changes })
let variables, rule, catalog, saved, revisions

beforeEach(() => {
  setPermissionEnforcement(true)
  setCurrentUser({ userId: 7, permissions: ['variable:view', 'rule:view', 'rule:edit'], projectAccessMode: 'SELECTED', projectIds: ['9'] })
  rule = { id: '21', modelType: 'SCORE_ADV', projectId: '9', scope: 'PROJECT' }
  revision.modelJson = '{"initialScore":100,"resultVar":{},"dimensionGroups":[],"other":9007199254740995}'
  catalog = { status: 'AVAILABLE', localEditingAllowed: true, executionIdentity: source, referenceNamespace: 'LOCAL' }
  variables = [id, '2', '3', '4'].map((key, i) => ({ id: key, projectId: '9', varCode: ['Age_In','Age2','Total','Dim'][i],
    varType: 'NUMBER', varSource: 'INPUT', varLabel: '字段' + i }))
  saved = []
  revisions = []
  request.mockImplementation(async ({ url, data }) => {
    if (url === '/rule/definition/21/revisions') return { data: revisions }
    if (url === '/rule/definition/21/revisions/31') return { data: { ...revision } }
    if (url === '/rule/definition/21') return { data: { ...rule } }
    if (url === '/rule/definition/21/reference-catalog') return { data: catalog }
    if (url === '/rule/variable/project/9') return { data: variables }
    if (url === '/rule/definition/21/designer/drafts') {
      saved.push(data)
      return { data: { revision: { id: '32' } } }
    }
    throw Error('意外请求 ' + url)
  })
})
afterEach(() => { clearCurrentUser(); setPermissionEnforcement(false); request.mockReset() })

function initial(modelJson) {
  catalog.executionIdentity = { definitionId: '21', sourceType: 'WORKSPACE', sourceId: '21' }
  return prepareNative('prepare_initial_design', { ruleId: '21', modelJson })
}

test('零修订的复杂评分卡按 ID 补齐总分、分箱、子分引用，预览与提交一致', async () => {
  const change = await initial({ initialScore: 300, resultVarId: '3', dimensionGroups: [group.after] })
  expect(saved).toHaveLength(0)
  const { modelJson } = change.preview
  expect(modelJson.resultVar).toMatchObject({ _varId: '3', _refType: 'VARIABLE', varCode: 'Total',
    operand: { kind: 'REFERENCE', refType: 'VARIABLE', refId: '3', code: 'Total', valueType: 'NUMBER' } })
  const dim = modelJson.dimensionGroups[0].dimensions[0]
  expect(dim.subScoreOperand.refId).toBe('4')
  expect(dim.rules[0].conditionRoot.children[0].leftOperand).toMatchObject({ refId: id, refType: 'VARIABLE', code: 'Age_In' })
  expect(dim.rules[1].conditionRoot.children).toEqual([])
  await change.commit(() => {})
  expect(JSON.parse(saved[0].modelJson)).toEqual(modelJson)
  expect(saved[0]).toMatchObject({ saveMode: 'NEW' })
})

test('兼容仅含 _varId 的初始请求，丢弃模型填写的陈旧编码，不得用名称猜测或混用 ID', async () => {
  const draft = await initial({ initialScore: 100, resultVar: { type: 'REF', _varId: '3', refCode: 'wrong' }, dimensionGroups: [] })
  expect(draft.preview.modelJson.resultVar.operand).toMatchObject({ refId: '3', code: 'Total', label: '字段2' })
  await expect(initial({ resultVar: { varCode: 'Total' } })).rejects.toThrow('resultVarId')
  await expect(initial({ resultVar: { _varId: '3', operand: { refId: '4' } } })).rejects.toThrow('resultVarId')
  await expect(initial({ resultVarId: '3', dimensionGroups: [{ ...group.after, script: 'x' }] })).rejects.toThrow()
  await expect(initial({ resultVarId: id, dimensionGroups: [group.after] })).rejects.toThrow('覆盖输入')
  variables[2].varType = 'STRING'
  await expect(initial({ resultVarId: '3' })).rejects.toThrow('数值变量')
  expect(saved).toHaveLength(0)
})

test('首次保存再次核对变量和修订，不能覆盖并发创建的首版', async () => {
  rule.modelType = 'SCORE'
  const draft = await initial({ resultVarId: '3', scoreItems: [{ varId: id, operator: '>=', value: 60, score: 10 }] })
  expect(draft.preview.modelJson.scoreItems[0]).toMatchObject({ _varId: id, leftOperand: { refId: id } })
  variables[0].varCode = 'Changed'
  await expect(draft.commit(() => {})).rejects.toThrow('重新预览')
  variables[0].varCode = 'Age_In'
  revisions.push(revision)
  await expect(draft.commit(() => {})).rejects.toThrow('已有修订')
  expect(saved).toHaveLength(0)
})

test('复杂评分卡可同时改初始分、绑定总分、增加维度和首命中分箱，仅另存新草稿', async () => {
  const change = await prepare(start, bind, group)
  expect(saved).toHaveLength(0)
  const guard = vi.fn()
  await change.commit(guard)
  expect(guard).toHaveBeenCalledOnce()
  expect(saved).toHaveLength(1)
  expect(saved[0]).toMatchObject({ sourceType: 'REVISION', sourceId: '31', saveMode: 'NEW' })
  expect(saved[0].modelJson).toContain('"other":9007199254740995')
  const model = JSON.parse(saved[0].modelJson)
  expect(model.initialScore).toBe(300)
  expect(model.resultVar).toMatchObject({ _varId: '3', _refType: 'VARIABLE', operand: { code: 'Total' } })
  const dim = model.dimensionGroups[0].dimensions[0]
  expect(dim.subScoreOperand.refId).toBe('4')
  expect(dim.rules[0].conditionRoot).toMatchObject({ type: 'group', op: 'AND', children: [
    { type: 'leaf', leftOperand: { refId: id, refType: 'VARIABLE', code: 'Age_In' }, operator: '>=', rightOperand: { value: '18' } },
    { operator: '<', rightOperand: { value: '60' } },
  ] })
  expect(dim.rules[1].conditionRoot.children).toEqual([])
})

test('标量修改仍可单独执行，禁止通过数组长度或伪造 ID 绕过结构校验', async () => {
  await (await prepare(start)).commit(() => {})
  expect(JSON.parse(saved[0].modelJson).initialScore).toBe(300)
  expect(() => patchDesign({ a: [1] }, [{ path: ['a', 'length'], before: 1, after: 0 }])).toThrow()
  await expect(prepare({ path: ['resultVar', '_varId'], before: null, after: '3' })).rejects.toThrow()
  await expect(prepare({ ...group, after: { ...group.after, script: 'x' } })).rejects.toThrow()
  await expect(prepare({ ...group, before: 1 })).rejects.toThrow()
  expect(saved).toHaveLength(1)
})

test('普通评分卡新增评分项并按原 ID 校验换绑，原始变量编码和大整数不丢失', async () => {
  rule.modelType = 'SCORE'
  revision.modelJson = '{"scoreItems":[]}'
  await (await prepare({ op: 'append', path: ['scoreItems'], before: 0,
    after: { varId: id, operator: 'between', value: '10,50', score: 12 } })).commit(() => {})
  revision.modelJson = saved[0].modelJson
  expect(JSON.parse(revision.modelJson).scoreItems[0]).toMatchObject({ _varId: id, condVar: 'Age_In', condOperator: 'between' })
  const rebind = { op: 'bind', path: ['scoreItems', 0, 'leftOperand'], before: id, after: '2' }
  await expect(prepare({ ...rebind, before: '3' })).rejects.toThrow()
  await (await prepare(rebind)).commit(() => {})
  expect(JSON.parse(saved[1].modelJson).scoreItems[0]).toMatchObject({ _varId: '2', condVar: 'Age2', leftOperand: { refId: '2' } })
})

test('作用域、来源、输入输出冲突和提交前变更必须阻断保存', async () => {
  const pending = await prepare(group)
  variables[0].varCode = 'Renamed'
  await expect(pending.commit(() => {})).rejects.toThrow()
  variables[0].projectId = '88'
  await expect(prepare(group)).rejects.toThrow()
  variables[0].projectId = '9'
  await expect(prepare(group, { ...bind, after: '4' })).rejects.toThrow()
  await expect(prepare({ ...bind, after: '55' })).rejects.toThrow()
  variables[2].varSource = 'ENGINE'
  await expect(prepare(bind)).rejects.toThrow()
  catalog.localEditingAllowed = false
  await expect(prepare(group)).rejects.toThrow()
  expect(saved).toHaveLength(0)
})

test('可向已有组追加维度、在兜底前插入分箱，复核旧条件绑定', async () => {
  revision.modelJson = '{"dimensionGroups":[{"groupLabel":"组","dimensions":[]}]}'
  const path = ['dimensionGroups', 0, 'dimensions']
  await (await prepare({ op: 'append', path, before: 0, after: dimension })).commit(() => {})
  revision.modelJson = saved.at(-1).modelJson
  const rules = [...path, 0, 'rules']
  const bin = { op: 'append', path: rules, before: 2, after: { conditions: [{ varId: '2', operator: '<', value: 15 }], score: 1 } }
  await expect(prepare(bin)).rejects.toThrow()
  await (await prepare({ ...bin, op: 'insert', index: 1 })).commit(() => {})
  revision.modelJson = saved.at(-1).modelJson
  const leaf = [...rules, 0, 'conditionRoot', 'children', 0, 'leftOperand']
  await (await prepare({ op: 'bind', path: leaf, before: id, after: '2' })).commit(() => {})
  const result = parseExactJson(saved.at(-1).modelJson).dimensionGroups[0].dimensions[0].rules
  expect(result.map(r => String(r.score))).toEqual(['20','1','-5'])
  expect(result[0].conditionRoot.children[0].leftOperand.refId).toBe('2')
})
