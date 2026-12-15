// 同一模型的历史快照、修订与对应执行帧，供版本、审批、日志入口交叉验证。
const labels = {
  age: '年龄', income: '月收入', creditScore: '信用分', debtRatio: '负债率', decision: '审批结果',
  grade: '客户等级', months: '申请期数', limit: '授信额度', totalScore: '综合评分', overdue: '逾期次数',
  applications: '近 30 天申请数', platforms: '申请平台数', amount: '申请金额', risk: '风险标记',
  channel: '申请渠道', baseScore: '基础分', bonus: '行为加分', _result: '最终结果',
}
const ids = {
  age: 1021, income: 1022, creditScore: 1042, debtRatio: 1086, decision: 1030, grade: 1031, months: 1032,
  limit: 1033, totalScore: 1034, overdue: 1035, applications: 1036, platforms: 1037, amount: 1038, risk: 1039,
  channel: 1040, baseScore: 1041, bonus: 1043,
}
const strings = ['decision', 'grade', 'risk', 'channel']
function reference(code) {
  return { kind: 'REFERENCE', refType: 'VARIABLE', refId: ids[code], code, label: labels[code],
    valueType: strings.includes(code) ? 'STRING' : 'INTEGER', version: 2 }
}
function literal(value) {
  return { kind: 'LITERAL', value, valueType: typeof value === 'number' ? 'INTEGER' : 'STRING' }
}
const leaf = (code, operator, v) => ({ type: 'leaf', leftOperand: reference(code), operator, rightOperand: literal(v) })
const and = (...children) => ({ type: 'group', op: 'AND', children })
const action = (code, v) => ({ type: 'assign', targetOperand: reference(code), valueOperand: literal(v) })
const val = value => ({ type: 'VALUE', token: JSON.stringify(value), value, evaluated: true })
const variable = (token, value) => ({ type: 'VARIABLE', token, value, evaluated: true, resolvedVersion: 2 })
const op = (token, a, b, value) => ({ type: 'OPERATOR', token, children: [a, b], value, evaluated: value !== undefined })
const check = (code, token, actual, v, result) => op(token, variable(code, actual), val(v), result)
const set = (code, v, expr = val(v)) => op('=', variable(code, v), expr, v)
const block = (...children) => ({ type: 'BLOCK', token: '{', children, evaluated: true })
const branch = (condition, yes, no) => ({ type: 'IF', token: 'if', evaluated: condition.evaluated,
  children: [condition, yes, no].filter(Boolean) })
const assignDecision = value => block(set('decision', value))
const limitAction = value => block(set('limit', value))
const field = code => ({ varCode: code, varLabel: labels[code], _varId: ids[code], _refType: 'VARIABLE', operand: reference(code) })

