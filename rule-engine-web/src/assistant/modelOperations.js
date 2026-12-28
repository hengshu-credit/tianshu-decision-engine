import { getModel, uploadModel, updateModel, getModelDraftTestContext, executeModelDraft } from '@/api/model'
import { getWorkspaceDraft, saveGovernanceDraft } from '@/api/governance'
import {
  getPythonRuntimeStatus,
  getPythonRollout,
  inspectPythonPackage,
  beginPythonModelDraft,
  readPythonModelFile,
  readPythonModelControls,
  savePythonModelFiles,
  listPythonEnvironments,
} from '@/api/pythonModel'
import { hasPermission } from '@/security/permissionState'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import {
  createPythonConfigForm,
  pythonConfigJson,
  PYTHON_PACKAGE,
  isPythonPackageFile,
  pythonField,
} from '@/utils/pythonModel'
import { ONNX_TASKS, createOnnxConfig, onnxRuntimePayload } from '@/constants/onnxTasks'
import { referenceFields, mapFields, readMapping, modelConfig } from './modelFields'
import { engineId, summaryOnly, assertArguments } from './engineActions'

const requireValue = (test, msg) => {
  if (!test) throw Error(msg)
}
const unwrap = async (p) => (await p).data
const same = (x, y) =>
  requireValue(stringifyExactJson(x) === stringifyExactJson(y), '模型、引用、文件或版本已变化，请重新预览')
const own = (o, k) => Object.prototype.hasOwnProperty.call(o, k)
const pick = (o, keys) =>
  Object.fromEntries(
    keys
      .split(' ')
      .filter((k) => own(o, k))
      .map((k) => [k, o[k]]),
  )
