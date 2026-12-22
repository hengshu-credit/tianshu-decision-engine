import request from '@/api/request'
import { getFile } from '@/api/sftpFiles'
import { executeTransferTask, startActivity } from '@/api/transferTask'
import { check, engineId, requireAction, same, unwrap } from './engineSafety'

const deliveryModes = ['DRAFT', 'SUBMIT', 'PUBLISH']

// 复用控制台的分块上传与会话绑定。模型只提供个人目录中的引用，不能指定主机路径、下载地址或上传内容。
async function original(args, file, signal) {
  if (args.packagePath) {
    check(!file, '请选择本地原件或个人 ai/ 文件之一')
    const path = args.packagePath.replace(/^\//, '')
    check(path.startsWith('ai/') && !/[\\:%?#]/.test(path) && !Array.from(path).some(c => c.charCodeAt(0) < 32) &&
      !path.split('/').some(part => !part || part === '.' || part === '..') && /\.zip$/i.test(path),
    '只允许个人 ai/ 下的 ZIP 文件')
    const blob = await unwrap(getFile({ source: 'ENGINE' }, path, false, signal))
    file = new File([blob], path.split('/').at(-1), { type: 'application/zip' })
  }
  check(file?.size && /\.zip$/i.test(file.name), '请选择完整的 ZIP 配置包')
  return file
}

function task(file, signal) {
  return async (operation, options, digest) => {
    signal?.throwIfAborted()
    const activity = startActivity('助手迁移 · ' + file.name, true)
    const cancel = () => activity.controller.abort()
    signal?.addEventListener('abort', cancel, { once: true })
    try {
      return await unwrap(executeTransferTask({ operation, options, digest }, file, activity))
    } finally {
      signal?.removeEventListener('abort', cancel)
    }
  }
}

function choices(row, member, delivery) {
  const project = row.resourceType === 'PROJECT'
  const reused = row.builtIn === true || !!row.reused || (project && !!row.targetId)
  const draft = row.pythonDraftOnly === true
  return {
    member, key: row.key, targetId: row.targetId || null,
    expectedTargetSnapshot: row.targetSnapshotId || null, expectedTargetDigest: row.targetDigest || null,
    targetCode: row.targetCode || row.resourceCode, targetName: row.targetName || row.resourceName,
    targetVersion: row.targetVersion || null, latest: row.sourceLatest === true && !row.targetId,
    action: reused ? 'REUSE' : project || draft ? 'CREATE' : 'NEW_VERSION',
    delivery: reused || draft ? 'DRAFT' : project ? 'PUBLISH' : delivery,
    resourceBindings: {}, fieldBindings: {}, versionBindings: {},
  }
}

function problems(report, rows) {
  const issues = [...(report.issues || []), ...(report.problems || []), ...(report.errors || []), ...(report.permissionIssues || []),
    ...(report.missingFunctionLibraries || []), ...(report.missingPythonEnvironments || [])]
  if (report.modelScanIssue) issues.push(report.modelScanIssue)
  if (report.overwriteCandidates?.length || report.resourceUpdates?.length || report.functionUpdates?.length ||
      rows.some(r => r.requiresOverwrite || ['OVERWRITE', 'OVERWRITE_FIXED', 'SUFFIX'].includes(r.selectedAction) ||
        (r.conflictType && !r.reused && !r.builtIn && r.selectedAction !== 'REUSE')))
    issues.push('存在覆盖、升级或规则编码冲突，需在离线迁移页面逐项复核')
  if (report.skippedResources?.length || rows.some(r => r.selectedAction === 'SKIP' || r.selected === false))
    issues.push('存在跳过项，无法按整包送审')
  if (report.associations?.some(a => !a.resolved) || report.versionAssociations?.some(a => !a.valid))
    issues.push('外部引用或固定版本尚未绑定')
  if (!rows.length) issues.push('没有可导入的资源')
  if (rows.some(r => !r.key || !r.resourceType) || new Set(rows.map(r => r.key)).size !== rows.length)
    issues.push('资源标识缺失或重复，请核对原包')
  return issues
}

function checkEnvironment(rows, delivery, issues) {
  if (delivery !== 'DRAFT' && rows.some(r => !r.reused && r.environmentChecks?.some(c => c.status === 'MISSING')))
    issues.push('预检存在缺失的环境字段')
}

function verifySelection(rows, checked) {
  const identity = list => list.map(row => [
    row.member, row.key, row.targetId, row.expectedTargetSnapshot, row.expectedTargetDigest, row.action, row.delivery,
  ])
  same(identity(rows), identity(checked))
}

// 服务端按成员隔离键，project-set.json 只含编码，中文名称必须取已核验的项目主记录。
export function planSet(report, delivery) {
  const rows = [], members = [], issues = []
  const projects = Object.create(null)
  for (const group of report.projects || []) {
    const list = group.reviewRows || []
    const roots = list.filter(r => r.resourceType === 'PROJECT')
    const code = group.code
    check(code && !Object.hasOwn(projects, code) && roots.length === 1 && roots[0].resourceCode === code &&
      list.every(r => r.member === code), '项目清单或资源归属不一致')
    const name = roots[0].resourceName
    check(name && !roots[0].targetId, '无法确认原项目名或目标项目已存在，请核对导入范围')
    projects[code] = { mode: 'NEW', code, name }
    const invalid = problems(group, list)
    if (group.resources != null && Number(group.resources) !== list.length) invalid.push('项目资源明细不完整')
    const needsBinding = list.some(r => !r.reused && ['SFTP', 'DATABASE', 'EXTERNAL_DATASOURCE'].includes(r.resourceType))
    if (delivery !== 'DRAFT' && needsBinding && !group.installationBound)
      invalid.push('请先配置目标安装的连接与凭据绑定，或明确选择 DRAFT')
    checkEnvironment(list, delivery, invalid)
    issues.push(...invalid.map(reason => ({ member: code, reason })))
    const selected = list.map(r => choices(r, code, delivery))
    rows.push(...selected)
    members.push({ code, name, count: selected.length, installationBound: group.installationBound,
      reuse: selected.filter(r => r.action === 'REUSE').length, publish: selected.filter(r => r.delivery === 'PUBLISH').length })
  }
  check(rows.length && deliveryModes.includes(delivery), '请选择有效的项目合集及交付方式')
  return { rows, members, issues, decisions: { projects, global: { mode: 'GLOBAL' }, rows } }
}

export async function migration(args, supplied, signal) {
  const file = await original(args, supplied, signal)
  const run = task(file, signal)
  const set = args.packageKind ? args.packageKind === 'PROJECT_SET' : /\.project-set\.zip$/i.test(file.name)
  const delivery = args.delivery || 'DRAFT'
  check(deliveryModes.includes(delivery), '交付方式无效')
  let options, before, members, issues, rows, originalDigest
  if (set) {
    check(!args.projectId && !args.projectCode && !args.projectName, '合集按原项目分别新建，不能指定统一目标')
    const report = await run('SET_PREVIEW', { updateFunctions: false, setTargets: {} })
    const plan = planSet(report, delivery)
    members = plan.members
    issues = plan.issues
    rows = plan.rows
    options = { setTargets: {}, setOverwriteSelections: {}, updateFunctions: false, skipTestCases: false, decisions: plan.decisions }
  } else {
    const id = args.projectId ? engineId(args.projectId) : null
    if (id) requireAction('transfer:import', id)
    check(id ? !args.projectCode && !args.projectName : args.projectCode?.trim() && args.projectName?.trim(),
      '单包请选择目标项目 ID，或明确新建项目编码与名称')
    options = {
      targetScope: 'PROJECT', targetProjectId: id, createProject: !id, projectCode: args.projectCode || null,
      projectName: args.projectName || null, publishRules: false, updateFunctions: false, variablePolicy: 'REUSE',
      resourcePolicy: 'SUFFIX', suffix: '_imported', projectBindings: {}, resourceBindings: {}, fieldBindings: {},
      versionBindings: {}, resourceActions: {}, overwriteSelection: {},
    }
    const report = await run('PREVIEW', options)
    originalDigest = report.packageDigest
    const list = report.resources || []
    issues = problems(report, list)
    checkEnvironment(list, delivery, issues)
    if (list.filter(row => row.resourceType === 'PROJECT').length > 1)
      issues.push('普通包包含多个项目，请在迁移页逐项指定去向，或提供项目合集')
    rows = list.map(row => choices(row, '', delivery))
    members = [{ projectId: id, code: args.projectCode, name: args.projectName, count: rows.length }]
    options.decisions = { projects: {}, global: { mode: 'GLOBAL' }, rows }
  }
  const operation = set ? 'SET_PREVIEW' : 'PREVIEW'
  const digest = report => set ? report.digest : report.packageDigest
  if (!issues.length) {
    before = await run(operation, options)
    if (set) {
      const verified = planSet(before, delivery)
      issues.push(...verified.issues)
      same(members, verified.members)
      verifySelection(rows, verified.rows)
    } else {
      const checked = before.resources || []
      same(originalDigest, before.packageDigest)
      issues.push(...problems(before, checked))
      checkEnvironment(checked, delivery, issues)
      verifySelection(rows, checked.map(row => choices(row, '', delivery)))
    }
    if (!digest(before) || (set ? before.ready !== true : before.ready === false)) issues.push('服务端未确认预检结果')
    if (args.confirmationDigest && args.confirmationDigest !== digest(before))
      issues.push('原包或预检选项与上次确认不一致，需重新核对')
  }
  const preview = {
    file: file.name, packageKind: set ? 'PROJECT_SET' : 'RESOURCE', delivery, members,
    selected: rows.length, publish: rows.filter(r => r.delivery === 'PUBLISH').length,
    reuse: rows.filter(r => r.action === 'REUSE').length, issues: issues.slice(0, 10),
    submitAllowed: !issues.length && !args.previewOnly, confirmationDigest: before && digest(before),
    digestBasis: 'confirmationDigest 只与原计划的预检确认摘要比较，合集的 ZIP 文件摘要另见 packageDigest',
    skipTestCases: false,
    notice: args.previewOnly ? '仅预检，未提交审批。' : '原包整包送审，审批通过后异步执行。发布会触发固定用例回归，可能调用外部服务。',
  }
  if (args.previewOnly) return { preview, previewOnly: true }
  return {
    preview,
    blocked: issues.length ? '迁移预检未通过，未提交审批' : '',
    async commit(guard) {
      check(preview.submitAllowed, '迁移预检未通过')
      // 同一个 File 复用已完成分块，提交时服务端重新检查摘要、版本和权限。
      guard()
      const data = await run(set ? 'SET_PLAN_SUBMIT' : 'PLAN_SUBMIT', options, preview.confirmationDigest)
      check(data?.approvalRequestId && data.planId, '缺少提交回执，请查我的申请，禁止重新提交')
      const { digest: zipDigest, ...receipt } = data
      return { data: { ...receipt, packageDigest: data.packageDigest || zipDigest, confirmationDigest: preview.confirmationDigest,
        digestBasis: preview.digestBasis, skipTestCases: false, selected: preview.selected, publish: preview.publish, reuse: preview.reuse, members,
        next: '使用 approval_diff 核对原申请，transfer_plan 按 planId 读取清单和状态。不要用计划号查迁移日志' } }
    },
  }
}

export function resumeImport(args) {
  const data = { planId: engineId(args.planId), failureStamp: args.failureStamp, reason: args.reason }
  check(data.failureStamp && data.reason?.trim(), '请先查原计划并说明修复依据')
  return {
    preview: { ...data, action: '从原计划的失败处继续，可能重跑本步骤的回归及外部调用' },
    commit(guard) {
      guard()
      return request.post('/rule/ai/transfers/resume', data, { inlineError: true, timeout: 30000 })
    },
  }
}