function table(score) {
  return { hitPolicy: 'FIRST', rules: [
    { id: 'r1', ruleName: '逾期拦截', conditionRoot: and(leaf('overdue', '>=', 2)), actions: [action('decision', '拒绝')] },
    { id: 'r2', ruleName: '标准准入', conditionRoot: and(leaf('creditScore', '>=', score), leaf('debtRatio', '<=', 40)),
      actions: [action('decision', '通过'), action('limit', 30000)] },
    { id: 'r3', ruleName: '人工复核', conditionRoot: and(leaf('creditScore', '>=', 620)), actions: [action('decision', '复核')] },
  ] }
}
const tableRun = {
  input: { overdue: 0, creditScore: 712, debtRatio: 32 }, output: { decision: '通过', limit: 30000 },
  trace: [branch(check('overdue', '>=', 0, 2, false), assignDecision('拒绝'),
    branch(op('&&', check('creditScore', '>=', 712, 680, true), check('debtRatio', '<=', 32, 40, true), true),
      block(set('decision', '通过'), set('limit', 30000)), branch(check('creditScore', '>=', undefined, 620, undefined), assignDecision('复核'))))],
}
function ruleSet(count) {
  return { executionMode: 'PARALLEL', rules: [
    { id: 's1', ruleCode: 'MULTI_APPLY', ruleName: '多头申请', priority: 90,
      conditionRoot: and(leaf('applications', '>=', count), { type: 'group', op: 'OR', children: [
        leaf('platforms', '>=', 3), leaf('overdue', '>', 0),
      ] }), actionData: [action('risk', '多头申请')] },
    { id: 's2', ruleCode: 'HIGH_DEBT', ruleName: '高负债', priority: 80,
      conditionRoot: and(leaf('debtRatio', '>', 60)), actionData: [action('decision', '复核')] },
    { id: 's3', ruleCode: 'LOW_SCORE', ruleName: '低分拦截', priority: 70,
      conditionRoot: and(leaf('creditScore', '<', 500)), actionData: [action('decision', '拒绝')] },
  ] }
}
const setRun = {
  input: { applications: 8, platforms: 4, debtRatio: 66, creditScore: 712 },
  output: [{ ruleCode: 'MULTI_APPLY' }, { ruleCode: 'HIGH_DEBT' }],
  events: ['MULTI_APPLY', 'HIGH_DEBT', 'LOW_SCORE'].map((ruleCode, i) => ({ type: 'RULE_SET_ITEM', ruleCode, evaluated: true, hit: i < 2 })),
  trace: [
    branch(op('&&', check('applications', '>=', 8, 6, true), op('||', check('platforms', '>=', 4, 3, true),
      check('overdue', '>', undefined, 0, undefined), true), true), block(set('risk', '多头申请'))),
    branch(check('debtRatio', '>', 66, 60, true), assignDecision('复核')),
    branch(check('creditScore', '<', 712, 500, false), assignDecision('拒绝')),
  ],
}

function node(id, type, name, x, y, ...actionData) {
  return { id, type, name, x, y, actionData }
}
function edge(id, source, target, name = '', conditionExpression = '', conditionConfig = null) {
  return { id, source, target, name, conditionExpression, conditionConfig }
}
function tree(min, decision) {
  return {
    nodes: [
      node('T00', 'start', '开始', 70, 240), node('T01', 'decision', '年龄判断', 250, 240),
      node('T02', 'task', '未成年拒绝', 520, 395, action('decision', '拒绝')),
      node('T03', 'decision', '收入判断', 520, 160),
      node('T04', 'task', '准入通过', 825, 80, action('decision', decision)),
      node('T05', 'task', '转人工复核', 825, 250, action('decision', '复核')),
    ],
    edges: [
      edge('te0', 'T00', 'T01'), edge('te1', 'T01', 'T03', '成年', 'age >= 18', and(leaf('age', '>=', 18))),
      edge('te2', 'T01', 'T02', '未成年'), edge('te3', 'T03', 'T04', '收入达标', 'income >= ' + min, and(leaf('income', '>=', min))),
      edge('te4', 'T03', 'T05', '其他情况'),
    ],
  }
}
const treeRun = {
  input: { age: 28, income: 5500 }, output: { decision: '通过' },
  trace: [branch(check('age', '>=', 28, 18, true),
    block(branch(check('income', '>=', 5500, 5000, true), assignDecision('通过'), assignDecision('复核'))),
    assignDecision('拒绝'))],
  // 画布的示例节点定位使用显式 ID。原有树视图仍消费上方表达式。
  path: ['T00', 'te0', 'T01', 'te1', 'T03', 'te3', 'T04'],
  blocked: ['te2', 'te4'],
  evidence: { te1: { actual: 28, matches: true }, te3: { actual: 5500, matches: true } },
}
function flow(min, limit) {
  return {
    nodes: [
      node('F01', 'start', '开始', 60, 260),
      { ...node('F02', 'task', '计算信用分', 250, 260), script: 'creditScore = baseScore + bonus;' },
      node('F03', 'decision', '准入判断', 480, 260),
      node('F04', 'task', '自动授信', 725, 140, action('limit', limit)),
      node('F05', 'task', '人工审核', 725, 380, action('decision', '复核')),
      node('F06', 'end', '结束', 960, 260),
    ],
    edges: [
      edge('fe1', 'F01', 'F02'), edge('fe2', 'F02', 'F03'),
      { ...edge('fe3', 'F03', 'F04', '自动准入', 'creditScore >= ' + min, and(leaf('creditScore', '>=', min))), text: { x: 618, y: 184, value: '自动准入' } },
      { ...edge('fe4', 'F03', 'F05', '其他情况'), text: { x: 618, y: 337, value: '其他情况' } }, edge('fe5', 'F04', 'F06'), edge('fe6', 'F05', 'F06'),
    ],
  }
}
const flowRun = {
  input: { baseScore: 650, bonus: 62 }, output: { limit: 30000 },
  trace: [
    set('creditScore', 712, op('+', variable('baseScore', 650), variable('bonus', 62), 712)),
    branch(check('creditScore', '>=', 712, 680, true),
      block({ type: 'FUNCTION', token: 'setRuntimeValue', value: 30000, evaluated: true,
        targetOperand: reference('limit'), children: [val('limit'), val(30000)] }),
      assignDecision('复核')),
    set('_result', { limit: 30000 }),
  ],
}


