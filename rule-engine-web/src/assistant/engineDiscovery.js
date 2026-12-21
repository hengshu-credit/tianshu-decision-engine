import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { filterMenus, hasPermission } from '@/security/permissionState'
import { moduleViews } from '@/security/builtinPermissions'
import { listProjects } from '@/api/project'
import { listDefinitions, listRuleRevisions } from '@/api/definition'
import { listVariables, listFieldValidations } from '@/api/variable'
import { listLibraries, listRecords } from '@/api/ruleList'
import { listModels } from '@/api/model'
import { listFunctions } from '@/api/function'
import { listExperiments } from '@/api/experiment'
import { listDbDatasources } from '@/api/database'
import { listSftpDatasources } from '@/api/sftp'
import { listDatasources, listApiConfigs } from '@/api/datasource'
import { listBillingConfigs } from '@/api/billing'
import { listGovernanceRequests } from '@/api/governance'
import request from '@/api/request'
import { metadataResponse } from '@/utils/metadataResponse'
import { check, engineId, pick, scopeOf, unwrap } from './engineSafety'

// 页面地址和可见性取自工作台。以下只补充业务用途及对应的手册编号。
const guides = {
  '/ai': ['engine-guide', '引用页面、文件和工具回执'],
  '/dashboard': ['diagnosis', '查看执行概况、趋势和异常分布'],
  '/project': ['project', '核对项目范围、鉴权、SDK 接入和接口说明'],
  '/rule': ['rule-design', '先看修订、字段与血缘，再编辑、校验和发布'],
  '/variable': ['field-source', '字段、常量、数据对象、校验和 MOCK，关联使用 ID 和 refType'],
  '/list': ['lists', '核对名单库、记录类型、有效期及匹配结果'],
  '/datasource': ['external-api', '先配置供应商再配 API、映射、缓存、超时和重试'],
  '/database': ['database', '核对数据源后，在变量来源上绑定只读 SQL 和结果路径'],
  '/sftp': ['sftp', '核对连接池、目录权限、文件与活动日志'],
  '/model': ['model', '核对原件、输入输出、绑定、版本与试算'],
  '/function': ['function', '核对函数参数、实现、返回值、调用者及版本'],
  '/test': ['boundary', '规则与分流实验离线试算、批量测试、订单追踪及生产审批'],
  '/lineage': ['lineage', '查每个节点的上游来源与下游影响，动态脚本须配合运行轨迹'],
  '/experiment': ['experiment', '核对分组、路由、规则版本和测试组外呼策略'],
  '/log': ['diagnosis', '按订单、流水、项目、时间查历史修订、执行路径与耗时'],
  '/billing': ['billing', '按追踪号核对账单、费用、计价策略和供应商成本'],
  '/approval': ['review', '核对申请、变更差异、依赖和校验报告后逐单审核'],
  '/ledger': ['ledger', '关联事件，按业务发生时间记录验证证据与回退方法'],
  '/transfer': ['migration', '迁移前核对依赖、显式绑定、冲突及审批'],
  '/account': ['access', '账户管理只读，仅分析角色、项目例外与最小权限差异'],
  '/system/settings': ['settings', '查看系统配置、品牌、登录和安全策略'],
}

export function navigation({ keyword, projectId }) {
  const q = String(keyword || '').trim().toLowerCase()
  const scope = projectId ? scopeOf(projectId) : undefined
  const pages = filterMenus(SIDEBAR_MENUS, { hidePublicWhenEmpty: true })
    .filter(menu => !scope || hasPermission(menu.permission, scope))
    .map(({ index, label }) => {
      const [skill, purpose] = guides[index] || ['engine-guide', label]
      return { label, path: index, url: location.origin + location.pathname + '#' + index, skill, purpose }
    })
    .filter(row => !q || [row.label, row.path, row.skill, row.purpose].some(v => v.toLowerCase().includes(q)))
  return { data: { pages, next: '用 skill_guide 查询对应 skill，详情须先查真实 ID。' } }
}

