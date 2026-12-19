import { matchGuide, parseProposal, argumentTemplate } from '@/assistant/engineGuide'
import { mount } from '@vue/test-utils'
import EngineDiff from '@/assistant/EngineDiff.vue'
import { mapFields, delimited } from '@/assistant/modelFields'
import { applyCodeEdits, pythonPath } from '@/assistant/modelOperations'
import { stringifyExactJson } from '@/utils/exactJson'
import {
  patchDesign,
  summaryOnly,
  assertArguments,
  engineId,
  permissionChange,
  testEvidence,
} from '@/assistant/engineActions'
import { setCurrentUser, setPermissionEnforcement, clearCurrentUser } from '@/security/permissionState'
import book from '../../../rule-engine-server/src/main/resources/ai/engine.json'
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

const skills = book.skills.map((s) => ({ ...s, key: 'builtin/' + s.id }))
test('模型变更表按原始字段合并展示，格式化引用、毫秒和测试入参', () => {
  const table = mount(EngineDiff, {
    props: {
      model: true,
      changes: [
        { field: 'INPUT:risk_score', before: '未绑定', after: 'risk_score · VARIABLE #17' },
        { field: 'INPUT:risk_score · fieldLabel', before: 'risk_score', after: '客户评分' },
        { field: 'OUTPUT:prediction · recordResult', before: false, after: true },
        { field: 'executionTimeoutMs', before: 60000, after: 48000 },
        { field: 'testParams', after: '{"risk_score":3,"nested":false}' },
      ],
    },
    global: { stubs: { AppIcon: true } },
  })
  expect(table.get('th[scope=rowgroup]').attributes('rowspan')).toBe('2')
  expect(table.text()).toContain('变量 #17')
  expect(table.text()).toContain('客户评分')
  expect(table.text()).toContain('记录字段结果')
  expect(table.text()).toContain('48 秒')
  expect(table.get('.objects').text()).toContain('risk_score=3')
  expect(table.get('.objects').text()).toContain('nested=否')
  expect(table.text()).not.toContain('executionTimeoutMs')
  expect(table.text()).not.toContain('INPUT:')
  table.unmount()
})
test('根据业务词选取技能，普通对话不装入工具', () => {
  for (const [input, key] of [
    ['解释当前决策流规则', 'rule-design'],
    ['这笔账单为什么扣费', 'billing'],
    ['如何执行离线测试', 'boundary'],
    ['分析表达式追踪树', 'explain-result'],
    ['更新名单有效期', 'lists'],
    ['SFTP 项目目录', 'sftp'],
    ['帮我记录台账', 'ledger'],
    ['权限分配', 'access'],
    ['为 PMML 模型自动配置输入字段表', 'model-bind'],
    ['排查并修复 Python 模型包的 bug', 'python-debug'],
    ['Python 环境如何指定预热验分', 'python-setup'],
    ['审批通过并发布规则', 'review'],
    ['你好', ''],
  ]) {
    expect(matchGuide(skills, input)).toBe(key ? 'builtin/' + key : '')
  }
  for (const s of skills) for (const tool of s.tools) expect(book.tools.map((t) => t.name)).toContain(tool)
})
test('自动匹配需要明确业务上下文，泛化配置词不触发引擎向导', () => {
  expect(matchGuide(skills, '帮我配置一下')).toBe('')
  expect(matchGuide(skills, '项目')).toBe('')
  expect(matchGuide(skills, '规则配置')).toBe('builtin/rule-design')
  expect(matchGuide(skills, '天枢引擎怎么配置')).toBe('builtin/engine-guide')
})
test('字段表精确匹配，保留原名、零值及同 ID 不同引用类型，已有表达式不会被替换', () => {
  const model = {
    modelFormat: 'PMML',
    inputFields: [{ fieldName: 'Age_RAW', fieldType: 'DOUBLE' }],
    outputFields: [{ fieldName: 'result', fieldType: 'STRING' }],
  }
  const ref = {
    id: '7',
    refType: 'VARIABLE',
    varType: 'INTEGER',
    refCode: 'Age_RAW',
    refLabel: { label: '年龄' },
  }
  const refs = [ref, { ...ref, refType: 'CONSTANT' }]
  const csv = '方向,模型字段名,引用类型,引用ID,字段标签,测试值\n输入,Age_RAW,VARIABLE,7,"年龄,原文",0'
  const mapped = mapFields(model, delimited(csv), refs)
  expect(mapped.issues).toHaveLength(0)
  expect(stringifyExactJson(mapped.testInput)).toBe('{"Age_RAW":0}')
  expect(mapped.result.inputFields[0]).toMatchObject({
    fieldName: 'Age_RAW',
    varId: '7',
    refType: 'VARIABLE',
    fieldLabel: '年龄,原文',
  })
  expect(JSON.parse(mapped.result.inputFields[0].sourceOperand)).toMatchObject({
    refType: 'VARIABLE',
    refId: '7',
  })
  expect(model.inputFields[0].varId).toBeUndefined()
  expect(mapFields(model, [], refs).issues[0]).toContain('同名候选')
  expect(mapFields(model, [], [{ ...ref, varType: 'STRING' }]).issues[0]).toContain('不兼容')
  expect(mapFields(model, [], [{ ...ref, refCode: 'age_raw' }]).bindings).toHaveLength(0)
  model.inputFields[0].sourceOperand = JSON.stringify({ kind: 'FUNCTION' })
  expect(mapFields(model, delimited(csv), refs).issues[0]).toContain('复杂表达式')
})
test('ONNX 保留张量，Python 区分必传和可空，输出不能指向常量', () => {
  const model = {
    modelFormat: 'ONNX',
    inputFields: [{ fieldName: 'x', fieldType: 'LIST' }],
    outputFields: [{ fieldName: 'y', fieldType: 'NUMBER' }],
  }
  const refs = [{ id: '6', refType: 'VARIABLE', varType: 'ARRAY', refCode: 'x', refLabel: { label: '张量' } }]
  const mapped = mapFields(model, [{ fieldName: 'x', sampleValue: '[[1,2,3]]' }], refs)
  expect(stringifyExactJson(mapped.testInput.x)).toBe('[[1,2,3]]')
  expect(mapped.bindings[0].varId).toBe('6')
  expect(() => mapFields(model, [{ fieldName: 'y', refType: 'CONSTANT', varId: '6' }], refs)).toThrow('常量')
  const py = {
    ...model,
    modelFormat: 'PYTHON_PACKAGE',
    modelConfig: { inputSchema: { properties: { x: { type: 'array' } } } },
  }
  expect(mapFields(py, [{ fieldName: 'x', sampleValue: null }], refs).issues[0]).toContain('null')
})
test('Python 修复绑定单个包内文件和唯一原文，按原始位置从后往前应用', () => {
  expect(pythonPath('core/score.py')).toBe('core/score.py')
  for (const path of ['../main.py', '/system.py', 'a\\b.py', 'a.key', 'C:/file.py'])
    expect(() => pythonPath(path)).toThrow()
  const code = 'def predict(x):\n    return x / 0\n'
  const patch = applyCodeEdits(code, [
    { before: 'predict', after: 'evaluate' },
    { before: 'x / 0', after: 'x / 2' },
  ])
  expect(patch.next).toBe('def evaluate(x):\n    return x / 2\n')
  expect(patch.changes[1].field).toContain('2')
  expect(() => applyCodeEdits(code, [{ before: 'x', after: 'v' }])).toThrow('不唯一')
  expect(() =>
    applyCodeEdits(code, [
      { before: 'x / 0', after: 'x / 2' },
      { before: '0', after: '1' },
    ]),
  ).toThrow('重叠')
})
test('只接受单个已授权的操作提议，手工参数只预填当前资源', () => {
  const tool = { engine: true, tool: 'rule_revision', example: { ruleId: '', revisionId: '' } }
  const text = '查当前配置\n```tianshu-action\n{"tool":"rule_revision","arguments":{"ruleId":"9"}}\n```'
  expect(parseProposal(text, [tool]).args.ruleId).toBe('9')
  expect(parseProposal(text, [])).toBeNull()
  expect(parseProposal(text, [{ ...tool, engine: false }])).toBeNull()
  expect(parseProposal(text + '\n' + text, [tool])).toBeNull()
  expect(argumentTemplate(tool, { type: 'RULE', id: '54', revisionId: '64' })).toEqual({
    ruleId: '54',
    revisionId: '64',
  })
  expect(tool.example.ruleId).toBe('')
})
test('局部设计修改仅允许核对过的既有标量，稳定标识和原型受保护', () => {
  const graph = { edges: [{ id: 'stable', properties: { threshold: 650 } }] }
  const change = { path: ['edges', 0, 'properties', 'threshold'], before: 650, after: 680 }
  expect(patchDesign(graph, [change]).edges[0].properties.threshold).toBe(680)
  expect(() => patchDesign(graph, [change])).toThrow('重新预览')
  expect(() => patchDesign(graph, [{ path: ['edges', 0, 'id'], before: 'stable', after: 'unsafe' }])).toThrow()
  expect(() => patchDesign(graph, [{ path: ['__proto__', 'x'], before: 0, after: 1 }])).toThrow()
  expect(() => assertArguments({ secret: 'sensitive' })).toThrow()
  expect(() => assertArguments({ params: { confirmed: true } })).toThrow()
  expect(() => engineId('9/unknown')).toThrow()
  expect(() => engineId('9223372036854775808')).toThrow()
  expect(summaryOnly({ password: 'sensitive', phone: 'secret', amount: 0 })).toEqual({ amount: 0 })
})
test('离线测试聚合保留零、假值、首个异常以及两个追踪层级', () => {
  const record = {
    status: 'COMPLETED',
    mode: 'OFFLINE',
    results: [
      {
        result: 0,
        traces: [
          {
            ruleName: '测试',
            durationMs: 36,
            events: [{ type: 'CALL', status: 'TIMEOUT', durationMs: 24 }],
            expressionTrace: [
              [
                { type: 'VARIABLE', token: 'age', value: 0 },
                { type: 'OP', result: false },
              ],
            ],
          },
        ],
      },
    ],
  }
  const out = testEvidence(record)
  expect(out.result).toBe(0)
  expect(out.analysis.steps[2]).toMatchObject({ tree: 'expression', label: 'age', value: 0 })
  expect(out.analysis.steps[3].result).toBe(false)
  expect(out.analysis.firstError.status).toBe('TIMEOUT')
  expect(out.analysis.hotspots[1].ms).toBe(24)
})
test('权限建议不能给本人提权或改角色，不覆盖已有授权', () => {
  setPermissionEnforcement(true)
  setCurrentUser({
    userId: 1,
    username: 'operator',
    permissionVersion: 1,
    permissions: ['rule:view'],
    defaultPermissions: ['rule:view'],
  })
  try {
    const account = {
      id: '2',
      roleIds: ['4'],
      projectIds: ['8'],
      projectAccessMode: 'SELECTED',
      globalAccessible: true,
      globalEditable: false,
      permissionOverrides: {},
      projectPermissionOverrides: { 8: { 'list:view': 'DENY' } },
    }
    const args = { accountId: '2', projectId: '8', overrides: { 'rule:view': 'ALLOW' } }
    expect(permissionChange(account, args).next.projectPermissionOverrides[8]).toEqual({
      'list:view': 'DENY',
      'rule:view': 'ALLOW',
    })
    expect(() => permissionChange({ ...account, id: '1' }, { ...args, accountId: '1' })).toThrow()
    expect(() => permissionChange(account, { ...args, projectId: '9' })).toThrow()
    expect(() =>
      permissionChange(account, { ...args, overrides: { 'account:role-assign': 'ALLOW' } }),
    ).toThrow()
  } finally {
    clearCurrentUser()
    setPermissionEnforcement(false)
  }
})