function matrix(value) {
  return { rowVar: field('grade'), colVar: field('months'), resultVar: field('limit'),
    rowHeaders: ['A', 'B'], colHeaders: ['6', '12'], cells: [[8000, value], [5000, 3000]] }
}
function advancedMatrix(value) {
  const dimension = (code, boundary) => ({ ...field(code), segments: [
    { operator: '>=', value: boundary, label: '≥ ' + boundary }, { operator: '<', value: boundary, label: '< ' + boundary },
  ] })
  return { rowDimensions: [dimension('creditScore', 600), dimension('income', 5000)],
    colDimensions: [dimension('months', 12)], resultVar: field('limit'),
    cells: [[10000, value], [6000, 5000], [4000, 3000], [2000, 1000]] }
}
function matrixRun(advanced) {
  const income = check('income', '>=', 5200, 5000, true)
  const rowMatch = advanced ? op('&&', check('creditScore', '>=', 680, 600, true), income, true) : check('grade', '==', 'A', 'A', true)
  const first = advanced ? check('months', '>=', 6, 12, false) : check('months', '==', 12, 6, false)
  const next = advanced ? check('months', '<', 6, 12, true) : check('months', '==', 12, 12, true)
  const value = advanced ? 8000 : 6000
  return {
    input: advanced ? { income: 5200, creditScore: 680, months: 6 } : { grade: 'A', months: 12 },
    output: { limit: value }, trace: [branch(op('&&', rowMatch, first, false), limitAction(advanced ? 10000 : 8000),
      branch(op('&&', rowMatch, next, true), limitAction(value)))],
  }
}
function score(points) {
  return { initialScore: 500, resultVar: field('totalScore'), scoreItems: [
    { id: 1, conditionLabel: '月收入', leftOperand: reference('income'), condOperator: '>=', rightOperand: literal(5000), score: points, weight: 2 },
    { id: 2, conditionLabel: '逾期次数', leftOperand: reference('overdue'), condOperator: '>', rightOperand: literal(0), score: -20, weight: 1 },
  ] }
}
const scoreRun = {
  input: { income: 5500, overdue: 0 }, output: { totalScore: 600 },
  trace: [set('totalScore', 500),
    branch(check('income', '>=', 5500, 5000, true), block(set('totalScore', 600, op('+', variable('totalScore', 500), val(100), 600)))),
    branch(check('overdue', '>', 0, 0, false), block(set('totalScore', undefined, op('+', variable('totalScore', 600), val(-20)))))],
}
function advancedScore(weight) {
  return { initialScore: 300, resultVar: field('totalScore'), dimensionGroups: [
    { id: 1, groupLabel: '偿付能力', weight, dimensions: [{ ...field('income'), weight: 2, rules: [
      { id: 1, conditions: [leaf('income', '>=', 5000)], score: 40 },
      { id: 2, conditions: [leaf('income', '>=', 3000)], score: 20 },
    ] }] },
    { id: 2, groupLabel: '履约记录', weight: 1, dimensions: [{ ...field('overdue'), weight: 1, rules: [
      { id: 3, conditions: [leaf('overdue', '==', 0)], score: 20 },
    ] }] },
  ] }
}
const advancedScoreRun = {
  input: { income: 5500, overdue: 0 }, output: { totalScore: 400 },
  trace: [set('totalScore', 300), set('_dim_0_0', 0),
    branch(check('income', '>=', 5500, 5000, true), block(set('_dim_0_0', 40)),
      branch(check('income', '>=', undefined, 3000, undefined), block(set('_dim_0_0', 20)))),
    set('totalScore', 380), set('_dim_1_0', 0),
    branch(check('overdue', '==', 0, 0, true), block(set('_dim_1_0', 20))), set('totalScore', 400)],
}

