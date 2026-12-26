import { SIDEBAR_MENUS } from '@/layout/layoutState'
import { filterMenus, hasPermission } from '@/security/permissionState'
import { moduleViews } from '@/security/builtinPermissions'
import { listProjects } from '@/api/project'
import { listDefinitions, listProjectDefinitions, listRuleRevisions } from '@/api/definition'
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
import { routeSupportsProjectContext } from '@/utils/projectContext'
import { check, engineId, pick, scopeOf, summaryOnly, unwrap } from './engineSafety'
import { engineTopics, matchingRuleModels } from './engineTopics'
import { availableDemo, menuLink } from './engineDemos'

const normalize = text => text.toLowerCase().replace(/\s+/g, '')

function relevance(query, menu, topic, task) {
  if (!query) return 1
  if (query.startsWith('/')) return menu.index === query ? 100 : 0
  const terms = [menu.label, topic.skill, ...topic.terms, ...(task?.terms || [])].map(normalize)
  if (terms.includes(query)) return 100
  // “帮我演示怎么新建规则”优先命中完整任务，弱匹配仍可按原有用途检索。
  const lengths = terms.filter(term => term.length >= 2 && query.includes(term)).map(term => term.length)
  if (lengths.length) return 10 + Math.max(...lengths)
  if (terms.some(term => term.includes(query))) return 2
  return normalize(topic.purpose).includes(query) ? 1 : 0
}

export function navigation({ keyword, projectId }) {
  const q = normalize(String(keyword || ''))
  const scope = projectId ? scopeOf(projectId) : undefined
  const matches = filterMenus(SIDEBAR_MENUS, { hidePublicWhenEmpty: true })
    .filter(menu => !scope || hasPermission(menu.permission, scope))
    .map(menu => {
      const topic = engineTopics[menu.index] || { skill: 'engine-guide', purpose: menu.label, terms: [] }
      const task = topic.tasks?.find(item => item.terms.some(term => q.includes(normalize(term))))
      return { menu, topic, task, score: relevance(q, menu, topic, task) }
    })
    .filter(row => row.score)
    .sort((a, b) => b.score - a.score)
  const pages = matches.map(({ menu: { index, label }, topic, task, score }) => {
    let linkProject = scope?.projectId
    const page = { label, path: index, skill: topic.skill, purpose: topic.purpose }
    // 长串数字在回执正文中会被脱敏。此时单列已授权的项目 ID，不生成失效的筛选地址。
    if (linkProject && routeSupportsProjectContext(index) && summaryOnly(linkProject) !== linkProject) {
      page.projectId = linkProject
      linkProject = undefined
      page.notice = '打开页面后请核对所选项目。'
    }
    page.url = menuLink(index, linkProject)
    // 总览和弱相关结果只给目录，避免把整本手册加入模型上下文。
    if (!q || score < matches[0].score) return page
    if (task) return { ...page, why: task.why, steps: task.steps }
    if (index === '/rule') {
      const models = matchingRuleModels(q)
      if (models.length) page.models = models
    }
    const demo = availableDemo(index, scope)
    if (demo) {
      page.demo = demo.title
      page.demoUrl = menuLink(index, linkProject, demo)
    }
    return { ...page, why: topic.why, steps: topic.steps }
  })
  const next = pages.length
    ? '步骤仅供讲解，按演示主题选用 demoUrl。细节可用 skill_guide 查对应 skill。'
    : '未匹配到可见入口。可缩短业务词或留空查目录，不能据此判断资源不存在。'
  return { data: { pages, next } }
}

// 项目可用规则含已关联的全局规则。候选阶段不加载输入输出字段，保留真实归属和主键。
const pageRules = ({ projectId, ...params }) => projectId
  ? listProjectDefinitions(projectId, { ...params, includeFields: false })
  : listDefinitions(params)
const pageObjects = params => request.get('/rule/dataobject/page', { ...metadataResponse, params })
// 投影白名单的首项是原始编码字段，末两列可指定名称、编码的筛选参数。
const sources = {
  PROJECT: [listProjects, 'projectCode projectName', 'project'],
  RULE: [pageRules, 'ruleCode ruleName modelType currentVersion publishedVersion', 'rule'],
  VARIABLE: [listVariables, 'varCode varLabel varType varSource systemConstant', 'variable'],
  CONSTANT: [listVariables, 'varCode varLabel varType varSource systemConstant', 'constant'],
  DATA_OBJECT: [pageObjects, 'objectCode objectLabel objectType', 'object', 'objectCode'],
  FIELD_VALIDATION: [listFieldValidations, 'validationCode validationName validationType', 'validation', 'keyword', 'keyword'],
  LIST_LIBRARY: [listLibraries, 'listCode listName listType recordCount', 'list', 'keyword', 'keyword'],
  MODEL: [listModels, 'modelCode modelName modelFormat modelVersion', 'model', 'modelName'],
  FUNCTION: [listFunctions, 'funcCode funcName implType returnType', 'function', 'funcLabel'],
  EXPERIMENT: [listExperiments, 'experimentCode experimentName routingMode', 'experiment', 'keyword', 'keyword'],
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
  const { resourceType, keyword } = args
  const code = String(args.code ?? '')
  check(Object.hasOwn(sources, resourceType), '请按目录选择资源类型')
  const [list, keys, module, filter = 'keyword', codeFilter] = sources[resourceType]
  const params = paging(args)
  const scope = params.projectId ? scopeOf(params.projectId) : undefined
  const permissions = ['function', 'validation', 'variable', 'constant', 'object'].includes(module)
    ? moduleViews(module) : module + ':view'
  check(hasPermission(permissions, scope), '无目标资源的查看权限')
  if (resourceType === 'PROJECT') {
    check(!params.projectId, '查询单个项目请使用 project_info')
  }
  if (resourceType === 'VARIABLE') params.standaloneOnly = true
  if (resourceType === 'CONSTANT') params.varSource = 'CONSTANT'
  check(!(keyword && code), '名称和编码请任选一个检索')
  const codeKey = keys.split(' ')[0]
  if (code) params[codeFilter || codeKey] = code
  else if (keyword) params[filter] = keyword
  const result = projected(await unwrap(list(params)), params.pageNum, 'id projectId scope status builtIn ' + keys)
  if (code) {
    // 编码筛选也可能是 LIKE。本页标出逐字相同的记录，不推断跨页或跨项目唯一性。
    const { data } = result
    for (const row of data.records) row.exactCodeMatch = row[codeKey] === code
    data.exactOnPage = data.records.filter(row => row.exactCodeMatch).length
    data.nextPage = data.page * params.pageSize < data.total ? data.page + 1 : null
    if (data.exactOnPage > 1) data.next = '本页有多个同码候选，请核对所属范围和资源 ID。'
    else if (data.nextPage || data.page > 1) data.next = '仅统计本页，核对其他页后再判断编码是否唯一。'
    else if (!data.exactOnPage) data.next = '未找到完全相同的编码，请核对大小写和项目范围。'
  }
  return result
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
