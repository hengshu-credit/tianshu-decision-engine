// 工具只提供强类型操作和预览。实际读写复用天枢 API，模型不能指定 URL、请求方法或业务账号。
import { engineService, mcpRequest } from './mcp'
import { actionNames, isQuery } from './engineGuide'
import { getCurrentUser, hasPermission, isProjectPermission } from '@/security/permissionState'
import { parseExactJson, stringifyExactJson, isExactNumber, exactNumberText } from '@/utils/exactJson'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { discardLedgerDraft } from '@/api/ledger'
import { deleteMockRule } from '@/api/testData'
import { cancelTestRun } from '@/api/testRuns'
import { restoreEnginePermissions, restoreEngineRequest, restoreEngineRuleCreate, restoreEngineRuleDraft } from '@/api/assistant'
import { newLedgerContent } from '@/utils/ledger'
import { loadBillingCatalog, previewCharge } from '@/api/billingControl'
import { byId, newPlan, prepareSnapshot } from '@/views/billing/billingControl'
import { offlineDefaults, validateRunRows } from '@/views/test/testRunTools'
import { revisionTestSource } from '@/utils/ruleTestExecutionSource'
import { resolveTraceReferences } from '@/utils/traceReference'
import {
  deleteResource,
  getWorkspaceDraft,
  saveGovernanceDraft,
  getGovernanceRequest,
  preflightGovernanceRequest,
  submitGovernanceRequest,
  createResourceDraft,
} from '@/api/governance'
import { listProjects, getProject, createProject, updateProject } from '@/api/project'
import { reviewSnapshot, decideReview } from '@/api/assistant'
import {
  listDefinitions,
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
  listVariables,
  getVariable,
  createVariable,
  updateVariable,
  createFieldValidationDraft,
} from '@/api/variable'
import { getDataObject, createOrUpdateDataObject } from '@/api/dataObject'
import {
  getDatasource,
  createDatasource,
  updateDatasource,
  getApiConfig,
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
import { listModels, getModel, updateModel } from '@/api/model'
import { getArtifactDetail } from '@/api/artifact'
import { saveMockRule, listMockRules, previewMockRule } from '@/api/testData'
import { getTestRunSchema, getTestRun, executeTestRun, submitTestRun } from '@/api/testRuns'
import { getSystemSettings } from '@/api/systemSettings'
import {
  getConsoleAccount,
  saveConsoleAccountPermissions,
  listConsoleOperationLogs,
} from '@/api/consoleAccount'
import { getLedgerVersions, saveLedgerDraft } from '@/api/ledger'
import { exportResourceTransfer, previewResourceTransfer, getTransferLogLineage } from '@/api/transfer'
import { executeTransferTask, startActivity } from '@/api/transferTask'

const check = (ok, message) => {
  if (!ok) throw Error(message)
}
export function engineId(value) {
  const n = String(value ?? '')
  check(/^[1-9]\d{0,18}$/.test(n) && BigInt(n) <= 9223372036854775807n, '需要明确有效的资源 ID，请先查询')
  return n
}
const plain = (o) => o && typeof o === 'object' && !Array.isArray(o)
const secret =
  /password|passwd|secret|credential|token|api[-_]?key|authorization|cookie|privatekey|passphrase|authconfig|headerconfig|密码|密钥|令牌/i
const dangerous = (k) => ['constructor', '__proto__', 'prototype'].includes(k)
export function assertArguments(input, depth = 0) {
  check(depth < 24, '参数嵌套过深')
  if (typeof input === 'string')
    check(
      !/\bsk-[\w-]{12,}|\bbearer\s+\S+|(?:password|secret|api[_-]?key|密码|密钥)\s*[:=：]\s*\S+/i.test(input),
      '凭据必须在原业务页面填写',
    )
  if (typeof input === 'number')
    check(!Number.isInteger(input) || Number.isSafeInteger(input), '大整数请使用字符串，避免精度丢失')
  if (!input || typeof input !== 'object') return
  for (const [k, v] of Object.entries(input)) {
    check(
      !dangerous(k) &&
        !secret.test(k) &&
        !/^(systemConstant|builtIn|actorUserId|creatorId|clearCredentials|approvalId|confirmed|forcePublish|publishRules|permissionOverrides|roleIds)$/i.test(
          k,
        ),
      '操作参数不允许包含 ' + k,
    )
    assertArguments(v, depth + 1)
  }
}
export function summaryOnly(raw) {
  let used = 0
  function visit(x, depth) {
    if (isExactNumber(x)) return exactNumberText(x)
    if (depth > 12 || used > 23000) return '[已截断]'
    if (typeof x === 'string') {
      if ((x.startsWith('{') || x.startsWith('[')) && x.length < 500000) {
        try {
          return visit(JSON.parse(x), depth + 1)
        } catch {
          /* 普通文本 */
        }
      }
      used += Math.min(750, x.length)
      return (x.length > 750 ? x.slice(0, 750) + '…' : x).replace(
        /\bsk-[\w-]{10,}|\bbearer\s+\S+|(?:password|secret|api[_-]?key|密码|密钥)\s*[:=：]\s*\S+|(?<!\d)(?:1[3-9]\d{9}|\d{15,19}[xX]?)(?!\d)|[\w.+-]+@[\w.-]+/gi,
        '[已隐藏]',
      )
    }
    if (Array.isArray(x)) return x.slice(0, 80).map((i) => visit(i, depth + 1))
    if (!plain(x)) return x
    const output = {}
    for (const [k, v] of Object.entries(x)) {
      if (
        dangerous(k) ||
        secret.test(k) ||
        /phone|mobile|address|idcard|accountno|bankcard|email|rawbody|binary|scriptcontent|modelcontent|headers|logindetail/i.test(
          k,
        )
      )
        continue
      used += k.length + 4
      if (used > 23000) {
        output._truncated = true
        break
      }
      output[k] = visit(v, depth + 1)
    }
    return output
  }
  return visit(raw, 0)
}
const pick = (row, allowed) =>
  Object.fromEntries(
    allowed
      .split(' ')
      .filter((k) => Object.hasOwn(row || {}, k))
      .map((k) => [k, row[k]]),
  )
const scopeOf = (p) => (p ? { scope: 'PROJECT', projectId: engineId(p) } : { scope: 'GLOBAL', projectId: null })
function requireAction(code, project) {
  check(hasPermission(code, scopeOf(project)), '当前账户在目标范围没有 ' + code + ' 权限')
}
function viewDiff(before, changes) {
  return Object.entries(changes)
    .filter(([k, v]) => JSON.stringify(before[k]) !== JSON.stringify(v))
    .map(([field, after]) => ({ field, before: before[field] ?? null, after }))
}
function same(a, b) {
  check(stringifyExactJson(a) === stringifyExactJson(b), '对象、审批或版本已经变化，请重新预览')
}
const unwrap = async (p) => (await p).data
const searchSources = {
  PROJECT: [listProjects, 'id projectCode projectName status'],
  RULE: [listDefinitions, 'id projectId ruleCode ruleName modelType currentVersion publishedVersion status'],
  VARIABLE: [listVariables, 'id projectId varCode varLabel varType varSource systemConstant status'],
  MODEL: [listModels, 'id projectId modelCode modelName modelFormat modelVersion status'],
}
const readMap = {
  inspect_resources: async ({ resourceType, keyword, projectId, page }) => {
    check(Object.hasOwn(searchSources, resourceType), '请选择项目、规则、变量或模型')
    const [list, keys] = searchSources[resourceType]
    const params = { pageNum: Math.max(1, page || 1), pageSize: 20, keyword: keyword || '' }
    if (projectId && resourceType !== 'PROJECT') params.projectId = engineId(projectId)
    const result = await unwrap(list(params))
    return { data: { total: result.total, page: params.pageNum, records: result.records.map((row) => pick(row, keys)) } }
  },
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
  inspect_test: (a) => {
    check(/^[a-f0-9-]{36}$/i.test(a.id), '请提供测试记录 UUID')
    return getTestRun(a.id)
  },
  inspect_artifact: (a) => getArtifactDetail(engineId(a.id)),
  inspect_transfer: (a) => getTransferLogLineage(engineId(a.id)),
  inspect_mock: () => listMockRules(),
  inspect_database: async (a) => ({
    data: pick(
      await unwrap(getDbDatasource(engineId(a.id))),
      'id projectId datasourceCode datasourceName dbType connectionMode maxPoolSize minIdle connectionTimeoutMs idleTimeoutMs status',
    ),
  }),
  inspect_sftp: async (a) => ({
    data: pick(
      await unwrap(getSftpDatasource(engineId(a.id))),
      'id projectId datasourceCode datasourceName port strictHostKeyChecking connectTimeoutMs maxPoolSize status',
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
  inspect_account: async (a) => ({
    data: pick(
      await unwrap(getConsoleAccount(engineId(a.id))),
      'id roleIds projectIds projectAccessMode globalEditable globalAccessible permissionOverrides projectPermissionOverrides',
    ),
  }),
  inspect_audit: (a) =>
    listConsoleOperationLogs({
      pageNum: Math.min(1000, Math.max(1, a.pageNum || 1)),
      pageSize: Math.min(30, Math.max(1, a.pageSize || 15)),
    }),
  inspect_ledger: (a) => getLedgerVersions(engineId(a.id)),
  inspect_preflight: (a) => preflightGovernanceRequest(engineId(a.id)),
  inspect_pricing: (a) => getApiBillingPolicy(engineId(a.apiId)),
  inspect_compare: (a) => compareVersions(engineId(a.id), engineId(a.leftVersion), engineId(a.rightVersion)),
}
export async function inspectNative(name, args) {
  if (name.startsWith('inspect_model_') || name.startsWith('inspect_python_')) {
    const { inspectModelAction } = await import('./modelOperations')
    return inspectModelAction(name, args)
  }
  check(Object.hasOwn(readMap, name), '未登记的查询')
  const response = await unwrap(readMap[name](args))
  return name === 'inspect_test' ? testEvidence(response) : summaryOnly(response)
}

// 测试和生产均沿用执行时快照。测试记录中的表达式可能引用同一帧的中间值。
export function testEvidence(record) {
  const row = record?.results?.[0]
  if (!row?.traces) return summaryOnly(record)
  const tree = resolveTraceReferences(row.traces)
  const steps = [],
    hotspots = []
  let firstError,
    totalVisited = 0
  function visit(node, path, kind, depth) {
    if (!node || typeof node !== 'object' || depth > 36 || totalVisited >= 10000) return
    if (Array.isArray(node)) {
      node.forEach((n, i) => visit(n, path + '[' + i + ']', kind, depth + 1))
      return
    }
    const data = pick(
      node,
      'nodeName ruleId ruleName type operator name label status durationMs elapsedMs costTimeMs executeTimeMs hit matched skipped success value result output error errorMessage',
    )
    const label = data.nodeName || data.label || data.ruleName || data.type || kind
    const ms = data.durationMs ?? data.elapsedMs ?? data.costTimeMs ?? data.executeTimeMs
    if (Number.isFinite(ms)) hotspots.push({ path, label, ms })
    if (
      !firstError &&
      (data.error ||
        data.errorMessage ||
        data.success === false ||
        ['ERROR', 'FAILED', 'TIMEOUT'].includes(data.status))
    )
      firstError = { path, ...data }
    if (kind === 'expression' && typeof node.token === 'string' && /^[\w.$+*/<>!=|-]{1,64}$/.test(node.token))
      data.label = node.token
    if (steps.length < 100) steps.push({ index: totalVisited, path, tree: kind, ...data })
    totalVisited++
    for (const key of ['events', 'expressionTrace', 'children', 'steps'])
      if (node[key])
        visit(
          node[key],
          path + '.' + key,
          key === 'events' ? 'event' : key === 'expressionTrace' ? 'expression' : kind,
          depth + 1,
        )
  }
  visit(tree, '$', 'frame', 0)
  return summaryOnly({
    id: record.id,
    status: record.status,
    mode: record.mode,
    traceId: row.traceId,
    executeTimeMs: row.executeTimeMs,
    success: row.success,
    result: row.result,
    error: row.errorMessage,
    analysis: {
      totalVisited,
      firstError,
      hotspots: hotspots.sort((a, b) => b.ms - a.ms).slice(0, 5),
      incomplete: totalVisited > steps.length,
      steps,
    },
    validation: row.validation,
  })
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
  project: [
    'PROJECT',
    'project',
    getProject,
    createProject,
    updateProject,
    'projectName projectCode description',
  ],
  variable: [
    'VARIABLE',
    'variable',
    listVariables,
  getVariable,
    createVariable,
    updateVariable,
    'varCode varLabel varType varSource sourceConfig defaultValue exampleMode exampleValue mockRuleId recordResult valueRange description sortOrder',
  ],
  constant: [
    'VARIABLE',
    'constant',
    listVariables,
  getVariable,
    createVariable,
    updateVariable,
    'varCode varLabel varType varSource defaultValue description',
  ],
  object: [
    'DATA_OBJECT',
    'object',
    getDataObject,
    createOrUpdateDataObject,
    createOrUpdateDataObject,
    'objectCode objectLabel objectType lazyLoadReferences fields',
  ],
  validation: [
    'FIELD_VALIDATION',
    'validation',
    findVisible(listFieldValidations),
    createFieldValidationDraft,
    updateFieldValidationDraft,
    'validationCode validationName validationType validationValue errorMessage description',
  ],
  list: [
    'LIST_LIBRARY',
    'list',
    getLibrary,
    createLibraryDraft,
    updateLibraryDraft,
    'listName listType listCode description',
  ],
  billing: [
    'BILLING_CONFIG',
    'billing',
    findVisible(listBillingConfigs),
    createBillingConfigDraft,
    updateBillingConfigDraft,
    'billingCode billingName billingTarget targetRefId chargeType unitPrice currency effectiveTime expireTime description',
  ],
  database: [
    'DATABASE',
    'database',
    getDbDatasource,
    createDbDatasource,
    updateDbDatasource,
    'datasourceCode datasourceName dbType connectionMode host port databaseName maxPoolSize minIdle connectionTimeoutMs idleTimeoutMs description',
  ],
  sftp: [
    'SFTP',
    'sftp',
    getSftpDatasource,
    createSftpDatasource,
    updateSftpDatasource,
    'datasourceCode datasourceName host port basePath connectTimeoutMs description',
  ],
  source: [
    'EXTERNAL_DATASOURCE',
    'datasource',
    getDatasource,
    createDatasource,
    updateDatasource,
    'datasourceCode datasourceName providerName protocol baseUrl authType description',
  ],
  api: [
    'EXTERNAL_API',
    'datasource',
    getApiConfig,
    createApiConfig,
    updateApiConfig,
    'datasourceId apiCode apiName requestMethod endpointUrl contentType requestMode requestObjectId responseObjectId requestMapping responseMapping timeoutMs connectTimeoutMs readTimeoutMs retryCount retryIntervalMs responseCacheSeconds exceptionStrategy fallbackValue description',
  ],
  function: [
    'FUNCTION',
    'function',
    getFunctionById,
    createFunction,
    updateFunction,
    'funcCode funcName description paramsJson returnType implType implScript',
  ],
  experiment: [
    'EXPERIMENT',
    'experiment',
    getExperiment,
    saveExperiment,
    saveExperiment,
    'experimentCode experimentName description routingMode routingErrorPolicy testRoutingMode requestKeyPath inputValidationConfig testExclusive groups',
  ],
  model: ['MODEL', 'model', getModel, null, updateModel, 'description executionTimeoutMs preloadOnStartup'],
}
function approvedChanges(changes, allowed) {
  check(plain(changes) && Object.keys(changes).length, '缺少修改内容')
  const values = pick(changes, allowed)
  check(Object.keys(values).length === Object.keys(changes).length, '包含不支持的字段，请在原生页面调整')
  return values
}
async function prepareResource(kind, args) {
  const [type, permission, read, create, update, keys] = bindings[kind]
  const id = args.id ? engineId(args.id) : null
  const changes = approvedChanges(args.changes, keys)
  check(id ? update && read : create, '此类型请在原生页面修改，或用助手准备新草稿')
  const load = async () => {
    if (!id) return {}
    const draft = await unwrap(getWorkspaceDraft(type, id))
    const raw = draft?.draftSnapshotJson
      ? parseMetadataResponse(draft.draftSnapshotJson)
      : await unwrap(read(id, args.projectId))
    const before = kind === 'object' ? raw?.object || raw : raw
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
  if (id && args.projectId) check(engineId(args.projectId) === p, '所选项目与资源所属项目不一致')
  if (!id && kind !== 'project' && kind !== 'sftp')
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
        'fields',
        'groups',
        'varSource',
        'validationCode',
      ].some((k) => Object.hasOwn(changes, k) && JSON.stringify(changes[k]) !== JSON.stringify(before[k])),
      '仅修改原有属性，关联、编码及集合变更请使用原生页面',
    )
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
  const defaults = ['project', 'experiment', 'api', 'sftp'].includes(kind)
    ? { projectId: p }
    : { ...scopeOf(p), projectId: p || 0 }
  const data = { ...(!id ? { ...defaults, status: 1 } : before), ...changes }
  if (kind === 'project' || kind === 'sftp') delete data.projectId
  const diff = viewDiff(before, changes)
  check(diff.length, '配置没有变化')
  return {
    preview: { type, id, projectId: p, scope: data.scope, changes: diff },
    async commit(guard) {
      same(snapshot, await load())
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

export function patchDesign(model, changes) {
  check(Array.isArray(changes) && changes.length > 0 && changes.length <= 25, '需要 1 至 25 个局部路径')
  const seen = new Set()
  for (const change of changes) {
    const { path, before, after } = change
    check(Array.isArray(path) && path.length > 0 && path.length <= 30, '路径必须为字段名和数组下标组成的数组')
    check(
      [before, after].every((v) => v === null || ['string', 'number', 'boolean'].includes(typeof v)),
      '只允许修改标量，不能覆盖整张图',
    )
    const key = JSON.stringify(path)
    check(!seen.has(key), '不能重复改动同一位置')
    seen.add(key)
    let node = model
    for (const k of path) {
      check(
        (typeof k === 'string' || Number.isInteger(k)) &&
          !dangerous(String(k)) &&
          !secret.test(k) &&
          node != null &&
          typeof node === 'object' &&
          Object.hasOwn(node, k),
        '设计路径已变化，请重新读取修订',
      )
      check(
        !/(^id$|Id$|^_varId$|^refType$|^scriptVarRefs$|^projectCode$|^varCode$|^modelCode$|^scriptName$|^lockVersion$)/i.test(
          String(k),
        ),
        '引用 ID、编码和版本字段须通过原设计器配置',
      )
      node = node[k]
    }
    same(node, before)
    check(before !== after, '修改前后相同')
    const parent = path.slice(0, -1).reduce((obj, k) => obj[k], model)
    parent[path.at(-1)] = after
  }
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
  const model = patchDesign(parseExactJson(original.modelJson), args.changes)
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
      same(original, await get())
      guard()
      return saveDesignerDraft(target, body)
    },
  }
}

async function testing(args, live) {
  const id = engineId(args.ruleId)
  const definition = await unwrap(getDefinition(id))
  check(definition && String(definition.id) === id, '未找到规则')
  const projectId = engineId(args.projectId || definition.projectId)
  requireAction('rule:edit', projectId)
  if (live) {
    requireAction('rule:submit', projectId)
    requireAction('approval:submit', projectId)
  }
  const load = () => unwrap(getRuleRevision(id, engineId(args.revisionId)))
  const revision = args.revisionId ? await load() : null
  if (revision)
    check(
      String(revision.definitionId) === id && String(revision.id) === String(args.revisionId),
      '修订归属不符',
    )
  const executionSource = revision ? revisionTestSource(revision) : { sourceType: 'LATEST' }
  check(executionSource, '缺少执行来源')
  const target = {
    targetType: 'RULE',
    targetId: id,
    projectId,
    executionSource,
    mode: live ? 'PRODUCTION' : 'OFFLINE',
    batch: false,
    rows: [],
  }
  const schema = await unwrap(getTestRunSchema(target))
  const allowed = new Set((schema.inputs || []).map((f) => f.scriptName || f.code).filter(Boolean))
  const supplied = args.params || {}
  check(plain(supplied), '请提供 JSON 格式的测试参数')
  for (const k of Object.keys(supplied))
    check(
      allowed.has(k) || (!live && ['trace_id', 'create_time'].includes(k)),
      '测试结构未声明字段 ' + k + '，请核对来源和大小写',
    )
  const sample = Object.fromEntries(Object.entries(schema.sampleParams || {}).filter(([k]) => allowed.has(k)))
  if (live) check(Object.keys(supplied).length || !allowed.size, '生产测试必须明确业务入参，不能自动补充模拟值')
  const row = live ? supplied : { ...sample, ...offlineDefaults(), ...supplied }
  validateRunRows([row], !live)
  const request = { ...target, rows: [row] }
  return {
    preview: {
      request,
      executionIdentity: schema.executionIdentity,
      diagnostics: schema.diagnostics,
      fields: [...allowed],
    },
    async commit(guard) {
      if (revision) same(revision, await load())
      const latest = await unwrap(getTestRunSchema(target))
      same(schema.executionIdentity, latest.executionIdentity)
      same(schema.inputs, latest.inputs)
      guard()
      return live
        ? submitTestRun(request)
        : executeTestRun({ request, expectationJson: '{"version":1,"mode":"SNAPSHOT"}' })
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
  return { next, preview: { accountId: target, projectId: p, changes: viewDiff(before, args.overrides), undoSnapshot: next } }
}
async function prepareAccess(args) {
  requireAction('account:role-assign')
  const target = engineId(args.accountId)
  const load = () => unwrap(getConsoleAccount(target))
  const first = permissionChange(await load(), args)
  check(first.preview.changes.length, '没有需要修改的覆盖项')
  return {
    preview: first.preview,
    async commit(guard) {
      same(first, permissionChange(await load(), args))
      guard()
      return saveConsoleAccountPermissions(target, first.next)
    },
  }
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
  if (kind === 'delete') {
    const id = engineId(args.id)
    const type = args.resourceType
    const binding = type === 'RULE'
      ? ['RULE', 'rule', getDefinition]
      : Object.values(bindings).find(([candidate]) => candidate === type)
    check(binding, '不支持该资源类型')
    const load = async () => {
      const row = await unwrap(binding[2](id))
      const resource = type === 'DATA_OBJECT' ? row?.object || row : row
      check(resource && String(resource.id) === id && !resource.builtIn && !resource.systemConstant, '不能删除该资源')
      const permission = type === 'VARIABLE' && resource.varSource === 'CONSTANT' ? 'constant' : binding[1]
      requireAction(permission + ':delete', type === 'PROJECT' ? id : resource.projectId || resource.ownerProjectId)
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
    const blocked = report?.valid === false || report?.passed === false || report?.errors?.length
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
  if (kind === 'permissions') return prepareAccess(args)
  if (kind === 'offline' || kind === 'production') return testing(args, kind === 'production')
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
    check(['ADD', 'UPDATE'].includes(args.operation), '仅支持新增或更新')
    requireAction(args.operation === 'ADD' ? 'list:create' : 'list:edit', library.projectId)
    const row = approvedChanges(
      args.record,
      'id itemType itemContent effectiveTime expireTime reason remark status',
    )
    check(row.itemType && row.itemContent, '请明确记录类型和内容')
    if (args.operation === 'UPDATE') engineId(row.id)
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
    const blocked = report?.valid === false || report?.passed === false || report?.errors?.length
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
    const response = await prepared.commit(mark)
    guard()
    if (!submitted) throw Error('操作未提交')
    const result = tool.mode === 'test'
      ? testEvidence(response?.data)
      : summaryOnly(response?.data ?? { message: '引擎已返回成功' })
    const change = engineChange(tool, prepared.preview, result, prepared, update.turnId)
    const status = tool.tool === 'prepare_delete'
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
  if (!preview || ['read', 'inspect', 'test', 'export'].includes(tool.mode)) return null
  const raw = result && typeof result === 'object' ? result : {}
  const requestId = raw.approvalRequestId || raw.governanceRequestId || raw.id || preview.id || null
  const revision = raw.revision || raw.data?.revision
  const undo = revision?.id
    ? { kind: 'rule-draft', definitionId: preview.ruleId, revisionId: revision.id, lockVersion: revision.lockVersion, contentDigest: revision.contentDigest }
    : tool.tool === 'prepare_permissions'
      ? { kind: 'permissions', accountId: preview.accountId, snapshot: preview.undoSnapshot }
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
  else if (undo.kind === 'permissions') response = await restoreEnginePermissions(undo.accountId, undo.snapshot)
  else if (undo.kind === 'rule-create') response = await restoreEngineRuleCreate(undo.id, undo.expected)
  else if (undo.kind === 'mock') response = await deleteMockRule(undo.id)
  else if (undo.kind === 'ledger') response = await discardLedgerDraft(undo.id, undo.version)
  else if (undo.kind === 'test-run') response = await cancelTestRun(undo.id)
  else throw Error('该引擎内容暂不支持复原')
  return response
}