// 同一组内只命中月收入，信用分和下一组的逾期次数都未命中。
const incomeTiers = [
  [50000, 150], [40000, 140], [35000, 130], [30000, 120], [25000, 110], [20000, 100],
  [18000, 90], [15000, 80], [10000, 60], [8000, 50], [5000, 40], [3000, 20],
]
function tieredScore(weight) {
  const model = advancedScore(weight)
  const tiers = (code, levels) => levels.map(([min, score], i) => ({
    id: i + 1, conditions: [leaf(code, '>=', min)], score,
  }))
  const dims = model.dimensionGroups[0].dimensions
  dims[0].rules = tiers('income', incomeTiers)
  dims.push({ ...field('creditScore'), weight: 1, rules: tiers('creditScore', [[780, 50], [720, 30], [680, 20]]) })
  return model
}
const tieredScoreSample = sample('复杂评分卡', '综合行为评分', tieredScore, 0.8, 0.5, {
  input: { income: 5500, creditScore: 615, overdue: 2 }, output: { totalScore: 340 },
  trace: [
    set('totalScore', 300), set('_dim_0_0', 0),
    incomeTiers.reduceRight((next, [min, score]) => {
      const skipped = min === 3000
      return branch(check('income', '>=', skipped ? undefined : 5500, min, skipped ? undefined : min === 5000),
        block(set('_dim_0_0', score)), next)
    }, null),
    set('totalScore', 340), set('_dim_0_1', 0),
    branch(check('creditScore', '>=', 615, 780, false), block(set('_dim_0_1', 50)),
      branch(check('creditScore', '>=', 615, 720, false), block(set('_dim_0_1', 30)),
        branch(check('creditScore', '>=', 615, 680, false), block(set('_dim_0_1', 20))))),
    set('totalScore', 340), set('_dim_1_0', 0),
    branch(check('overdue', '==', 2, 0, false), block(set('_dim_1_0', 20))), set('totalScore', 340),
  ],
})
function script(min) {
  return { script: 'if (creditScore >= ' + min + ') {\n    limit = 30000;\n} else {\n    limit = 0;\n}\n_result = {"limit": limit};\n_result',
    scriptVarRefs: ['creditScore', 'limit'].map(code => ({
      refType: 'VARIABLE', varId: ids[code], refCode: code, label: labels[code], varType: 'INTEGER', version: 2,
    })) }
}
const scriptRun = {
  input: { creditScore: 712 }, output: { limit: 30000 },
  trace: [branch(check('creditScore', '>=', 712, 680, true), limitAction(30000), limitAction(0)), set('_result', { limit: 30000 })],
}