// 分页接口各有自己的筛选参数。只投影候选信息，禁止把整行连接配置交给模型。
const pageObjects = params => request.get('/rule/dataobject/page', { ...metadataResponse, params })
const sources = {
  PROJECT: [listProjects, 'projectCode projectName', 'project'],
  RULE: [listDefinitions, 'ruleCode ruleName modelType currentVersion publishedVersion', 'rule'],
  VARIABLE: [listVariables, 'varCode varLabel varType varSource systemConstant', 'variable'],
  CONSTANT: [listVariables, 'varCode varLabel varType varSource systemConstant', 'constant'],
  DATA_OBJECT: [pageObjects, 'objectCode objectLabel objectType', 'object', 'objectCode'],
  FIELD_VALIDATION: [listFieldValidations, 'validationCode validationName validationType', 'validation'],
  LIST_LIBRARY: [listLibraries, 'listCode listName listType recordCount', 'list'],
  MODEL: [listModels, 'modelCode modelName modelFormat modelVersion', 'model', 'modelName'],
  FUNCTION: [listFunctions, 'funcCode funcName implType returnType', 'function', 'funcLabel'],
  EXPERIMENT: [listExperiments, 'experimentCode experimentName routingMode', 'experiment'],
  DATABASE: [listDbDatasources, 'datasourceCode datasourceName dbType', 'database', 'datasourceName'],
  SFTP: [listSftpDatasources, 'datasourceCode datasourceName connectionMode', 'sftp', 'datasourceName'],
  EXTERNAL_DATASOURCE: [listDatasources, 'datasourceCode datasourceName providerName', 'datasource', 'datasourceName'],
  EXTERNAL_API: [listApiConfigs, 'apiCode apiName datasourceId ownerProjectId ownerScope requestMethod', 'datasource', 'apiName'],
  BILLING_CONFIG: [listBillingConfigs, 'billingCode billingName billingTarget targetRefId', 'billing', 'billingCode'],
}
const paging = ({ page, projectId }) => ({
  pageNum: Math.max(1, page || 1), pageSize: 20, ...(projectId ? { projectId: engineId(projectId) } : {}),
})

function projected(result, page, keys) {
  check(Array.isArray(result?.records), '未收到完整的分页清单')
  return { data: { total: result.total, page, records: result.records.map(row => pick(row, keys)) } }
}

export async function searchResources(args) {
  const { resourceType, keyword, code } = args
  check(Object.hasOwn(sources, resourceType), '请按目录选择资源类型')
  const [list, keys, module, filter = 'keyword'] = sources[resourceType]
  const params = paging(args)
  const scope = params.projectId ? scopeOf(params.projectId) : undefined
  const permissions = ['function', 'validation', 'variable', 'constant', 'object'].includes(module)
    ? moduleViews(module) : module + ':view'
  check(hasPermission(permissions, scope), '无目标资源的查看权限')
  if (resourceType === 'PROJECT') {
    check(!params.projectId, '查询单个项目请使用 project_info')
  }
  if (resourceType === 'CONSTANT') params.varSource = 'CONSTANT'
  check(!(keyword && code), '名称和编码请任选一个检索')
  if (keyword || code) params[code && filter !== 'keyword' ? keys.split(' ')[0] : filter] = code || keyword
  return projected(await unwrap(list(params)), params.pageNum, 'id projectId scope status builtIn ' + keys)
}

export async function revisions({ ruleId, page = 1 }) {
  const id = engineId(ruleId)
  const rows = (await unwrap(listRuleRevisions(id))).filter(r => r.state !== 'DELETED')
    .sort((a, b) => b.revisionNo - a.revisionNo)
  return projected({ total: rows.length, records: rows.slice((page - 1) * 20, page * 20) }, page,
    'id definitionId revisionNo state lockVersion compileSuccess governanceRequestId updateTime')
}

export async function drafts(args) {
  const params = { ...paging(args), taskScope: 'MINE', status: 'EDITING',
    resourceType: args.resourceType || undefined, keyword: args.keyword || undefined }
  return projected(await unwrap(listGovernanceRequests(params)), params.pageNum,
    'id requestNo resourceType projectId resourceId action status changeSummary updateTime')
}

export async function records(args) {
  const params = { ...paging(args), keyword: args.keyword || undefined }
  return projected(await unwrap(listRecords(engineId(args.listId), params)), params.pageNum,
    'id listId itemType status effectiveTime expireTime')
}
