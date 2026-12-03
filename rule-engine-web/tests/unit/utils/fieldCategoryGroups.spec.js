import { buildFieldTree, fieldCategoryGroups, filterFieldTree } from '@/utils/fieldPicker'
import { buildPickerOptions, buildReferenceCatalog } from '@/utils/referenceCatalog'
import { RULE_MODEL_LABELS } from '@/utils/ruleCallConfig'

const resource = (category, id, metadata) => ({
  id, _refType: category.toUpperCase(), _resource: true, _ref: { category },
  varCode: `id_${id}`, varLabel: `实例 ${id}`, resource: metadata,
})
const groupsFor = items => fieldCategoryGroups(buildFieldTree(items))

test('变量按表单的取值方式归类，同来源合并，缺少类型或未知类型不猜测', () => {
  const sources = ['DERIVED', 'INPUT', 'LIST', 'COMPUTED', 'DB', 'API', 'SFTP', 'ENGINE', 'INPUT', '其他实例名', null]
  const variables = sources.map((varSource, i) => ({ id: i + 1, varCode: `var${i}`, varSource }))
  const groups = groupsFor(buildPickerOptions(buildReferenceCatalog(variables)))
  expect(groups.map(g => g.label)).toEqual(['请求输入', '外数接口', '数据库查询', 'SFTP 文件', '名单匹配', '规则计算结果', '衍生变量', '引擎内部字段'])
  expect(groups[0].roots.map(node => node.key)).toEqual(['VARIABLE:2', 'VARIABLE:9'])
  expect(groups[0].count).toBe(2)
})

test('模型按真实格式分组，即使选择位置只接收输出字段，仍保留字段及所属模型身份', () => {
  const models = ['ONNX', 'PMML', 'ONNX'].map((modelFormat, i) => ({
    id: i + 1, modelCode: `model${i}`, modelName: '同名模型', modelFormat,
    outputFields: [{ id: i + 11, fieldName: 'score', fieldType: 'NUMBER' }],
  }))
  const options = buildPickerOptions(buildReferenceCatalog([], [], models))
  const fields = options.filter(item => item.refType === 'MODEL_OUTPUT')
  for (const items of [options, fields]) {
    const tree = filterFieldTree(buildFieldTree(items), 'NUMBER')
    const groups = fieldCategoryGroups(tree)
    expect(groups.map(g => g.label)).toEqual(['ONNX', 'PMML'])
    expect(groups[0].roots.map(node => node.item._varId)).toEqual([1, 3])
    expect(groups[0].roots.map(node => node.children[0].key)).toEqual(['MODEL_OUTPUT:11', 'MODEL_OUTPUT:13'])
  }
})

test('规则、函数、名单的资源选择和执行入口使用同一业务子类型', () => {
  const ruleTypes = Object.keys(RULE_MODEL_LABELS)
  const rules = ruleTypes.map((modelType, id) => resource('rule', id, { modelType }))
  rules.push({ id: 90, _refType: 'RULE', _ref: { category: 'rule' }, rule: { modelType: 'TREE' } })
  const ruleGroups = groupsFor(rules)
  expect(ruleGroups.map(g => g.label)).toEqual(Object.values(RULE_MODEL_LABELS))
  expect(ruleGroups.find(g => g.key === 'rule:TREE').count).toBe(2)
  const implementations = ['SCRIPT', 'JAVA', 'BEAN']
  const functions = implementations.map((implType, id) => resource('function', id, { implType }))
  functions.push({ _function: true, function: { id: 9, implType: 'JAVA' } })
  expect(groupsFor(functions).map(g => [g.label, g.count])).toEqual([['QL 脚本', 1], ['Java 类', 2], ['Spring Bean', 1]])
  expect(groupsFor(['BLACK', 'WHITE', 'GREY', 'OTHER'].map((listType, id) => resource('list', id, { listType }))).map(g => g.label))
    .toEqual(['黑名单', '白名单', '灰名单', '其他'])
})

test('对象和常量仅按明确的业务类型归类，实例名、可配置分组、缺失标记均不会生成分类', () => {
  const variables = [true, false, null].map((systemConstant, id) => ({ id, varCode: `constant${id}`, varSource: 'CONSTANT', groupLabel: '自定义项目名', systemConstant }))
  const objects = ['INPUT', 'OUTPUT', 'INOUT', null].map((objectType, id) => ({
    object: { id, objectCode: `Object${id}`, objectLabel: '同名对象', objectType },
    variables: [{ id: id + 10, varCode: 'name', varType: 'STRING' }],
  }))
  const options = buildPickerOptions(buildReferenceCatalog(variables, objects))
  expect(groupsFor(options).map(g => g.label)).toEqual(['系统常量', '自定义常量', '输入对象', '输出对象', '输入输出'])
  expect(groupsFor(options.filter(item => item.refType === 'DATA_OBJECT')).map(g => g.label)).toEqual(['输入对象', '输出对象', '输入输出'])
  expect(groupsFor([resource('external', 20, { apiName: '接口名称' }), resource('database', 21, { datasourceName: '数据库名称' })])).toEqual([])
})
