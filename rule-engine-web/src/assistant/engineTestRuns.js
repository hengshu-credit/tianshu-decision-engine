import { ElMessageBox } from 'element-plus'
import { getDefinition, getRuleRevision } from '@/api/definition'
import { getExperiment } from '@/api/experiment'
import {
  getTestRunSchema, getTestRun, getTestRunTrace, listTestRuns, executeTestRun, changeTestRunRow,
  reviewTestRun, submitAssistantTest, executeAssistantTest, replayAssistantTest,
} from '@/api/testRuns'
import { offlineDefaults, validateRunRows } from '@/views/test/testRunTools'
import { revisionTestSource } from '@/utils/ruleTestExecutionSource'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { resolveTraceReferences } from '@/utils/traceReference'
import { stringifyExactJson } from '@/utils/exactJson'
import { check, plain, dangerous, engineId, pick, requireAction, same, summaryOnly, unwrap } from './engineSafety'

function runId(id) {
  check(/^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i.test(id), '请提供测试记录 UUID')
  return id
}

async function targetOf(args, write) {
  check(Boolean(args.ruleId) !== Boolean(args.experimentId), '请选择规则或分流实验之一')
  const experiment = Boolean(args.experimentId)
  const targetId = engineId(args.ruleId || args.experimentId)
  const item = await unwrap(experiment ? getExperiment(targetId) : getDefinition(targetId))
  check(String(item?.id) === targetId, '未找到目标')
  const project = args.projectId || item.projectId
  const projectId = project && String(project) !== '0' ? engineId(project) : null
  const target = { targetType: experiment ? 'EXPERIMENT' : 'RULE', targetId, projectId,
    mode: 'OFFLINE', batch: false, rows: [] }
  if (write) requireAction(experiment ? 'experiment:edit' : 'rule:edit', projectId)
  if (experiment) {
    check(!args.revisionId && projectId === String(item.projectId), '实验版本或项目不符')
    if (args.versionId) target.versionId = engineId(args.versionId)
  } else {
    check(!args.versionId, '规则请使用 revisionId')
    target.executionSource = { sourceType: 'LATEST' }
    if (args.revisionId) {
      const revision = await unwrap(getRuleRevision(targetId, engineId(args.revisionId)))
      check(String(revision?.definitionId) === targetId && String(revision.id) === String(args.revisionId), '修订归属不符')
      target.executionSource = revisionTestSource(revision)
      check(target.executionSource, '缺少执行来源')
    }
  }
  return target
}

export async function testSchema(args) {
  const target = await targetOf(args, false)
  const schema = await unwrap(getTestRunSchema(target))
  const fields = list => (list || []).map(item => pick(item, 'scriptName code label sourceType valueType refType refId required'))
  return { data: { target, ...pick(schema, 'executionIdentity diagnostics sampleParams ruleBindings'),
    inputs: fields(schema.inputs), outputs: fields(schema.outputs), runtimeNodes: fields(schema.runtimeNodes) } }
}

export function searchTests({ projectId, page, traceId, review }) {
  return listTestRuns({ projectId: projectId ? engineId(projectId) : undefined, pageNum: page || 1,
    pageSize: 20, traceId: traceId || undefined, review: review === true })
}

// 批量执行是异步的。只读取同一个任务，短任务直接带回逐行结果，超时或读取失败仍保留原 UUID。
export async function completedBatch(record, signal, guard) {
  if (!record?.batch || !record.id || record.status !== 'RUNNING') return record
  for (const ms of [250, 500, 1000, 1800]) {
    await new Promise(resolve => setTimeout(resolve, ms))
    guard()
    if (signal?.aborted) break
    try {
      const current = await unwrap(getTestRun(runId(record.id), { signal, timeout: 4500 }))
      if (current?.id !== record.id || current.mode !== record.mode) break
      if (current.status !== 'RUNNING') return { ...record, ...current }
    } catch { break }
  }
  return record
}

export async function inspectTest(args) {
  const record = await unwrap(getTestRun(runId(args.id)))
  check(record?.id === args.id, '记录已变化')
  let trace
  if (record.batch && args.rowNo && record.rowMeta?.some(item => item.rowNo === args.rowNo)) {
    const detail = await unwrap(getTestRunTrace(args.id, args.rowNo))
    check(detail?.rowNo === args.rowNo, '返回的追踪与订单行号不符')
    if (detail.traceInfo) trace = parseMetadataResponse(detail.traceInfo)
  }
  return testEvidence(record, args, trace)
}

const testFields = 'id status mode batch applicant projectId targetType targetId targetName rowCount summary error reportId sourceLogId sourceRevisionId replayNotice'
function order(record, index) {
  const row = record.results?.[index] || {}
  const meta = record.rowMeta?.[index]
  const status = meta?.status || row.executionStatus
  const final = !status || ['FINAL', 'SUCCEEDED', 'FAILED', 'FAILED_FINAL', 'NO_ROUTE', 'SUCCESS'].includes(status)
  return {
    rowNo: meta?.rowNo ?? index + 1, traceId: row.traceId, status, startedAt: meta?.startedAt,
    success: final ? row.success : undefined, executeTimeMs: row.executeTimeMs, error: row.errorMessage,
    result: final ? row.result : undefined, attemptNo: row.attemptNo,
  }
}