function experiment(ratio) {
  return { routingMode: 'RATIO', testRoutingMode: 'CONDITION', groups: [
    { id: 91, groupName: '基础准入', groupType: 'CHAMPION', trafficRatio: 100 - ratio, ruleId: 201, ruleCode: 'BASE', versionMode: 'LATEST' },
    { id: 92, groupName: '新客策略', groupType: 'CHALLENGER', trafficRatio: ratio, ruleId: 202, ruleCode: 'CREDIT_ENTRY', versionMode: 'FIXED', versionBindingId: 12 },
    { id: 93, groupName: '评分验证', groupType: 'TEST', conditionExpression: 'income >= 5000', ruleId: 203, ruleCode: 'CREDIT_SCORE' },
  ] }
}
function experimentRun(test) {
  const run = test ? scoreRun : tableRun
  const child = {
    schemaVersion: 2, traceKind: 'RULE', traceId: test ? 'DEMO-TEST-03' : 'DEMO-PROD-02',
    modelType: test ? 'SCORE' : 'TABLE', ruleName: test ? '客户信用评分' : '新客准入策略',
    ruleCode: test ? 'CREDIT_SCORE' : 'CREDIT_ENTRY', ruleVersion: 2, durationMs: test ? 6 : 12,
    status: 'SUCCESS', modelJson: test ? score(50) : table(680), expressionTrace: run.trace,
  }
  return { input: { ...tableRun.input, ...scoreRun.input }, output: run.output, trace: {
    schemaVersion: 2, traceKind: 'EXPERIMENT_GROUP', experimentTraceId: 'DEMO-EXP-01', childTraceId: child.traceId,
    stage: test ? 'TEST' : 'PRODUCTION', ruleExecution: { trace: child },
    routingTrace: test ? [
      { type: 'ROUTING_START', stage: 'TEST', routingMode: 'CONDITION' },
      { type: 'CONDITION_EVALUATED', groupCode: '测试组', expression: 'income >= 5000', matched: true,
        reading: { field: '月收入', actual: scoreRun.input.income, comparison: '大于等于 5000' } },
      { type: 'GROUP_SELECTED', groupCode: '测试组', reason: '仅记录空跑结果' },
    ] : [
      { type: 'ROUTING_START', stage: 'PRODUCTION', routingMode: 'RATIO' }, { type: 'RANDOM_VALUE', value: 84.26 },
      { type: 'GROUP_SELECTED', groupCode: '挑战组', reason: '命中区间 [80, 100)' },
    ],
  } }
}
function sample(label, name, model, previous, current, run) {
  return { label, name, before: model(previous), after: model(current), run }
}
const samples = {
  TABLE: sample('决策表', '新客准入策略', table, 700, 680, tableRun),
  TREE: { label: '决策树', name: '客户准入判断', before: tree(6000, '有条件通过'), after: tree(5000, '通过'),
    run: treeRun },
  FLOW: { label: '决策流', name: '授信审批流程', before: flow(700, 25000), after: flow(680, 30000),
    run: flowRun },
  RULE_SET: sample('规则集', '风险信号识别', ruleSet, 8, 6, setRun),
  CROSS: sample('交叉表', '客群授信额度', matrix, 5500, 6000, matrixRun(false)),
  CROSS_ADV: sample('复杂交叉表', '多维授信额度', advancedMatrix, 7500, 8000, matrixRun(true)),
  SCORE: sample('评分卡', '客户信用评分', score, 40, 50, scoreRun),
  SCORE_ADV: sample('复杂评分卡', '综合行为评分', advancedScore, 0.8, 1, advancedScoreRun),
  SCRIPT: sample('QL 脚本', '额度核定脚本', script, 700, 680, scriptRun),
  EXPERIMENT: { ...sample('分流实验', '新客授信策略分流', experiment, 10, 20, experimentRun(false)), test: experimentRun(true) },
}

function snapshot(type, model) {
  return JSON.stringify(type === 'EXPERIMENT' ? { ...model, experimentName: samples[type].name }
    : { ruleName: samples[type].name, modelType: type, content: { modelJson: JSON.stringify(model) } })
}
function traceFrame(type, sample = samples[type]) {
  const { name, run, after } = sample
  return type === 'EXPERIMENT' ? run.trace : {
    schemaVersion: 2, traceKind: 'RULE', traceId: 'preview-' + type, ruleName: name, ruleCode: 'age_rule',
    modelType: type, ruleVersion: 2, status: 'SUCCESS', durationMs: 5,
    modelJson: after, events: run.events || [], expressionTrace: run.trace,
  }
}
module.exports = { samples, labels, snapshot, traceFrame, tieredScoreSample }
