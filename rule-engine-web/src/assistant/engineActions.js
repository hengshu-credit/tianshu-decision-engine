// 工具只提供强类型操作和预览。实际读写复用天枢 API，模型不能指定 URL、请求方法或业务账号。
import { ElMessageBox } from 'element-plus'
import { engineService, mcpRequest } from './mcp'
import { actionNames, isQuery } from './engineGuide'
import { changeScorecard, checkScoreBindings, scorecardBindings } from './engineScorecard'
import { getCurrentUser, isProjectPermission } from '@/security/permissionState'
import { createExactNumber, parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { discardLedgerDraft } from '@/api/ledger'
import { deleteMockRule } from '@/api/testData'
import { cancelTestRun } from '@/api/testRuns'
import { restoreEngineRequest, restoreEngineRuleCreate, restoreEngineRuleDraft } from '@/api/assistant'
import { emptyExecution, validateExecution } from '@/utils/apiExecution'
import { maskExternal, publicUrl } from '@/utils/externalPreview'
import { buildJdbcUrl } from '@/utils/databaseJdbc'
import { newLedgerContent } from '@/utils/ledger'
import { loadBillingCatalog, previewCharge } from '@/api/billingControl'
import { byId, newPlan, prepareSnapshot } from '@/views/billing/billingControl'
import {
  deleteResource,
  getWorkspaceDraft,
  saveGovernanceDraft,
  getGovernanceRequest,
  preflightGovernanceRequest,
  submitGovernanceRequest,
  createResourceDraft,
} from '@/api/governance'
import { getProject, createProject, updateProject } from '@/api/project'
import { reviewSnapshot, decideReview } from '@/api/assistant'
import {
  listRuleRevisions,
  getDefinition,
  createDefinition,
  getRuleRevision,
  preflightRuleRevision,
  submitRuleRevision,
  saveDesignerDraft,
  compareVersions,
} from '@/api/definition'
import {
  listFieldValidations,
  updateFieldValidationDraft,
  getVariable,
  createVariable,
  updateVariable,
  createFieldValidationDraft,
} from '@/api/variable'
import { loadDataObjectAggregate, createOrUpdateDataObject } from '@/api/dataObject'
import {
  getDatasource,
  createDatasource,
  updateDatasource,
  getApiConfig,
  previewApiConfigRequest,
  createApiConfig,
  updateApiConfig,
} from '@/api/datasource'
import { getLibrary, createLibraryDraft, updateLibraryDraft, stageRecordChange } from '@/api/ruleList'
import {
  listBillingConfigs,
  createBillingConfigDraft,
  updateBillingConfigDraft,
  getApiBillingPolicy,
} from '@/api/billing'
import { getDbDatasource, createDbDatasource, updateDbDatasource } from '@/api/database'
import { getSftpDatasource, createSftpDatasource, updateSftpDatasource } from '@/api/sftp'
import { getFunctionById, createFunction, updateFunction } from '@/api/function'
import { getExperiment, saveExperiment } from '@/api/experiment'
import { getModel, updateModel } from '@/api/model'
import { getArtifactDetail } from '@/api/artifact'
import { saveMockRule, listMockRules, previewMockRule } from '@/api/testData'
import { check, plain, secret, dangerous, engineId, assertArguments, summaryOnly, pick, scopeOf, requireAction, same, unwrap } from './engineSafety'
import { inspectTest, prepareTest, testEvidence, testSchema, searchTests } from './engineTestRuns'
import { navigation, searchResources, revisions, records, drafts } from './engineDiscovery'
import { getSystemSettings } from '@/api/systemSettings'
import {
  getConsoleAccount,
  listConsoleOperationLogs,
} from '@/api/consoleAccount'
import { getLedgerVersions, saveLedgerDraft } from '@/api/ledger'
import { exportResourceTransfer, previewResourceTransfer, getTransferLogLineage } from '@/api/transfer'
import { executeTransferTask, startActivity } from '@/api/transferTask'

export { engineId, assertArguments, summaryOnly, testEvidence }

function viewDiff(before, changes) {
  return Object.entries(changes)
    .filter(([k, v]) => JSON.stringify(before[k]) !== JSON.stringify(v))
    .map(([field, after]) => ({ field, before: before[field] ?? null, after }))
}
const readMap = {
  inspect_navigation: navigation,
  inspect_resources: searchResources,
  inspect_revisions: revisions,
  inspect_records: records,
  inspect_drafts: drafts,
  inspect_tests: searchTests,
  inspect_test_schema: testSchema,
  inspect_rates: async (a) => {
    const catalog = await unwrap(loadBillingCatalog())
    const scoped = (values) =>
      (values || []).filter(
        (r) => !a.projectId || String(r.projectId) === String(a.projectId) || String(r.projectId) === '0',
      )
    return {
      data: {
        plans: scoped(catalog.plans).map((row) =>
          pick(row, 'id projectId code name method basis standard tiers stages version'),
        ),
        policies: scoped(catalog.policies).map((row) =>
          pick(
            row,
            'id projectId code name scope productType apiId authId planId planVersion settlement priceMode enabled',
          ),
        ),
        products: scoped(catalog.products).map((row) =>
          pick(row, 'id projectId productType apiId code name openEnabled'),
        ),
      },
    }
  },
  inspect_quote: (a) =>
    previewCharge({
      authId: engineId(a.authId),
      projectId: engineId(a.projectId),
      apiId: engineId(a.apiId),
      productType: a.productType,
      channel: a.channel,
      date: a.date,
      person: a.person,
      success: a.result !== 'fail',
      hit: a.result === 'hit',
      apiCharged: a.result !== 'fail' && a.apiCharged === true,
    }),
  inspect_artifact: (a) => getArtifactDetail(engineId(a.id)),
  inspect_transfer: (a) => getTransferLogLineage(engineId(a.id)),
  inspect_mock: () => listMockRules(),
  inspect_api_preview: async ({ id, params }) => {
    const key = engineId(id)
    const draft = await unwrap(getWorkspaceDraft('EXTERNAL_API', key))
    const config = draft?.draftSnapshotJson ? parseMetadataResponse(draft.draftSnapshotJson) : await unwrap(getApiConfig(key))
    check(String(config?.id) === key, '接口与草稿不一致')
    const { projectId } = await unwrap(getDatasource(engineId(config.datasourceId)))
    requireAction('datasource:test', projectId)
    const plan = await unwrap(previewApiConfigRequest(key, { config, params: params || {} }))
    check(plan?.networkCalled === false, '未取得无网络调用的请求预览证据')
    return { data: { id: key, draftId: draft?.id, networkCalled: false, method: plan.method,
      contentType: plan.contentType, url: publicUrl(plan.url), query: maskExternal(plan.query),
      body: maskExternal(plan.body), steps: Object.keys(plan.steps || {}), notice: '仅组装请求，未验证供应商响应或鉴权' } }
  },
  inspect_database: async (a) => ({
    data: pick(
      await unwrap(getDbDatasource(engineId(a.id))),
      'id projectId scope datasourceCode datasourceName dbType connectionMode port databaseName maxPoolSize minIdle connectionTimeoutMs idleTimeoutMs status',
    ),
  }),
  inspect_sftp: async (a) => ({
    data: pick(
      await unwrap(getSftpDatasource(engineId(a.id))),
      'id projectId scope datasourceCode datasourceName connectionMode port basePath strictHostKeyChecking connectTimeoutMs maxPoolSize status',
    ),
  }),
  inspect_source: async (a) => ({
    data: pick(
      await unwrap(getDatasource(engineId(a.id))),
      'id projectId datasourceCode datasourceName providerName protocol authType status',
    ),
  }),
  inspect_settings: async (a) => {
    const data = await unwrap(getSystemSettings())
    return {
      data:
        a.section === 'brand'
          ? pick(data.brand, 'systemName subtitle')
          : pick(
              data.access,
              'singleSessionEnabled passwordRecoveryEnabled registrationEnabled verificationTtlMinutes passwordResetTtlMinutes',
            ),
    }
  },
  inspect_account: async (a) => {
    const account = await unwrap(getConsoleAccount(engineId(a.id)))
    const data = pick(account,
      'id roleIds projectIds projectAccessMode globalEditable globalAccessible permissionOverrides projectPermissionOverrides')
    if (a.overrides && Object.keys(a.overrides).length)
      data.suggestion = permissionChange(account, { ...a, accountId: a.id }).preview
    return { data }
  },
  inspect_audit: (a) =>
    listConsoleOperationLogs({
      pageNum: Math.min(1000, Math.max(1, a.pageNum || 1)),
      pageSize: Math.min(30, Math.max(1, a.pageSize || 15)),
    }),
  inspect_ledger: (a) => getLedgerVersions(engineId(a.id)),
  inspect_pricing: (a) => getApiBillingPolicy(engineId(a.apiId)),
  inspect_compare: (a) => compareVersions(engineId(a.id), engineId(a.leftVersion), engineId(a.rightVersion)),
}
export async function inspectNative(name, args) {
  if (name.startsWith('inspect_model_') || name.startsWith('inspect_python_')) {
    const { inspectModelAction } = await import('./modelOperations')
    return inspectModelAction(name, args)
  }
  if (name === 'inspect_test') return inspectTest(args)
  check(Object.hasOwn(readMap, name), '未登记的查询')
  return summaryOnly(await unwrap(readMap[name](args)))
}

function findVisible(list) {
  return async (id, projectId) => {
    for (let pageNum = 1; pageNum <= 20; pageNum++) {
      const data = await unwrap(list({ pageNum, pageSize: 50, ...(projectId ? { projectId } : {}) }))
      const rows = data?.records || []
      const found = rows.find((row) => String(row.id) === id)
      if (found) return { data: found }
      if (!rows.length || Number(data.total) <= pageNum * 50) break
    }
    throw Error('可见清单中没有找到该 ID，请在原页面核实项目及配置')
  }
}
const bindings = {
  project: {
    type: 'PROJECT',
    permission: 'project',
    read: getProject,
    create: createProject,
    update: updateProject,
    keys: 'projectName projectCode description',
  },
  variable: {
    type: 'VARIABLE',
    permission: 'variable',
    read: getVariable,
    create: createVariable,
    update: updateVariable,
    keys: 'varCode varLabel varType varSource sourceConfig defaultValue exampleMode exampleValue mockRuleId recordResult valueRange description sortOrder',
  },
  constant: {
    type: 'VARIABLE',
    permission: 'constant',
    read: getVariable,
    create: createVariable,
    update: updateVariable,
    keys: 'varCode varLabel varType varSource defaultValue description',
  },
  object: {
    type: 'DATA_OBJECT',
    permission: 'object',
    read: async id => ({ data: await loadDataObjectAggregate(id) }),
    create: createOrUpdateDataObject,
    update: createOrUpdateDataObject,
    keys: 'objectCode objectLabel objectType lazyLoadReferences fields',
  },
  validation: {
    type: 'FIELD_VALIDATION',
    permission: 'validation',
    read: findVisible(listFieldValidations),
    create: createFieldValidationDraft,
    update: updateFieldValidationDraft,
    keys: 'validationCode validationName validationType validationValue errorMessage description',
  },
  list: {
    type: 'LIST_LIBRARY',
    permission: 'list',
    read: getLibrary,
    create: createLibraryDraft,
    update: updateLibraryDraft,
    keys: 'listName listType listCode description',
  },
  billing: {
    type: 'BILLING_CONFIG',
    permission: 'billing',
    read: findVisible(listBillingConfigs),
    create: createBillingConfigDraft,
    update: updateBillingConfigDraft,
    keys: 'billingCode billingName billingTarget targetRefId chargeType unitPrice currency effectiveTime expireTime description',
  },
  database: {
    type: 'DATABASE',
    permission: 'database',
    read: getDbDatasource,
    create: createDbDatasource,
    update: updateDbDatasource,
    keys: 'datasourceCode datasourceName dbType connectionMode host port databaseName username maxPoolSize minIdle connectionTimeoutMs idleTimeoutMs description',
  },
  sftp: {
    type: 'SFTP',
    permission: 'sftp',
    read: getSftpDatasource,
    create: createSftpDatasource,
    update: updateSftpDatasource,
    keys: 'datasourceCode datasourceName connectionMode host port username basePath connectTimeoutMs sessionTimeoutMs socketTimeoutMs maxPoolSize minIdle borrowTimeoutMs idleTimeoutMs maxFileSizeBytes fileNameEncoding description',
  },
  source: {
    type: 'EXTERNAL_DATASOURCE',
    permission: 'datasource',
    read: getDatasource,
    create: createDatasource,
    update: updateDatasource,
    keys: 'datasourceCode datasourceName providerName protocol baseUrl authType description',
  },
  api: {
    type: 'EXTERNAL_API',
    permission: 'datasource',
    read: getApiConfig,
    create: createApiConfig,
    update: updateApiConfig,
    keys: 'datasourceId apiCode apiName requestMethod endpointUrl contentType requestMode requestObjectId responseObjectId executionConfig timeoutMs connectTimeoutMs readTimeoutMs retryCount retryIntervalMs responseCacheSeconds exceptionStrategy fallbackValue description',
  },
  function: {
    type: 'FUNCTION',
    permission: 'function',
    read: getFunctionById,
    create: createFunction,
    update: updateFunction,
    keys: 'funcCode funcName description paramsJson returnType implType implScript',
  },
  experiment: {
    type: 'EXPERIMENT',
    permission: 'experiment',
    read: getExperiment,
    create: saveExperiment,
    update: saveExperiment,
    keys: 'experimentCode experimentName description routingMode routingErrorPolicy testRoutingMode requestKeyPath inputValidationConfig testExclusive groups',
  },
  model: {
    type: 'MODEL', permission: 'model', read: getModel, update: updateModel,
    keys: 'description executionTimeoutMs preloadOnStartup',
  },
}
function approvedChanges(changes, allowed) {
  check(plain(changes) && Object.keys(changes).length, '缺少修改内容')
  const values = pick(changes, allowed)
  check(Object.keys(values).length === Object.keys(changes).length, '包含不支持的字段，请在原生页面调整')
  return values
}
// 编辑集合只覆盖明确指定的行。缺失项保持原状，避免部分上下文覆盖整张配置。
function patchRows(rows, updates, allowed) {
  check(Array.isArray(rows) && Array.isArray(updates) && updates.length, '请按 ID 提供待修改的行')
  const result = [...rows]
  const seen = new Set()
  for (const row of updates) {
    const { id, ...delta } = row
    const key = engineId(id)
    const index = rows.findIndex(item => String(item.id) === key)
    check(index >= 0 && !seen.has(key), '子项不属于目标或重复，请重新读取配置')
    seen.add(key)
    result[index] = { ...rows[index], ...approvedChanges(delta, allowed) }
  }
  return result
}

async function experimentGroups(groups) {
  check(Array.isArray(groups) && groups.length, '请提供分组和对应的规则 ID')
  const rules = new Map()
  const result = []
  for (const group of groups) {
    const id = engineId(group.ruleId)
    if (!rules.has(id)) rules.set(id, await unwrap(getDefinition(id)))
    const rule = rules.get(id)
    check(String(rule?.id) === id && rule.ruleCode, '分组引用的规则不可用')
    check(!group.ruleCode || group.ruleCode === rule.ruleCode, '规则编码与绑定 ID 不一致')
    result.push({ ...group, ruleCode: rule.ruleCode, sortOrder: group.sortOrder ?? result.length })
  }
  return result
}

async function prepareResource(kind, args) {
  const { type, permission, read, create, update, keys } = bindings[kind]
  const id = args.id ? engineId(args.id) : null
  const changes = approvedChanges(args.changes, keys)
  check(id ? update && read : create, '此类型请在原生页面修改，或用助手准备新草稿')
  const load = async () => {
    if (!id) return {}
    const draft = await unwrap(getWorkspaceDraft(type, id))
    const raw = draft?.draftSnapshotJson
      ? parseMetadataResponse(draft.draftSnapshotJson)
      : await unwrap(read(id, args.projectId))
    const before = raw
    check(
      before && String(before.id) === id && !before.systemConstant && !before.builtIn,
      '目标不可修改或无法核实',
    )
    return { before, draft: draft?.draftSnapshotJson ? draft : null }
  }
  const snapshot = await load()
  const before = snapshot.before || {}
  const project =
    kind === 'project'
      ? id
      : kind === 'api'
        ? (await unwrap(getDatasource(engineId(before.datasourceId || changes.datasourceId))))?.projectId
        : id
          ? before.projectId || before.ownerProjectId
          : args.projectId
  const p = project && String(project) !== '0' ? engineId(project) : null
  if ((id || kind === 'api') && args.projectId)
    check(String(args.projectId) === String(p || 0), '所选项目与资源所属项目不一致')
  if (!id && kind !== 'project')
    check(p || args.projectId === '0', '请明确项目 ID，创建全局资源使用项目 0')
  requireAction(permission + ':' + (id ? 'edit' : 'create'), p)
  if (id)
    check(
      ![
        'varCode',
        'objectCode',
        'funcCode',
        'datasourceCode',
        'projectCode',
        'listCode',
        'billingCode',
        'experimentCode',
        'apiCode',
        'datasourceId',
        'varSource',
        'validationCode',
      ].some((k) => Object.hasOwn(changes, k) && JSON.stringify(changes[k]) !== JSON.stringify(before[k])),
      '仅修改原有属性，关联、编码及集合变更请使用原生页面',
    )
  if (kind === 'api') {
    const base = before.executionConfig ? parseMetadataResponse(before.executionConfig) : emptyExecution()
    const patch = changes.executionConfig ?? {}
    check(plain(patch), '请用 V2 对象填写 executionConfig')
    const spec = { ...base, ...patch }
    const issue = validateExecution(spec, changes.requestMode || before.requestMode || 'SYNC')
    check(!issue, issue)
    if (!before.executionConfig || Object.hasOwn(changes, 'executionConfig')) {
      check(JSON.stringify(maskExternal(patch)) === JSON.stringify(patch), '外数敏感参数请在原页面配置')
      changes.executionConfig = JSON.stringify(spec)
    }
    if (!id) check(changes.apiCode && changes.apiName && changes.endpointUrl, '请填写接口编码、名称和地址')
  }
  if (kind === 'object' && id && changes.fields)
    changes.fields = patchRows(before.fields, changes.fields,
      'varLabel varType mockRuleId exampleMode exampleValue sourcePath sourceConfig recordResult refObjectId refVariableId lazyReference')
  if (kind === 'experiment' && changes.groups) {
    const groups = id ? patchRows(before.groups, changes.groups,
      'groupName trafficRatio conditionValue conditionConfig invokeExternalSource status') : changes.groups
    changes.groups = await experimentGroups(groups)
  }
  if (kind === 'constant' || kind === 'variable') {
    const source = before.varSource || changes.varSource || (kind === 'constant' ? 'CONSTANT' : 'INPUT')
    check((source === 'CONSTANT') === (kind === 'constant'), '请按变量或常量的真实类型操作')
    if (!id) changes.varSource = source
  }
  if (kind === 'function')
    check(
      (before.implType || changes.implType) === 'SCRIPT' &&
        (!changes.implType || changes.implType === 'SCRIPT'),
      '原生函数必须使用天枢原生配置入口',
    )
  if (kind === 'billing')
    check(
      ['COUNT', 'DURATION', 'SUCCESS'].includes(changes.chargeType || 'COUNT') &&
        changes.unitPrice !== '' &&
        changes.unitPrice !== null &&
        Number(changes.unitPrice ?? before.unitPrice) >= 0,
      '请提供有效的计价方式及非负单价',
    )
  const defaults = ['project', 'experiment', 'api'].includes(kind)
    ? { projectId: p }
    : { ...scopeOf(p), projectId: p || 0 }
  const data = { ...(!id ? { ...defaults, status: 1 } : before), ...changes }
  if (kind === 'project') delete data.projectId
  if (['sftp', 'database', 'source'].includes(kind) && !id)
    check(data.datasourceCode?.trim() && data.datasourceName?.trim(), '请提供数据源名称和编码')
  if (kind === 'sftp') check(data.host?.trim() && data.username?.trim(), '请填写 SFTP 主机及连接用户名，密码和私钥仅在业务页配置')
  if (kind === 'database' && (!id || ['host', 'port', 'databaseName', 'dbType'].some(k => Object.hasOwn(changes, k)))) {
    check(!id || !before.jdbcUrl || before.jdbcUrl === buildJdbcUrl(before), '当前使用自定义 JDBC URL，请在数据库详情核对连接目标')
    check(!id || !changes.dbType || changes.dbType === before.dbType, '切换数据库类型请在详情核对驱动与扩展参数')
    check(Number.isInteger(data.port) && data.port > 0 && data.port < 65536 &&
      !/[?;#/@\\\s&]/.test(data.host) && !/[?;#/@\\&]/.test(data.databaseName || ''), '请核对主机、端口和库名，不允许附带 URL 参数')
    const url = buildJdbcUrl(data)
    check(url, '请补全数据库类型、主机、端口和库名，自定义 JDBC URL 请在原页确认')
    data.jdbcUrl = changes.jdbcUrl = url
  }
  const diff = viewDiff(before, changes)
  check(diff.length, '配置没有变化')
  return {
    preview: { type, id, projectId: p, scope: data.scope, changes: diff },
    async commit(guard) {
      same(snapshot, await load())
      if (kind === 'experiment' && changes.groups) same(changes.groups, await experimentGroups(changes.groups))
      guard()
      if (snapshot.draft) {
        check(snapshot.draft.snapshotDigest, '缺少原草稿摘要，请重新打开配置')
        return saveGovernanceDraft(engineId(snapshot.draft.id), {
          snapshotJson: JSON.stringify(data),
          expectedSnapshotDigest: snapshot.draft.snapshotDigest,
          changeSummary: '助手确认修改 ' + type,
        })
      }
      return id ? update(data) : create(data)
    },
  }
}

export function patchDesign(model, changes, bindings) {
  check(Array.isArray(changes) && changes.length > 0 && changes.length <= 25, '需要 1 至 25 个局部路径')
  const seen = []
  for (const change of changes) {
    check(plain(change), '变更必须为对象')
    const { path, before, after } = change
    check(Array.isArray(path) && path.length > 0 && path.length <= 30, '路径必须为字段名和数组下标组成的数组')
    check(!seen.some(prior => prior.slice(0, path.length).every((part, i) => part === path[i])),
      '不能重复或交叉修改同一位置，向同一列表新增多项请使用 after 数组')
    seen.push(path)
    if (change.op !== undefined) {
      check(bindings, '结构化评分操作需要先加载当前规则的引用目录')
      changeScorecard(model, change, bindings)
      continue
    }
    check(
      [before, after].every((v) => v === null || ['string', 'number', 'boolean'].includes(typeof v)),
      '局部路径不能覆盖整张图，评分卡新增用 op:append，绑定变量用 op:bind',
    )
    let node = model
    for (const k of path) {
      check(
        (Array.isArray(node) ? Number.isInteger(k) : typeof k === 'string') &&
          !dangerous(String(k)) &&
          !secret.test(k) &&
          node != null &&
          typeof node === 'object' &&
          Object.hasOwn(node, k),
        '设计路径已变化，请重新读取修订',
      )
      check(
        node.kind !== 'REFERENCE' &&
        !/(^id$|Id$|^_varId$|^_?refType$|^scriptVarRefs$|^projectCode$|^varCode$|^modelCode$|^scriptName$|^lockVersion$)/i.test(
          String(k),
        ),
        '不能直接改引用 ID、编码和版本，评分卡换绑请用 op:bind',
      )
      node = node[k]
    }
    same(node, before)
    if (path.length === 1 && path[0] === 'initialScore') check(Number.isFinite(after), '初始分必须是有效数值')
    check(before !== after, '修改前后相同')
    const parent = path.slice(0, -1).reduce((obj, k) => obj[k], model)
    parent[path.at(-1)] = after
  }
  if (bindings) checkScoreBindings(model)
  return model
}
async function design(args) {
  const target = engineId(args.ruleId),
    rid = engineId(args.revisionId)
  const get = async () => unwrap(getRuleRevision(target, rid))
  const original = await get()
  check(
    original && String(original.definitionId) === target && String(original.id) === rid,
    '修订不属于当前规则',
  )
  const bindings = Array.isArray(args.changes) && args.changes.some(row => row?.op !== undefined)
    ? await scorecardBindings(target, rid) : null
  const model = patchDesign(parseExactJson(original.modelJson), args.changes, bindings)
  const body = {
    sourceType: 'REVISION',
    sourceId: rid,
    saveMode: 'NEW',
    modelJson: stringifyExactJson(model),
    requestId: Array.from(crypto.getRandomValues(new Uint8Array(16)), (n) =>
      n.toString(16).padStart(2, '0'),
    ).join(''),
  }
  return {
    preview: {
      ruleId: target,
      revisionId: rid,
      revisionNo: original.revisionNo,
      lockVersion: original.lockVersion,
      changes: args.changes,
      saveMode: '另存新草稿',
    },
    async commit(guard) {
      await bindings?.verify()
      same(original, await get())
      guard()
      return saveDesignerDraft(target, body)
    },
  }
}

export function permissionChange(account, args) {
  const target = engineId(args.accountId)
  check(
    String(account.id ?? account.userId) === target && String(getCurrentUser()?.userId) !== target,
    '不能调整本人的权限或未核实的账户',
  )
  check(!account.superAdmin && !account.roleCodes?.includes('SUPER_ADMIN'), '不能调整超级管理员')
  const fields =
    'roleIds projectIds projectAccessMode globalAccessible globalEditable permissionOverrides projectPermissionOverrides'
  const next = pick(account, fields)
  if (plain(next.projectPermissionOverrides)) next.projectPermissionOverrides = { ...next.projectPermissionOverrides }
  check(
    Object.keys(next).length === 7 &&
      Array.isArray(next.roleIds) &&
      Array.isArray(next.projectIds) &&
      plain(next.permissionOverrides) &&
      plain(next.projectPermissionOverrides),
    '权限快照不完整，请前往账户管理',
  )
  const p = args.projectId ? engineId(args.projectId) : null
  check(
    !p || next.projectAccessMode === 'ALL' || next.projectIds.some((id) => String(id) === p),
    '项目不在该账户授权范围内',
  )
  check(plain(args.overrides) && Object.keys(args.overrides).length > 0, '请指定授权差异')
  const before = p ? next.projectPermissionOverrides[p] || {} : next.permissionOverrides
  const changed = { ...before }
  for (const [code, effect] of Object.entries(args.overrides)) {
    check(['ALLOW', 'DENY', 'INHERIT'].includes(effect), '不支持的授权方式')
    check(
      /^(variable|constant|validation|mock|object|rule|project|experiment|model|function|sftp|datasource|database|lineage|ledger|list):(view|edit|create)$/.test(
        code,
      ) &&
        (!p || isProjectPermission(code)),
      '高风险权限请交由原账户与角色管理页面单独复核',
    )
    requireAction(code, p)
    if (effect === 'INHERIT') delete changed[code]
    else changed[code] = effect
  }
  if (p) next.projectPermissionOverrides = { ...next.projectPermissionOverrides, [p]: changed }
  else next.permissionOverrides = changed
  return { next, preview: { accountId: target, projectId: p, changes: viewDiff(before, args.overrides) } }
}
async function settings(args) {
  requireAction('system:edit')
  const changes = approvedChanges(
    args.changes,
    'registrationEnabled passwordRecoveryEnabled singleSessionEnabled passwordResetTtlMinutes verificationTtlMinutes',
  )
  const load = async () => {
    const current = await unwrap(getSystemSettings())
    const work = await unwrap(getWorkspaceDraft('SYSTEM_SETTING', '3'))
    return {
      base: work?.draftSnapshotJson ? parseMetadataResponse(work.draftSnapshotJson) : current.access,
      draft: work?.draftSnapshotJson ? work : null,
    }
  }
  const snap = await load()
  const diff = viewDiff(snap.base, changes)
  check(diff.length && diff.every((c) => typeof c.after === typeof c.before), '参数类型有误或没有变化')
  const next = { ...snap.base, ...changes }
  return {
    preview: { section: '登录与安全', changes: diff },
    async commit(guard) {
      same(snap, await load())
      guard()
      return snap.draft
        ? saveGovernanceDraft(engineId(snap.draft.id), {
            snapshotJson: JSON.stringify(next),
            expectedSnapshotDigest: snap.draft.snapshotDigest,
            changeSummary: '助手确认修改登录安全策略',
          })
        : createResourceDraft('SYSTEM_SETTING', next, 'UPDATE', { changeSummary: '助手确认修改登录安全策略' })
    },
  }
}
async function migration(args, file) {
  check(file?.name?.toLowerCase().endsWith('.zip'), '请从本机选择配置迁移 ZIP')
  const project = engineId(args.projectId)
  requireAction('transfer:import', project)
  const options = {
    targetScope: 'PROJECT',
    targetProjectId: project,
    createProject: false,
    publishRules: false,
    updateFunctions: false,
    variablePolicy: 'REUSE',
    resourcePolicy: 'SUFFIX',
    suffix: '_imported',
    projectBindings: {},
    resourceBindings: {},
    fieldBindings: {},
    versionBindings: {},
    resourceActions: {},
    overwriteSelection: {},
  }
  const load = () => unwrap(previewResourceTransfer(file, options, startActivity('助手预检配置包', true)))
  const preview = await load()
  const ready =
    preview.packageDigest &&
    !preview.modelScanIssue &&
    !preview.issues?.length &&
    !preview.errors?.length &&
    !preview.overwriteCandidates?.length &&
    preview.ready !== false
  return {
    preview: { file: file.name, projectId: project, submitAllowed: Boolean(ready), ...summaryOnly(preview) },
    blocked: ready ? '' : '需在原迁移页面核对冲突、覆盖或依赖，不会提交',
    async commit(guard) {
      check(ready, '迁移预检未通过')
      const fresh = await load()
      same(preview.packageDigest, fresh.packageDigest)
      check(
        !fresh.modelScanIssue &&
          !fresh.issues?.length &&
          !fresh.errors?.length &&
          !fresh.overwriteCandidates?.length &&
          fresh.ready !== false,
        '预检结果已变化',
      )
      guard()
      return executeTransferTask(
        { operation: 'PLAN_SUBMIT', digest: preview.packageDigest, options },
        file,
        startActivity('助手提交迁移审批'),
      )
    },
  }
}

async function pricing(kind, args) {
  const id = args.id ? engineId(args.id) : null
  const projectId = String(args.projectId) === '0' ? 0 : engineId(args.projectId)
  requireAction('billing:' + (id ? 'edit' : 'create'), projectId)
  const plan = kind === 'plan'
  const changes = approvedChanges(
    args.changes,
    plan
      ? 'code name method basis standard tiers stages timed timedPrice discountDates first limit identity firstPrice hitKey billingFlag'
      : 'code name scope authId productType apiId planId enabled settlement priceMode percent hard calls paid people personKey period',
  )
  if (changes.billingFlag) {
    check(/^[A-Za-z_]+[:#-][1-9]\d*$/.test(changes.billingFlag), '计费标记必须选择真实的输出字段')
    changes.apiKey = changes.billingFlag
    delete changes.billingFlag
  }
  async function load() {
    const catalog = await unwrap(loadBillingCatalog())
    const current = id ? byId(plan ? catalog.plans : catalog.policies, id) : null
    if (id) {
      check(current && String(current.projectId) === String(projectId), '方案归属不符或不可见')
      const existing = await unwrap(getWorkspaceDraft('BILLING_POLICY', id))
      check(!existing?.id, '已有工作草稿，请从草稿与审批继续操作')
      check(
        !['authId', 'apiId', 'scope', 'productType', 'code'].some(
          (k) => Object.hasOwn(changes, k) && String(changes[k]) !== String(current[k]),
        ),
        '不可重绑既有方案的主体',
      )
    } else if (!plan) {
      check(
        Number.isInteger(changes.scope) && changes.scope >= 0 && changes.scope <= 4 && changes.planId,
        '请提供策略范围和已发布方案 ID',
      )
    }
    const initial = plan
      ? newPlan()
      : { kind: 'POLICY', enabled: true, hard: true, settlement: 'inherit', priceMode: 'list', percent: 100 }
    const proposed = { ...initial, ...current, ...changes, projectId }
    if (plan)
      check(
        ['fixed', 'tiered', 'period'].includes(proposed.method) &&
          ['query', 'hit', 'api'].includes(proposed.standard) &&
          proposed.tiers?.length,
        '请核对计价方式、计费标准与价格',
      )
    const data = prepareSnapshot(proposed, catalog)
    check(String(data.projectId) === String(projectId), '计价范围与绑定对象不一致')
    return { data, diff: viewDiff(current || {}, changes) }
  }
  const snapshot = await load()
  check(snapshot.diff.length, '没有配置变化')
  return {
    preview: { id, projectId, kind: snapshot.data.kind, changes: snapshot.diff, effective: snapshot.data },
    async commit(guard) {
      same(snapshot, await load())
      guard()
      return createResourceDraft('BILLING_POLICY', snapshot.data, id ? 'UPDATE' : 'CREATE', {
        changeSummary: '助手确认计价配置 · ' + snapshot.data.name,
      })
    },
  }
}
export async function prepareNative(name, args, file, sheet) {
  assertArguments(args)
  const kind = name.replace(/^prepare_/, '')
  if (kind.startsWith('model_') || kind.startsWith('python_')) {
    const { prepareModelAction } = await import('./modelOperations')
    const prepared = await prepareModelAction(kind, args, file)
    if (kind === 'model_upload' && sheet) {
      const { readMapping } = await import('./modelFields')
      const fields = await readMapping(sheet)
      assertArguments(fields)
      prepared.fieldRows = fields
      prepared.preview.fieldSheet = { name: sheet.name, count: fields.length }
    }
    return prepared
  }
  if (name === 'inspect_preflight' || name === 'inspect_rule_check') {
    const rule = name === 'inspect_rule_check'
    const id = engineId(rule ? args.ruleId : args.id)
    const revision = rule && engineId(args.revisionId)
    return {
      preview: { ...args, action: '校验并记录预检结果，不送审' },
      commit(guard) {
        guard()
        return rule ? preflightRuleRevision(id, revision) : preflightGovernanceRequest(id)
      },
    }
  }
  if (kind === 'initial_design') {
    const id = engineId(args.ruleId)
    check(plain(args.modelJson) && Object.keys(args.modelJson).length, '请提供完整的首版设计')
    const load = async () => {
      const rule = await unwrap(getDefinition(id))
      check(String(rule?.id) === id && !rule.publishedVersion, '仅适用于新建规则')
      requireAction('rule:edit', rule.projectId)
      const rows = await unwrap(listRuleRevisions(id))
      check(Array.isArray(rows) && !rows.length, '已有修订，请先读修订并做局部修改')
      return rule
    }
    const original = await load()
    const model = { ...args.modelJson }
    if (original.modelType === 'SCRIPT' && model.scriptVarRefs != null) {
      check(Array.isArray(model.scriptVarRefs), '脚本变量引用须为数组')
      // QLScriptFieldResolver 按数字主键解析。先验证十进制字符串，再按原精度写入设计。
      model.scriptVarRefs = model.scriptVarRefs.map(ref => {
        check(ref?.refCode && ref.refType, '请选择带引用类型、编码和 ID 的脚本字段')
        return { ...ref, varId: createExactNumber(engineId(ref.varId)) }
      })
    }
    const body = { modelJson: stringifyExactJson(model), saveMode: 'NEW', requestId: id32() }
    return {
      preview: { ruleId: id, modelType: original.modelType, modelJson: args.modelJson, saveMode: '首版草稿' },
      async commit(guard) {
        same(original, await load())
        guard()
        return saveDesignerDraft(id, body)
      },
    }
  }
  if (kind === 'delete') {
    const id = engineId(args.id)
    const type = args.resourceType
    const binding = type === 'RULE'
      ? { type: 'RULE', permission: 'rule', read: getDefinition }
      : Object.values(bindings).find(candidate => candidate.type === type)
    check(binding, '不支持该资源类型')
    const load = async () => {
      const row = await unwrap(binding.read(id))
      const resource = type === 'DATA_OBJECT' ? row?.object || row : row
      check(resource && String(resource.id) === id && !resource.builtIn && !resource.systemConstant, '不能删除该资源')
      const permission = type === 'VARIABLE' && resource.varSource === 'CONSTANT' ? 'constant' : binding.permission
      requireAction(permission + ':delete', type === 'PROJECT' ? id : resource.projectId || resource.ownerProjectId || null)
      const draft = await unwrap(getWorkspaceDraft(type, id))
      return { resource, digest: draft?.snapshotDigest }
    }
    const snapshot = await load()
    return {
      preview: { type, id, action: '删除未发布内容或创建删除审批草稿', snapshotDigest: snapshot.digest },
      async commit(guard) {
        same(snapshot, await load())
        guard()
        return deleteResource(type, id)
      },
    }
  }
  if (kind === 'review') {
    const id = engineId(args.id)
    check(['APPROVE', 'REJECT'].includes(args.decision) && args.comment?.trim(), '请明确审批决定和审核意见')
    const load = () => unwrap(reviewSnapshot(id))
    const item = await load()
    check(item?.stamp && String(item.id) === id, '请重新读取审批快照')
    const { stamp, ...publicItem } = item
    const decision = args.decision === 'APPROVE' ? '通过并按引擎流程生效' : '驳回并退回申请'
    return {
      preview: { decision, comment: args.comment, ...publicItem },
      async commit(guard) {
        same(stamp, (await load()).stamp)
        guard()
        return decideReview({ id, decision: args.decision, comment: args.comment, stamp })
      },
    }
  }
  if (kind === 'rule_submit') {
    const id = engineId(args.ruleId),
      rid = engineId(args.revisionId)
    const load = () => unwrap(getRuleRevision(id, rid))
    const first = await load()
    check(
      first?.state === 'DRAFT' && String(first.definitionId) === id && String(first.id) === rid,
      '请选择当前规则的可编辑草稿',
    )
    const report = await unwrap(preflightRuleRevision(id, rid))
    const revision = await load()
    same(first.modelJson, revision.modelJson)
    const blocked = report?.valid !== true || report?.passed === false || report?.errors?.length
    return {
      preview: {
        ruleId: id,
        revisionId: rid,
        revisionNo: revision.revisionNo,
        comment: args.comment,
        report: summaryOnly(report),
      },
      blocked: blocked ? '规则预检未通过，请先修复阻断问题' : '',
      async commit(guard) {
        check(!blocked, '预检失败')
        same(revision, await load())
        guard()
        const response = await submitRuleRevision(id, rid, {
          comment: args.comment,
          expectedLockVersion: revision.lockVersion,
          expectedContentDigest: revision.contentDigest,
        })
        const requestId = response?.data?.governanceRequestId
        if (requestId) {
          const detail = await unwrap(getGovernanceRequest(requestId))
          response.data.snapshotDigest = detail.request.snapshotDigest
          response.data.status = detail.request.status
        }
        return response
      },
    }
  }
  if (['plan', 'policy'].includes(kind)) return pricing(kind, args)
  if (Object.hasOwn(bindings, kind)) return prepareResource(kind, args)
  if (kind === 'design') return design(args)
  if (kind === 'settings') return settings(args)
  if (['offline', 'offline_row', 'replay', 'production', 'test_review', 'live'].includes(kind))
    return prepareTest(kind, args)
  if (kind === 'import') return migration(args, file)
  if (kind === 'export') {
    const root = { resourceType: args.resourceType, resourceId: engineId(args.resourceId) }
    check(/^[A-Z_]{2,32}$/.test(root.resourceType), '需要资源类型和 ID')
    return {
      preview: { ...root, includeDependencies: true },
      async commit(guard) {
        guard()
        const response = await exportResourceTransfer(
          [root],
          { includeDependencies: true },
          startActivity('助手导出配置'),
        )
        guard()
        check(response.data instanceof Blob && response.data.size > 0, '没有收到迁移文件')
        const url = URL.createObjectURL(response.data)
        const a = document.createElement('a')
        a.href = url
        a.download = 'tianshu-resource-transfer.zip'
        a.click()
        setTimeout(() => URL.revokeObjectURL(url), 30000)
        return { data: { file: a.download, size: response.data.size } }
      },
    }
  }
  if (kind === 'record') {
    const id = engineId(args.listId)
    const library = await unwrap(getLibrary(id))
    const permissions = { ADD: 'list:create', UPDATE: 'list:edit', DELETE: 'list:delete' }
    check(Object.hasOwn(permissions, args.operation), '仅支持新增、更新或删除')
    requireAction('list:submit', library.projectId)
    requireAction('approval:submit', library.projectId)
    requireAction(permissions[args.operation], library.projectId)
    const row = approvedChanges(
      args.record,
      'id itemType itemContent effectiveTime expireTime reason remark status',
    )
    if (args.operation === 'DELETE') check(Object.keys(row).length === 1 && row.id, '删除只传已核对的记录 ID')
    else check(row.itemType && row.itemContent, '请明确记录类型和内容')
    if (args.operation !== 'ADD') engineId(row.id)
    else check(!row.id, '新增记录不能指定既有 ID')
    check(
      !row.effectiveTime || !row.expireTime || Date.parse(row.expireTime) >= Date.parse(row.effectiveTime),
      '到期时间早于生效时间',
    )
    return {
      preview: { listId: id, listName: library.listName, operation: args.operation, record: row },
      async commit(guard) {
        same(library, await unwrap(getLibrary(id)))
        guard()
        return stageRecordChange(id, args.operation, row)
      },
    }
  }
  if (kind === 'ledger') {
    const project = engineId(args.projectId)
    requireAction('ledger:edit', project)
    const content = { ...newLedgerContent(project), ...pick(args, 'title body category eventIds') }
    if (args.occurredAt) content.occurredAt = args.occurredAt.replace(' ', 'T')
    content.eventIds = content.eventIds.map(engineId)
    check(content.title?.trim() && content.body?.trim(), '台账标题和内容不能为空')
    check(!/!\[.*?\]\(|<[^>]*>/.test(content.body), '请仅提交无外链图片与 HTML 的台账内容')
    return {
      preview: content,
      commit(guard) {
        guard()
        return saveLedgerDraft(null, { version: null, content })
      },
    }
  }
  if (kind === 'rule') {
    const id = engineId(args.projectId)
    requireAction('rule:create', id)
    check(
      ['TABLE', 'TREE', 'FLOW', 'RULE_SET', 'CROSS', 'SCORE', 'CROSS_ADV', 'SCORE_ADV', 'SCRIPT'].includes(
        args.modelType,
      ),
      '请选择正式设计器类型',
    )
    const row = { ...pick(args, 'ruleName ruleCode modelType'), projectId: id, scope: 'PROJECT' }
    return {
      preview: row,
      commit(guard) {
        guard()
        return createDefinition(row)
      },
    }
  }
  if (kind === 'mock') {
    const id = engineId(args.projectId)
    requireAction('mock:create', id)
    const row = {
      ...pick(args, 'name valueType matchNames generator configJson'),
      projectId: id,
      builtin: false,
    }
    const example = await unwrap(previewMockRule(row))
    return {
      preview: { ...row, example },
      commit(guard) {
        guard()
        return saveMockRule(row)
      },
    }
  }
  if (kind === 'submit') {
    const id = engineId(args.id)
    const lookup = async () => {
      const detail = await unwrap(getGovernanceRequest(id))
      return detail.request
    }
    const request = await lookup()
    check(request?.snapshotDigest && request.status === 'EDITING', '仅可提交仍在编辑的草稿，需有快照摘要')
    const report = await unwrap(preflightGovernanceRequest(id))
    const blocked = report?.valid !== true || report?.passed === false || report?.errors?.length
    return {
      preview: {
        id,
        action: request.action,
        resource: request.resourceType,
        summary: request.changeSummary,
        report: summaryOnly(report),
      },
      blocked: blocked ? '预检有阻断项，请返回审批页面处理' : '',
      async commit(guard) {
        check(!blocked, '预检未通过')
        same(request.snapshotDigest, (await lookup()).snapshotDigest)
        guard()
        return submitGovernanceRequest(id, args.comment, request.snapshotDigest)
      },
    }
  }
  throw Error('此操作需要在天枢原页面办理')
}

// 手动卡片和完全访问使用相同的 MCP 校验、版本复核与原生写入路径。
export async function prepareAction({ tool, args, file, sheet, signal, guard, markRun, update }) {
  guard()
  assertArguments(args)
  const { tool: name, mode } = tool
  const data = await mcpRequest(engineService, '', AbortSignal.any([signal, AbortSignal.timeout(40000)]), {
    name,
    args: name === 'prepare_model_trial' ? { ...args, params: {} } : args,
    onStart: () => {
      guard()
      if (isQuery(tool)) markRun()
    },
  })
  guard()
  if (mode !== 'read' && (data.operation !== name || data.mode !== mode || data.executed !== false))
    throw Error('引擎未确认此操作')
  if (isQuery(tool)) {
    const result = mode === 'read' ? data : await inspectNative(name, args)
    guard()
    update({ args, result: result ?? { message: '无记录' }, status: '查询完成' })
    return
  }
  const prepared = await prepareNative(name, args, name === 'prepare_model_bind' ? sheet : file, sheet)
  guard()
  update({ args })
  return prepared
}

export async function commitAction(prepared, { tool, guard, markRun, update }) {
  guard()
  if (prepared.blocked) throw Error(prepared.blocked)
  let submitted = false
  const mark = () => {
    guard()
    if (!submitted) {
      submitted = true
      markRun()
      update({ started: true, status: '请求已提交，请勿重复执行' })
    }
  }
  try {
    if (tool.tool === 'prepare_model_trial') {
      await ElMessageBox.confirm('模型草稿试算可能执行代码、调用外部依赖并产生记录或费用。请先完成本地样例检查。模型 #' +
        prepared.preview.modelId + '，草稿 #' + prepared.preview.draftId, '确认模型试算',
      { confirmButtonText: '试算一次', type: 'warning', cancelButtonText: '取消', closeOnClickModal: false })
      guard()
    }
    const response = await prepared.commit(mark)
    guard()
    if (!submitted) throw Error('操作未提交')
    const result = ['test', 'live'].includes(tool.mode) || tool.tool === 'prepare_production'
      ? testEvidence(response?.data)
      : summaryOnly(response?.data ?? { message: '引擎已返回成功' })
    const change = engineChange(tool, prepared.preview, result, prepared, update.turnId)
    const status = result.compileSuccess === false || result.issues?.some?.(issue => issue.severity === 'ERROR')
      ? '草稿已保存，仍有阻断问题，请核对 issues'
      : tool.tool === 'prepare_delete'
      ? (result.deleted === true ? '已删除未发布内容' : '已创建删除审批草稿')
      : result.message || result.status || result.state || actionNames[tool.mode]
    update({
      result,
      status: '引擎回执 · ' + status,
      fieldRows: prepared.fieldRows,
      testInputJson: prepared.preview.testInput ? stringifyExactJson(prepared.preview.testInput) : undefined,
      completed: new Date().toISOString(),
      change: summaryOnly(prepared.preview),
      changes: change ? [change] : [],
    })
    if (change && update.recordChange) {
      try { await update.recordChange(change) } catch { /* 引擎回执已取得，记录失败仍保留本地复原卡片 */ }
    }
  } catch (e) {
    if (!submitted && (e === 'cancel' || e === 'close')) throw Error('已取消，未发起实际调用')
    if (submitted) update({
      status: '执行状态需核对',
      result: { message: '提交后未取得成功回执，请在原页面核实，禁止自动重试', error: e.message },
    })
    throw e
  }
}

function id32() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
}

function engineChange(tool, preview, result, prepared, turnId) {
  if (!preview || ['read', 'inspect', 'test', 'trial', 'export', 'check', 'live'].includes(tool.mode) || tool.tool === 'prepare_test_review') return null
  const raw = result && typeof result === 'object' ? result : {}
  const requestId = raw.approvalRequestId || raw.governanceRequestId || raw.id || preview.id || null
  const revision = raw.revision || raw.data?.revision
  const undo = revision?.id
    ? { kind: 'rule-draft', definitionId: preview.ruleId, revisionId: revision.id, lockVersion: revision.lockVersion, contentDigest: revision.contentDigest }
    : tool.tool === 'prepare_rule'
      ? { kind: 'rule-create', id: raw.id, expected: { ...preview } }
      : tool.tool === 'prepare_mock'
      ? { kind: 'mock', id: raw.id || raw.resourceId }
      : tool.tool === 'prepare_ledger'
        ? { kind: 'ledger', id: raw.id, version: raw.articleVersion || raw.version }
        : tool.tool === 'prepare_production'
          ? { kind: 'test-run', id: raw.id || raw.approvalRequestId }
          : requestId
            ? { kind: 'governance', requestId, status: raw.state || raw.status || 'EDITING', snapshotDigest: raw.snapshotDigest || preview.snapshotDigest }
            : null
  if (!undo || Object.values(undo).some((value) => value == null || value === '')) return null
  return {
    id: id32(), turnId: turnId || null, label: preview.section || preview.type || tool.tool,
    tool: tool.tool, resourceType: preview.type || raw.resourceType || null,
    resourceId: preview.id || preview.resourceId || raw.resourceId || null,
    status: raw.state || raw.status || 'COMPLETED',
    before: Array.isArray(preview.changes) ? summaryOnly(preview.changes) : null,
    after: summaryOnly(raw), undo,
  }
}

export async function restoreEngineChange(change) {
  const undo = change?.undo
  if (!undo || change.restored) throw Error('该引擎变更已复原或缺少复原信息')
  let response
  if (undo.kind === 'governance') response = await restoreEngineRequest(undo.requestId, { status: undo.status, snapshotDigest: undo.snapshotDigest })
  else if (undo.kind === 'rule-draft') response = await restoreEngineRuleDraft(undo.definitionId, undo.revisionId, { lockVersion: undo.lockVersion, contentDigest: undo.contentDigest })
  else if (undo.kind === 'rule-create') response = await restoreEngineRuleCreate(undo.id, undo.expected)
  else if (undo.kind === 'mock') response = await deleteMockRule(undo.id)
  else if (undo.kind === 'ledger') response = await discardLedgerDraft(undo.id, undo.version)
  else if (undo.kind === 'test-run') response = await cancelTestRun(undo.id)
  else throw Error('该引擎内容暂不支持复原')
  return response
}