export function testEvidence(record, { rowNo, page = 1 } = {}, trace) {
  const result = pick(record, testFields)
  result.impact = record.mode === 'OFFLINE'
    ? '离线试算，无生产进件和生产计费。批量结果保存在测试记录中。'
    : '生产模式，审批不代表执行。实际外呼、落库和计费请按流水核对日志与账单。'
  if (record.status === 'RUNNING') result.next = '只查询此任务，不重复提交'
  const rows = record.results || []
  if (record.batch && !rowNo) {
    const start = (page - 1) * 20
    result.page = page
    result.nextPage = start + 20 < rows.length ? page + 1 : null
    result.orders = rows.slice(start, start + 20).map((_, index) => order(record, start + index))
    result.coverage = record.traceSummary?.coverage
    return summaryOnly(result)
  }
  const number = rowNo || 1
  check(Number.isInteger(number) && number > 0 && number <= (record.rowCount || 1), '行号超出本次测试范围')
  const index = record.batch && record.rowMeta ? record.rowMeta.findIndex(item => item.rowNo === number) : number - 1
  result.input = record.request?.rows?.[number - 1]
  result.executionIdentity = record.schema?.executionIdentity
  if (!rows[index]) return summaryOnly({ ...result, rowNo: number, resultAvailable: false })
  const row = rows[index]
  const { status, ...outcome } = order(record, index)
  const frames = trace || row.traces
  return summaryOnly({
    ...result, ...outcome, executionStatus: status, resultAvailable: true,
    validation: record.validation || row.validation, issues: row.executionIssues,
    analysis: frames?.length ? traceEvidence(frames) : undefined,
  })
}

// 测试和生产均沿用执行时快照。测试记录中的表达式可能引用同一帧的中间值。
function traceEvidence(frames) {
  const tree = resolveTraceReferences(frames)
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
  return {
    totalVisited, firstError, hotspots: hotspots.sort((a, b) => b.ms - a.ms).slice(0, 5),
    incomplete: totalVisited > steps.length, steps,
  }
}

// 显式 rows 不与样例合并，确保能测缺失、空串、null、0 和 false。每一行独立生成追踪号。
export function buildOfflineRows(args, schema) {
  const paths = new Set((schema.inputs || []).map(field => field.scriptName || field.code).filter(Boolean))
  const roots = new Set([...paths].map(path => path.split('.')[0]))
  const params = args.params || {}
  check(plain(params), '请提供 JSON 测试入参')
  const sample = Object.fromEntries(Object.entries(schema.sampleParams || {}).filter(([key]) => roots.has(key)))
  const baseline = { ...sample, ...params }
  const boundary = args.boundary && Object.keys(args.boundary).length ? args.boundary : null
  const batch = Boolean(boundary || args.rows?.length)
  let cases
  if (args.rows?.length) {
    check(!boundary && !Object.keys(params).length, '批量 rows 不能与单笔入参或边界生成同时使用')
    cases = args.rows
  } else if (boundary) {
    const { field, values, includeMissing } = boundary
    check(paths.has(field) && !['trace_id', 'create_time'].includes(field), '请选择已声明的业务字段')
    check(Array.isArray(values) && values.length && values.length + Number(!!includeMissing) <= 500, '请提供有效的边界值数组')
    const path = field.split('.')
    check(path.every(k => k && !dangerous(k)), '字段路径无效')
    const make = (value, missing) => {
      const copy = { ...baseline }
      let cursor = copy
      for (const key of path.slice(0, -1)) {
        check(cursor[key] == null || plain(cursor[key]), '边界字段的父节点不是对象')
        cursor = cursor[key] = { ...cursor[key] }
      }
      if (missing) delete cursor[path.at(-1)]
      else cursor[path.at(-1)] = value
      return copy
    }
    cases = values.map(value => make(value, false))
    if (includeMissing === true) cases.push(make(null, true))
  } else cases = [baseline]
  const rows = cases.map(row => {
    check(plain(row), '每笔输入必须是对象')
    for (const key of Object.keys(row))
      check(roots.has(key) || ['trace_id', 'create_time'].includes(key), '测试结构未声明字段 ' + key)
    return { ...offlineDefaults(), ...row }
  })
  validateRunRows(rows, true)
  return { batch, rows }
}

async function offline(args, replay) {
  const target = await targetOf(args, true)
  const schema = await unwrap(getTestRunSchema(target))
  const request = replay ? target : { ...target, ...buildOfflineRows(args, schema) }
  const history = replay ? { id: engineId(args.id), createTime: args.createTime.replace(' ', 'T') } : {}
  return {
    preview: { request, ...history, executionIdentity: schema.executionIdentity, diagnostics: schema.diagnostics },
    async commit(guard) {
      const latest = await unwrap(getTestRunSchema(target))
      for (const key of ['executionIdentity', 'inputs', 'outputs', 'runtimeNodes', 'ruleBindings'])
        same(schema[key] ?? null, latest[key] ?? null)
      guard()
      if (replay) return replayAssistantTest({ ...history, target })
      return executeTestRun({ request, expectationJson: '{"version":1,"mode":"SNAPSHOT"}' })
    },
  }
}

