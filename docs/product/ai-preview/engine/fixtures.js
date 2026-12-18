import { sample } from './context.mjs'
import { createLiteralOperand } from '@/utils/operand'
import { previewConditionTreeExpression } from '@/utils/decisionConditionTree'
import { convertLegacyModel } from '@/components/flow/flowDesignerGraph'
import { PLATFORM_CODES } from '@/utils/platformResponse'

const { definitionId, projectId, revisionId, variableId, modelId, traceId } = sample
const project = { id: projectId, projectCode: 'DEMO', projectName: '消费金融项目', status: 1 }
const rule = {
  id: definitionId,
  projectId,
  projectName: project.projectName,
  ruleCode: 'firstCredit',
  ruleName: '首贷准入策略',
  modelType: 'FLOW',
  scope: 'PROJECT',
  status: 0,
}
const score = {
  id: variableId,
  projectId,
  projectName: project.projectName,
  varCode: 'fraudScore',
  scriptName: 'fraudScore',
  varType: 'NUMBER',
  varLabel: '反欺诈评分',
  varSource: 'INPUT',
  scope: 'PROJECT',
  status: 1,
}
const nodes = [
  { id: 'start', type: 'start', name: '开始', x: 114, y: 248 },
  { id: 'score', type: 'decision', name: '准入判断', x: 345, y: 248 },
  { id: 'reject', type: 'end', name: '拒绝', x: 647, y: 100 },
  { id: 'review', type: 'end', name: '复核', x: 647, y: 248 },
  { id: 'pass', type: 'end', name: '通过', x: 647, y: 396 },
]
function branch(id, target, name, operator, value, priority) {
  const conditionConfig = operator
    ? {
        type: 'group',
        op: 'AND',
        children: [
          {
            type: 'leaf',
            operator,
            leftOperand: {
              kind: 'REFERENCE',
              refType: 'VARIABLE',
              refId: variableId,
              code: score.varCode,
              value: score.varCode,
              label: score.varLabel,
              valueType: 'NUMBER',
              resolved: true,
            },
            rightOperand: value == null ? null : createLiteralOperand(value, 'NUMBER'),
          },
        ],
      }
    : null
  const conditionExpression = conditionConfig ? previewConditionTreeExpression(conditionConfig).expression : ''
  return { id, source: 'score', target, name, conditionConfig, conditionExpression, priority }
}
const edges = [
  { id: 'enter', source: 'start', target: 'score', name: '', conditionExpression: '', priority: 10 },
  branch('risk-empty', 'review', '评分缺失', 'is_null', null, 10),
  branch(sample.edgeId, 'reject', '低分拒绝', '<', 450, 20),
  branch('risk-pass', 'pass', '其余通过', null, null, 30),
]
const logicflow = convertLegacyModel({ nodes, edges })
logicflow.edges.forEach((edge, i) => {
  edge.id = edges[i].id
  Object.assign(edge.properties, { conditionConfig: edges[i].conditionConfig, conditionName: edges[i].name })
})
const revision = {
  id: revisionId,
  definitionId,
  state: 'DRAFT',
  revisionNo: 7,
  lockVersion: sample.lockVersion,
  modelJson: JSON.stringify({ nodes, edges, logicflow }),
  createTime: '2026-12-17 10:00:00',
}
const model = {
  id: modelId,
  projectId,
  projectName: project.projectName,
  scope: 'PROJECT',
  modelCode: 'fraudDemo',
  modelName: '反欺诈评分模型',
  modelFormat: 'ONNX',
  modelType: 'NEURAL_NET',
  currentVersion: 1,
  status: 1,
  inputFields: [{ id: '4101', modelId, fieldName: 'features', fieldLabel: '申请特征', fieldType: 'NUMBER' }],
  outputFields: [
    {
      id: '4102',
      modelId,
      fieldName: 'fraudScore',
      fieldLabel: '反欺诈评分',
      fieldType: 'NUMBER',
      varId: variableId,
      refType: 'VARIABLE',
      scriptName: 'fraudScore',
    },
  ],
}
const record = {
  id: '71',
  projectId,
  projectCode: project.projectCode,
  ruleId: definitionId,
  ruleCode: rule.ruleCode,
  ruleName: rule.ruleName,
  modelType: 'FLOW',
  traceId,
  source: 'SERVER',
  success: 1,
  executeTimeMs: 51,
  inputParams: JSON.stringify({ fraudScore: 325 }),
  outputResult: JSON.stringify({ decision: 'REJECT' }),
  createTime: '2026-12-17 09:31:15',
}
const page = (records) => ({ records, total: records.length })
const base = '/rule/definition/' + definitionId
const data = new Map([
  [base, rule],
  ['/rule/definition/detail/' + definitionId, { ...rule, inputFieldsJson: [], outputFieldsJson: [] }],
  ['/rule/variable/' + variableId, score],
  [base + '/revisions', [revision]],
  [base + '/revisions/' + revisionId, revision],
  [base + '/revisions/current-draft', revision],
  [
    base + '/reference-catalog',
    {
      status: 'AVAILABLE',
      referenceNamespace: 'LOCAL',
      localEditingAllowed: true,
      executionIdentity: { definitionId, sourceType: 'REVISION', sourceId: revisionId },
      variables: [score],
      models: [model],
      functions: [],
      objectTree: [],
      rules: [],
      apis: [],
      lists: [],
      diagnostics: [],
    },
  ],
  ['/rule/definition/content/' + definitionId, revision],
  ['/rule/definition/list', page([rule])],
  ['/rule/definition/project-list/' + projectId, page([rule])],
  ['/rule/variable/project/' + projectId, [score]],
  ['/rule/variable/list', page([score])],
  ['/rule/model/project/' + projectId + '/all', [model]],
  ['/rule/model/' + modelId, model],
  ['/rule/model/testParams/' + modelId, {}],
  ['/rule/console/accounts/project-options', [project]],
  ['/rule/project/' + projectId, project],
  ['/rule/project/list', page([project])],
  ['/rule/log/list', page([record])],
  ['/rule/log/' + record.id, record],
  ['/rule/list/library', page([])],
])
export function snapshot() {
  return revision
}
export async function adapter(config) {
  const path = config.url
  let result = data.get(path)
  const read = config.method === 'get'
  if (path === '/rule/test-schema' && config.method === 'post') {
    const body = JSON.parse(config.data)
    const requested = body.executionSource || body
    result = {
      executionIdentity: {
        definitionId,
        sourceType: requested.sourceType,
        sourceId: requested.sourceId,
        lockVersion: requested.lockVersion,
        baseSourceType: requested.baseSourceType,
        baseSourceId: requested.baseSourceId,
      },
      inputs: [
        {
          refType: 'VARIABLE',
          refId: variableId,
          scriptName: score.scriptName,
          label: score.varLabel,
          valueType: score.varType,
        },
      ],
      sampleParams: { fraudScore: 450 },
      diagnostics: [],
    }
  } else if (!read) throw Error('离线预览未连接服务端，未执行该操作')
  if (result === undefined) result = path.endsWith('/list') ? page([]) : []
  const { code, message } = PLATFORM_CODES.SUCCESS
  return { status: 200, headers: {}, config, data: JSON.stringify({ code, message, success: true, data: result }) }
}