function permit(code, projectId) {
  requireValue(
    hasPermission(
      code,
      projectId && String(projectId) !== '0' ? { projectId, scope: 'PROJECT' } : { scope: 'GLOBAL' },
    ),
    '当前账户缺少 ' + code + ' 权限',
  )
}
function pythonAccess() {
  permit('model:python-code')
}
const project = (v) => (String(v) === '0' ? 0 : engineId(v))
async function snapshot(args, edit = true) {
  const modelId = engineId(args.modelId)
  const current = await unwrap(getModel(modelId))
  requireValue(current && String(current.id) === modelId, '模型不存在或无法访问')
  permit(edit ? 'model:edit' : 'model:view', current.projectId)
  const draft = edit || args.draftId ? await unwrap(getWorkspaceDraft('MODEL', modelId)) : null
  if (args.draftId)
    requireValue(draft && String(draft.id) === engineId(args.draftId), '原草稿已变化，请重新选择')
  if (draft?.id)
    requireValue(
      draft.status === 'EDITING' &&
        draft.draftSnapshotJson &&
        draft.snapshotDigest &&
        String(draft.resourceId) === modelId,
      '只能修改本人仍在编辑且归属一致的模型草稿',
    )
  const model = draft?.draftSnapshotJson ? parseMetadataResponse(draft.draftSnapshotJson) : current
  requireValue(
    model &&
      String(model.id || draft?.resourceId) === modelId &&
      String(model.projectId || 0) === String(current.projectId || 0),
    '模型或项目归属不一致',
  )
  return { model, modelId, draftId: draft?.id ? String(draft.id) : null, digest: draft?.snapshotDigest }
}
function contract({ model, modelId, draftId, digest }) {
  const config = modelConfig(model)
  const fields = (dir) =>
    (dir === 'INPUT' ? model.inputFields : model.outputFields)?.map((f) => ({
      ...pick(
        f,
        'id fieldName fieldType dataType fieldLabel varId refType scriptName validValues recordResult',
      ),
      ...(model.modelFormat === PYTHON_PACKAGE
        ? pick(pythonField(config, dir, f.fieldName), 'required nullable types')
        : {}),
    }))
  return {
    modelId,
    draftId,
    digest,
    ...pick(
      model,
      'modelName modelFormat modelType modelVersion currentVersion modelDigest projectId preloadOnStartup executionTimeoutMs',
    ),
    inputFields: fields('INPUT'),
    outputFields: fields('OUTPUT'),
    ...(model.modelFormat === 'ONNX' ? pick(config, 'onnxTaskType executionProvider nodeMetadata') : {}),
    ...(model.modelFormat === PYTHON_PACKAGE && hasPermission('model:python-code')
      ? {
          entrypoint: config.entrypoint,
          environmentVersionId: config.environmentVersionId,
          files: (config.files || [])
            .filter((f) => f.path?.endsWith('.py'))
            .map((f) => pick(f, 'path sha256 size')),
        }
      : {}),
  }
}
export function pythonPath(path) {
  requireValue(
    typeof path === 'string' &&
      path.length <= 512 &&
      path.endsWith('.py') &&
      !/[\\:]/.test(path) &&
      !Array.from(path).some((c) => c.charCodeAt(0) < 32) &&
      path.split('/').every((s) => s && s !== '.' && s !== '..'),
    '请选择包内 .py 相对路径，不能使用绝对路径或父目录',
  )
  return path
}
export function applyCodeEdits(source, edits) {
  requireValue(typeof source === 'string' && source.length <= 500000, '请选择可预览的文本文件')
  requireValue(
    Array.isArray(edits) && edits.length > 0 && edits.length <= 15,
    '每次修复需要 1 至 15 处明确的文本修改',
  )
  const ranges = edits
    .map((edit) => {
      requireValue(
        typeof edit.before === 'string' &&
          edit.before.trim() &&
          typeof edit.after === 'string' &&
          edit.before !== edit.after,
        '每项必须提供不同的 before 和 after',
      )
      const pos = source.indexOf(edit.before)
      requireValue(
        pos >= 0 && pos === source.lastIndexOf(edit.before),
        '原代码不存在或不唯一，请附带足够的上下文',
      )
      requireValue(!edit.after.includes('\0'), '不能写入二进制内容')
      return { ...edit, pos, end: pos + edit.before.length, line: source.slice(0, pos).split('\n').length }
    })
    .sort((a, b) => b.pos - a.pos)
  let next = source,
    previous = source.length
  for (const h of ranges) {
    requireValue(h.end <= previous, '修改范围重叠，请合并后预览')
    next = next.slice(0, h.pos) + h.after + next.slice(h.end)
    previous = h.pos
  }
  requireValue(next !== source && next.trim() && next.length <= 500000, '修复后文件为空、内容无变化或超长')
  return {
    next,
    changes: ranges.reverse().map((r) => ({ field: '第 ' + r.line + ' 行', before: r.before, after: r.after })),
  }
}
async function sourceFile(a) {
  pythonAccess()
  const id = engineId(a.modelId),
    path = pythonPath(a.path)
  requireValue(Boolean(a.draftId) !== Boolean(a.version), '请选择一个草稿 ID 或已发布版本号')
  const expected = a.draftId ? engineId(a.draftId) : null
  const version = a.version ? engineId(a.version) : null
  const file = await unwrap(readPythonModelFile(id, expected, version, path))
  requireValue(file?.path === path && file.sha256 && typeof file.text === 'string', '模型文件已变化或不可读取')
  return file
}
export async function inspectModelAction(name, args) {
  if (name === 'inspect_model_contract') return summaryOnly(contract(await snapshot(args, false)))
  if (name === 'inspect_model_refs') {
    const refs = await referenceFields(project(args.projectId))
    return {
      fields: refs
        .filter(
          (r) => !args.keyword || r.refCode.includes(args.keyword) || r.displayName.includes(args.keyword),
        )
        .slice(0, 100)
        .map((r) => ({
          refType: r.refType,
          varId: String(r.id),
          name: r.refCode,
          label: r.refLabel.label,
          type: r.varType,
        })),
    }
  }
  pythonAccess()
  if (name === 'inspect_python_runtime')
    return summaryOnly(await unwrap(getPythonRuntimeStatus(engineId(args.modelId))))
  if (name === 'inspect_python_rollout')
    return summaryOnly(await unwrap(getPythonRollout(engineId(args.modelId), engineId(args.requestId))))
  if (name === 'inspect_python_environments') {
    const items = await unwrap(listPythonEnvironments(args.projectId ? project(args.projectId) : null))
    return {
      environments: (items || []).map((r) =>
        pick(r, 'id projectId version name status environmentName pythonVersion digest'),
      ),
    }
  }
  if (name === 'inspect_python_source') {
    const file = await sourceFile(args)
    const lines = file.text.split('\n')
    const start = Math.max(1, args.start || 1),
      end = Math.min(lines.length, start + Math.max(1, Math.min(180, args.limit || 100)) - 1)
    requireValue(end >= start, '起始行超出范围')
    const selected = lines.slice(start - 1, end)
    let bytes = 0
    const excerpt = []
    for (const line of selected) {
      if ((bytes += line.length) > 19500) break
      const hidden =
        /passw(or)?d|secret|api[_-]?key|authorization|bearer\s|-----BEGIN|private[_-]?key|(?:^|\W)token\s*=|sk-[\w-]{12}/i.test(
          line,
        )
      excerpt.push(hidden ? '# [此行涉及凭据，已隐藏]' : summaryOnly(line))
    }
    requireValue(excerpt.length, '该行过长，请在原生代码编辑器核对')
    return {
      modelId: args.modelId,
      draftId: args.draftId,
      version: args.version,
      path: file.path,
      sha256: file.sha256,
      totalLines: lines.length,
      start,
      end: start + excerpt.length - 1,
      code: excerpt.join('\n'),
      notice: '仅供代码审查。点击引用并发送后，片段会交给所选模型。',
    }
  }
  throw Error('未登记的模型查询')
}
function settingsFor(settings, upload = false) {
  const allowed = [
    'preloadOnStartup',
    'executionTimeoutMs',
    'description',
    ...(upload ? ['modelType', 'onnxTaskType', 'onnxConfig'] : []),
  ]
  requireValue(
    Object.keys(settings).every((k) => allowed.includes(k)),
    '设置中包含不支持的字段，请在模型详情核对',
  )
  const output = { ...settings }
  if (own(settings, 'executionTimeoutMs')) {
    requireValue(
      Number.isSafeInteger(settings.executionTimeoutMs) && settings.executionTimeoutMs > 0,
      '超时需为正整数毫秒',
    )
  }
  if (own(settings, 'preloadOnStartup')) {
    requireValue([true, false, 1, 0].includes(settings.preloadOnStartup), '预加载需使用布尔值或 0 / 1')
    output.preloadOnStartup = Number(settings.preloadOnStartup)
  }
  return output
}
function runtimePayload(python) {
  const cfg = {
    ...createPythonConfigForm(),
    ...python,
    warmupJson: stringifyExactJson(python.warmupCases || []),
  }
  requireValue(typeof cfg.environmentVersionId === 'string' && /^[0-9a-f]{64}$/.test(cfg.environmentVersionId),
    '请提供已就绪的 Python 环境版本 ID')
  requireValue(
    ['PAYLOAD', 'PARAMETERS'].includes(cfg.inputMode) && ['FUNCTION', 'FACTORY'].includes(cfg.kind),
    '请核对入口类型与输入模式',
  )
  requireValue(typeof cfg.target === 'string' && cfg.target.trim(), '缺少明确的 Python 入口')
  if (cfg.workers != null)
    requireValue(Number.isInteger(cfg.workers) && cfg.workers > 0, 'Worker 数必须为正整数')
  return parseExactJson(pythonConfigJson(cfg))
}
function uploadForm(args, file) {
  const projectId = project(args.projectId)
  const form = new FormData()
  form.append('file', file, file.name)
  if (projectId) form.append('projectId', projectId)
  return form
}
async function upload(args, file, signal) {
  const projectId = project(args.projectId)
  permit('model:upload', projectId)
  permit('model:create', projectId)
  requireValue(file?.size, '请在本机选择模型文件')
  const format = isPythonPackageFile(file.name) ? PYTHON_PACKAGE : file.name.split('.').at(-1).toUpperCase()
  requireValue(['PMML', 'ONNX', PYTHON_PACKAGE].includes(format), '支持 PMML、ONNX、Python 文件或模型包')
  const settings = settingsFor({ preloadOnStartup: 0, executionTimeoutMs: 120000, ...args.settings }, true)
  const cfg = {
    scope: projectId ? 'PROJECT' : 'GLOBAL',
    modelCode: args.modelCode,
    modelName: args.modelName,
    ...settings,
  }
  if (format === 'ONNX') {
    const task = settings.onnxTaskType || 'GENERIC'
    requireValue(
      ONNX_TASKS.some((t) => t.value === task),
      '请选择天枢支持的 ONNX 任务类型',
    )
    cfg.onnxTaskType = task
    cfg.onnxConfig = {
      ...createOnnxConfig(task),
      ...settings.onnxConfig,
      ...onnxRuntimePayload(settings.onnxConfig || {}),
    }
  } else requireValue(!settings.onnxTaskType && !settings.onnxConfig, '当前模型不支持 ONNX 参数')
  if (format === PYTHON_PACKAGE) {
    pythonAccess()
    cfg.modelType = 'PYTHON'
    const python = { ...args.python }
    if (!python.target) {
      const { candidates = [] } = await unwrap(inspectPythonPackage(uploadForm(args, file), undefined, signal))
      signal?.throwIfAborted()
      if (candidates.length !== 1)
        return {
          blocked: '需从静态检查结果中明确 Python 入口后重新预览',
          preview: { filename: file.name, candidates: summaryOnly(candidates) },
        }
      const candidate = candidates[0]
      Object.assign(python, pick(candidate, 'target kind method inputMode'))
    }
    if (!python.environmentVersionId) {
      const envs = await unwrap(listPythonEnvironments(projectId))
      if (envs?.length === 1) python.environmentVersionId = envs[0].id
      else
        return {
          blocked: '请明确已就绪的环境版本 ID',
          preview: { filename: file.name, python, choices: envs?.map((e) => pick(e, 'name id pythonVersion')) },
        }
    }
    cfg.pythonConfig = runtimePayload(python)
  }
  return {
    preview: { projectId, format, filename: file.name, bytes: file.size, ...cfg },
    async commit(guard) {
      const form = uploadForm(args, file)
      for (const [key, value] of Object.entries(cfg))
        if (value != null)
          form.append(key, typeof value === 'object' ? stringifyExactJson(value) : String(value))
      signal?.throwIfAborted()
      guard()
      return uploadModel(form, undefined, signal)
    },
  }
}