async function editRow(args) {
  const id = runId(args.id)
  const record = await unwrap(getTestRun(id))
  check(record.id === id && record.mode === 'OFFLINE' && record.batch && record.status === 'COMPLETED',
    '只能修订已完成的离线批次')
  const { action, rowNo, input } = args
  const rows = [...record.request.rows]
  check(Number.isInteger(rowNo) && rowNo > 0 && (action === 'ADD' ? rowNo === rows.length + 1 : rowNo <= rows.length),
    '行号无效，新增应在末尾')
  const previous = rows[rowNo - 1]
  let change
  if (action === 'REMOVE') {
    check(!input || !Object.keys(input).length, '删除时不能提供入参')
    rows.splice(rowNo - 1, 1)
    change = { action }
  } else {
    check(['EDIT', 'ADD'].includes(action) && plain(input), '请明确操作和完整的业务入参')
    const { trace_id, create_time } = previous || offlineDefaults()
    rows[rowNo - 1] = { trace_id, create_time, ...input }
    change = { action, input: rows[rowNo - 1] }
  }
  validateRunRows(rows, true)
  return {
    preview: { id, rowNo, previous, ...change, effect: '生成新批次，其他行沿用已保存结果' },
    commit(guard) {
      guard()
      return changeTestRunRow(id, rowNo, change)
    },
  }
}

async function review(args) {
  const id = runId(args.id)
  check(['APPROVE', 'REJECT'].includes(args.decision) && args.comment?.trim(), '请明确决定和意见')
  const original = await unwrap(getTestRun(id))
  check(original.id === id && original.mode === 'PRODUCTION' && original.status === 'PENDING', '不是待审生产申请')
  return {
    preview: { ...pick(original, testFields), type: '生产测试申请', request: original.request,
      decision: args.decision === 'APPROVE' ? '同意申请，不执行' : '驳回申请', comment: args.comment },
    async commit(guard) {
      const current = await unwrap(getTestRun(id))
      same(original.request, current.request)
      check(current.status === 'PENDING', '审批状态已变化')
      guard()
      return reviewTestRun(id, args.decision, args.comment)
    },
  }
}

async function production(args, execute) {
  const offlineRunId = runId(args.offlineRunId)
  const { rowNo } = args
  const proof = await unwrap(getTestRun(offlineRunId))
  check(proof.id === offlineRunId && proof.batch && proof.mode === 'OFFLINE' && proof.status === 'COMPLETED' &&
    proof.summary?.success === proof.rowCount && proof.request?.rows?.[rowNo - 1], '请先完成离线验证并核对每笔结果')
  const approvalId = execute ? runId(args.id) : null
  const approval = execute && await unwrap(getTestRun(approvalId))
  if (execute) check(approval.id === approvalId && approval.status === 'APPROVED' && approval.mode === 'PRODUCTION'
    && !approval.batch && approval.request.rows.length === 1, '请选择已批准且未执行的单笔生产测试')
  const params = execute ? approval.request.rows[0] : args.params
  if (execute || params !== undefined) {
    check(plain(params), '如需指定业务参数，请提供完整原值或省略 params 使用离线原行')
    validateRunRows([params], false)
  }
  const command = { offlineRunId, rowNo, params, approvalId, confirmed: true }
  const risk = '可能向供应商发送数据，产生调用记录、生产进件及费用。一次执行可能包含鉴权、重试或轮询。'
  return {
    preview: { ...pick(proof, 'projectId targetType targetId targetName'), offlineRunId, rowNo, approvalId,
      params: params ?? '由服务端从该行提取原始业务入参，移除离线系统及来源字段', risk },
    async commit(guard) {
      if (execute) {
        // 即使会话允许自动操作，也不能以模型生成的参数代替用户本次确认。
        const detail = stringifyExactJson(params)
        await ElMessageBox.confirm(risk + '\n项目 ' + proof.projectId + ' · ' + proof.targetName + ' · 审批单 ' + approvalId +
          '\n请确认离线结果符合预期，并仅执行这一笔。\n' + detail, '确认生产联调',
        { confirmButtonText: '执行一笔生产测试', cancelButtonText: '取消', type: 'warning', closeOnClickModal: false })
      }
      guard()
      return execute ? executeAssistantTest(command) : submitAssistantTest(command)
    },
  }
}

export function prepareTest(kind, args) {
  if (kind === 'offline' || kind === 'replay') return offline(args, kind === 'replay')
  if (kind === 'offline_row') return editRow(args)
  if (kind === 'test_review') return review(args)
  check(kind === 'production' || kind === 'live', '不支持该测试动作')
  return production(args, kind === 'live')
}