async function binding(args, file) {
  const rows = [...(args.fields || []), ...(await readMapping(file))]
  assertArguments(rows)
  const settings = settingsFor(args.settings || {})
  const load = async () => {
    const base = await snapshot(args)
    const { model } = base
    requireValue(['PMML', 'ONNX', PYTHON_PACKAGE].includes(model.modelFormat), '模型格式不支持自动映射')
    if (model.modelFormat === PYTHON_PACKAGE) pythonAccess()
    const refs = await referenceFields(model.projectId)
    const mapped = mapFields(model, rows, refs)
    const changes = [...mapped.changes]
    const input = { ...mapped.testInput, ...(args.testInput || {}) }
    for (const [key, value] of Object.entries(settings)) {
      if (model[key] !== value) changes.push({ field: key, before: model[key], after: value })
    }
    const next = { ...mapped.result, ...settings }
    if (Object.keys(input).length && model.modelFormat !== PYTHON_PACKAGE) {
      const config = modelConfig(model)
      const testParams = stringifyExactJson(input)
      if (config.testParams !== testParams) {
        changes.push({
          field: 'testParams',
          before: config.testParams ? '已保存的测试样例' : '未设置',
          after: input,
        })
        next.modelConfig = stringifyExactJson({ ...config, testParams, testParamsSource: 'SAVED' })
      }
    }
    return {
      base,
      next,
      input,
      changes,
      issues: mapped.issues,
      unmatched: mapped.unmatched,
      bindings: mapped.bindings,
    }
  }
  const first = await load()
  const { base, next, input, issues, changes, bindings, unmatched } = first
  return {
    preview: {
      modelId: base.modelId,
      draftId: base.draftId,
      projectId: next.projectId,
      format: next.modelFormat,
      name: next.modelName,
      changes,
      bindings,
      unmatched,
      issues,
      testInput: input,
    },
    blocked: issues.length
      ? issues.slice(0, 4).join('；')
      : !changes.length
        ? '没有可保存的变更。请核对字段原名和稳定 ID，或直接试算现有草稿。'
        : '',
    async commit(guard) {
      requireValue(!issues.length && changes.length, '请先处理映射问题')
      same(first, await load())
      guard()
      const response = base.draftId
        ? await saveGovernanceDraft(base.draftId, {
            snapshotJson: stringifyExactJson(next),
            expectedSnapshotDigest: base.digest,
            changeSummary: '助手核对模型输入输出及运行配置',
          })
        : await updateModel(next)
      requireValue(response?.data?.id, '未收到模型草稿编号，请在原页面核对')
      return response
    },
  }
}
async function pythonEdit(kind, args) {
  pythonAccess()
  const base = await snapshot(args)
  const { model, modelId, draftId, digest } = base
  requireValue(model.modelFormat === PYTHON_PACKAGE, '请选择 Python 模型包')
  if (kind === 'python_workspace') {
    requireValue(!draftId && model.currentVersion, '已存在编辑草稿或没有当前发布版本，请核对模型版本')
    return {
      preview: { modelId, version: model.currentVersion, name: model.modelName },
      async commit(guard) {
        same(base, await snapshot(args))
        guard()
        return beginPythonModelDraft(modelId, model.currentVersion)
      },
    }
  }
  requireValue(draftId && digest && String(draftId) === String(args.draftId), '需要本人可编辑模型草稿')
  const config = modelConfig(model),
    tree = config.fileTreeDigest || config.treeDigest
  const changes = []
  const payload = {
    expectedSnapshotDigest: digest,
    expectedFileTreeDigest: tree,
    operationId: Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) =>
      b.toString(16).padStart(2, '0'),
    ).join(''),
    changes: [],
  }
  let file
  if (kind === 'python_patch') {
    requireValue(args.reason?.trim(), '请填写修复原因和验证方案')
    file = await sourceFile(args)
    const meta = config.files?.find((f) => f.path === args.path)
    requireValue(meta && meta.sha256 === file.sha256, '草稿文件与原始摘要不一致，请刷新版本')
    const patched = applyCodeEdits(file.text, args.edits)
    changes.push(...patched.changes)
    payload.changes = [
      { op: 'REPLACE_TEXT', path: args.path, text: patched.next, expectedOldSha256: file.sha256 },
    ]
  } else {
    const controls = await unwrap(readPythonModelControls(modelId, draftId, null))
    const cfg = args.python || {}
    if (Object.keys(cfg).length) {
      const { entrypoint, ...rest } = controls
      const merged = {
        ...pick(rest, 'environmentVersionId warmupCases workers'),
        ...pick(entrypoint || {}, 'kind target method inputMode'),
        ...cfg,
      }
      payload.pythonConfig = runtimePayload(merged)
      for (const [key, value] of Object.entries(cfg))
        changes.push({
          field: key,
          before: own(entrypoint || {}, key) ? entrypoint[key] : rest[key],
          after: value,
        })
    }
    for (const k of ['inputSchema', 'outputSchema']) {
      if (args[k] && Object.keys(args[k]).length) {
        payload[k] = args[k]
        changes.push({ field: k, before: config[k], after: args[k] })
      }
    }
    requireValue(changes.length, '请指定入口、环境、验分或契约修改')
  }
  return {
    preview: { modelId, draftId, path: args.path, sha256: file?.sha256, reason: args.reason, changes },
    async commit(guard) {
      same(base, await snapshot(args))
      if (file) same(file.sha256, (await sourceFile(args)).sha256)
      guard()
      const saved = await savePythonModelFiles(modelId, draftId, stringifyExactJson(payload))
      requireValue(
        String(saved.data?.id) === String(draftId) && saved.data?.snapshotDigest,
        '未取得新草稿摘要，请核对版本',
      )
      return saved
    },
  }
}
export async function prepareModelAction(kind, args, file, signal) {
  if (kind === 'model_upload') return upload(args, file, signal)
  if (kind === 'model_bind') return binding(args, file)
  if (kind === 'model_trial') {
    const modelId = engineId(args.modelId),
      draftId = engineId(args.draftId)
    const load = () => unwrap(getModelDraftTestContext(modelId, draftId))
    const context = await load()
    requireValue(
      context.configurationDigest && String(context.modelId) === modelId && String(context.draftId) === draftId,
      '草稿测试身份未确认',
    )
    const params = { ...context.schema?.sampleParams, ...args.params }
    return {
      preview: { modelId, draftId, params, configurationDigest: context.configurationDigest },
      async commit(guard) {
        same(context.configurationDigest, (await load()).configurationDigest)
        guard()
        return executeModelDraft(
          modelId,
          draftId,
          context.configurationDigest,
          stringifyExactJson(params),
          180000,
        )
      },
    }
  }
  if (['python_workspace', 'python_config', 'python_patch'].includes(kind)) return pythonEdit(kind, args)
  throw Error('不支持该模型操作')
}
