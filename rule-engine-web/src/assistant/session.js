import { reactive } from 'vue'
import {
  preferences,
  restore,
  removeSession,
  loadHistory,
  markSessionRun,
  setArchived,
  sessionMetadata,
  updateSessionMetadata,
  listSessions,
} from './sessions'
import { generatedFiles, linkedIds } from './conversationFiles'
import { effortFor, effortLabel } from './modelOptions.mjs'
import { releaseDocuments } from './office'
import { getCurrentUser, hasPermission } from '@/security/permissionState'
import {
  aiOptions,
  aiLibrary,
  aiStatus,
  askAssistant,
  runWorkspace,
  stopChat,
  saveTurnChange,
  saveConversationVersions,
} from '@/api/assistant'
import { automaticWorkspaceTool, canExecute, workspaceLabels, workspaceProposal, workspaceTask } from './workspaceTools'
import { engineService, mcpRequest } from './mcp'
import { automatic, isQuery, matchGuide, parseProposal, proposalTools } from './engineGuide'

export const AI_PERMISSION = 'account:ai-use'
export const allowed = () => Boolean(getCurrentUser()?.userId && hasPermission(AI_PERMISSION))
// 内网 HTTP 上 randomUUID 可能不可用，getRandomValues 同样提供密码学随机数。
export function randomId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
}
export const commands = [
  ['/help', '查看命令'],
  ['/new', '新建会话'],
  ['/model', '选择对话模型'],
  ['/effort', '调整思考强度'],
  ['/history', '查找历史会话'],
  ['/archive', '查看归档聊天'],
  ['/link', '复制当前会话链接'],
  ['/export', '导出当前会话为 Markdown'],
  ['/files', '查看会话文件'],
  ['/browser', '服务器浏览器 · 可加空格和网址'],
  ['/terminal', '隔离终端 · 可加空格和命令'],
  ['/office', '打开已有 Office 文档或 PDF'],
  ['/status', '查看本轮运行状态'],
  ['/plan', '进入计划模式'],
  ['/plan off', '退出计划模式'],
  ['/compact', '压缩 DSH 会话'],
  ['/goal', '查看或设定目标'],
  ['/goal pause', '暂停目标'],
  ['/goal resume', '继续目标'],
  ['/goal clear', '清除目标'],
  ['/permission', '选择授权模式'],
  ['/mcp', '选择已配置的 MCP 服务和工具'],
  ['/attach', '上传本地附件'],
  ['/sftp', '引用有权读取的 SFTP 文件'],
  ['/skill', '选择技能库或附件中的技能'],
  ['/stop', '停止当前会话'],
]
const fresh = () => ({
  conversation: randomId(),
  messages: [],
  updated: 0,
  archived: false,
  persisted: false,
  text: '',
  files: [],
  refs: [],
  skill: '',
  skipSkill: false,
  receipt: null,
  tool: '',
  workspaceTool: '',
  networkAccess: false,
  args: '{}',
  page: false,
  referencedPage: null,
  permissionMode: 'workspace-write',
  planning: false,
  officeId: '',
  officeError: '',
  documents: [],
  controller: null,
})
let store
// 会话由登录身份持有。切换工作台、侧栏和布局时，同一个请求继续运行。
if (typeof window !== 'undefined') window.addEventListener('tianshu:identity-change', () => disposeAssistant())
if (typeof window !== 'undefined') {
  window.addEventListener('pagehide', () => {
    if (!store) return
    releaseDocuments(store, { keepalive: true })
    for (const archived of store.archives || []) if (archived.documents?.length) releaseDocuments(archived, { keepalive: true })
  })
}
export function disposeAssistant() {
  if (store) {
    store.controller?.abort()
    store.authorization?.abort()
    releaseDocuments(store)
    for (const a of store.archives) if (a.documents) releaseDocuments(a)
    store = null
  }
}
export function assistant() {
  const identity = getCurrentUser()
  const key = JSON.stringify([identity?.userId, identity?.permissionVersion])
  if (store?.key === key) return store
  disposeAssistant()
  const s = reactive({
    ...fresh(),
    key,
    archives: [],
    settings: preferences(key),
    sessionMeta: sessionMetadata(key),
    historyError: false,
    historyEnabled: false,
    historyPending: false,
    authorization: null,
    get authorizing() {
      return Boolean(this.authorization)
    },
    dialog: '',
    model: '',
    models: [],
    effort: '',
    tools: [],
    systemModels: [],
    systemTools: [],
    builtinTools: [],
    builtins: [],
    entries: [],
    personalModels: [],
    extensionsEnabled: false,
    extensionError: '',
    mcpError: '',
    loaded: false,
    drawer: false,
    picking: false,
    pickTarget: '',
    source: null,
    loading: false,
    officePending: false,
  })
  store = s
  return s
}

export async function loadOptions(s) {
  if (s.loading || !allowed()) return
  s.loading = true
  try {
    const { data } = await aiOptions()
    if (s !== store) return
    s.systemModels = data.modelOptions
      ? data.modelOptions.map((m) => ({ ...m, key: m.id }))
      : data.models.map((id) => ({ key: id, name: id, efforts: [] }))
    s.systemTools = data.tools
    s.workspace = data.workspace
    if (!canExecute(s, s.workspaceTool)) s.workspaceTool = ''
    if (!s.workspace?.externalNetwork && !s.workspace?.externalBrowserOrigins?.length) s.networkAccess = false
    s.extensionsEnabled = data.extensionsEnabled === true
    if (s.extensionsEnabled) {
      await Promise.all([
        refreshLibrary(s).catch((e) => {
          s.extensionError = e.message
        }),
        refreshEngine(s),
      ])
      if (s !== store) return
    }
    rebuildCatalog(s)
    s.sftpRead = data.sftpRead === true
    s.sftpExternalRead = data.sftpExternalRead === true
    s.sftpWrite = data.sftpWrite === true
    if (!s.loaded && s.models.some((m) => m.key === s.settings.model)) {
      s.model = s.settings.model
      s.effort = s.settings.effort
    }
    const current = s.models.find((m) => m.key === s.model)
    if (!current) changeModel(s, s.models[0]?.key || '')
    else s.effort = effortFor(current, s.effort)
    if (!s.tools.some((tool) => tool.id === s.tool)) s.tool = ''
    s.loaded = true
    s.historyEnabled = data.historyEnabled === true
    if (s.historyEnabled) await loadHistory(s, () => store === s && allowed())
  } finally {
    s.loading = false
  }
}
export async function refreshLibrary(s) {
  const { data } = await aiLibrary()
  if (s !== store || !allowed()) return
  s.extensionError = ''
  s.builtins = data.builtins
  s.entries = data.entries
  s.personalModels = data.models.map((m) => ({ ...m, key: m.id }))
  rebuildCatalog(s)
}
export async function refreshEngine(s) {
  s.mcpError = ''
  s.builtinTools = []
  if (s.settings.builtinMcp) {
    try {
      const tools = await mcpRequest(engineService, '', AbortSignal.timeout(8000))
      if (s !== store || !allowed()) return
      s.builtinTools = tools.map((t) => ({
        id: 'engine:' + t.name,
        tool: t.name,
        label: t.description,
        engine: true,
        fields: t.inputSchema?.required || [],
        mode: t._meta?.['tianshu/mode'] || 'read',
        example: t.inputSchema?.examples?.[0],
      }))
    } catch (e) {
      s.mcpError = e.message
    }
  }
  rebuildCatalog(s)
}
export function rebuildCatalog(s) {
  s.models = [...s.systemModels.filter((m) => !s.settings.disabledModels.includes(m.key)), ...s.personalModels]
  const personal = s.entries
    .filter((e) => e.kind === 'mcp' && e.enabled)
    .flatMap((e) =>
      e.tools.map((name) => ({
        id: 'client:' + e.id + ':' + name,
        tool: name,
        label: e.name + ' · ' + name,
        client: true,
        url: e.url,
        auth: e.auth,
        oauth: e.auth === 'oauth',
        clientId: e.clientId,
        scope: e.scope,
      })),
    )
  s.tools = [...(s.settings.builtinMcp ? s.builtinTools : []), ...s.systemTools, ...personal]
  if (s.loaded && s.model && !s.models.some((m) => m.key === s.model)) changeModel(s, '')
  if (!s.tools.some((t) => t.id === s.tool && !s.settings.disabledTools.includes(t.id))) s.tool = ''
  if (s.skill.startsWith('installed/') && !s.entries.some((e) => 'installed/' + e.id === s.skill && e.enabled))
    s.skill = ''
  if (s.settings.disabledSkills.includes(s.skill)) s.skill = ''
}
export function skillChoices(s) {
  return [
    ...s.builtins
      .map((b) => ({ ...b, key: 'builtin/' + b.id }))
      .filter((b) => !s.settings.disabledSkills.includes(b.key)),
    ...s.entries
      .filter((e) => e.kind === 'skill' && e.enabled && s.settings.skills)
      .map((e) => ({ ...e, key: 'installed/' + e.id })),
  ]
}
export function suggestedSkill(s) {
  if (s.workspaceTool || !s.settings.matchSkills || s.skill || s.skipSkill || s.text.trimStart().startsWith('/')) return ''
  return matchGuide(skillChoices(s), s.text)
}
export function changeModel(s, key) {
  if (s.controller || s.model === key) return
  const model = s.models.find((m) => m.key === key)
  if (key && !model) return
  s.model = key
  s.effort = effortFor(model)
}
export function modelLabel(s) {
  const model = s.models.find((m) => m.key === s.model)
  const name = model?.name || s.model
  return s.effort ? name + ' · 思考强度 ' + effortLabel(s.effort) : name
}
export function closeConversation(s) {
  restore(s, null, fresh)
}
export function switchConversation(s, id) {
  restore(s, id, fresh)
}
function cloneForkMessage(message) {
  return {
    ...message,
    pending: false,
    failed: false,
    historical: false,
    files: (message.files || []).map((file) => ({ ...file, sftp: file.sftp ? { ...file.sftp } : file.sftp })),
    inputFiles: (message.inputFiles || []).map((file) => ({ ...file, sftp: file.sftp ? { ...file.sftp } : file.sftp })),
  }
}
export function forkConversation(s, id) {
  if (!s || s.controller || s.officePending || s.historyPending) return ''
  const target = s.conversation === id ? s : s.archives.find((item) => item.conversation === id)
  if (!target) return ''
  const title = listSessions(s, '', null).find((row) => row.id === id)?.title || '未命名会话'
  const fork = {
    conversation: randomId(),
    messages: (target.messages || []).map(cloneForkMessage),
    model: target.model,
    effort: target.effort,
    text: target.text || '',
    files: (target.files || []).map((file) => ({ ...file, sftp: file.sftp ? { ...file.sftp } : file.sftp })),
    refs: (target.refs || []).map((ref) => ({ ...ref })),
    page: Boolean(target.page),
    referencedPage: target.referencedPage ? { ...target.referencedPage } : null,
    permissionMode: target.permissionMode,
    networkAccess: Boolean(target.networkAccess),
    planning: Boolean(target.planning),
    archived: false,
    persisted: false,
    updated: Date.now(),
    remote: false,
  }
  s.archives.push(fork)
  updateSessionMetadata(s, fork.conversation, { title: title + '（分叉）' })
  restore(s, fork.conversation, fresh)
  return fork.conversation
}
export function archiveConversation(s, id, archived) {
  return setArchived(s, id, archived, fresh)
}
export async function deleteConversation(s, id) {
  if (s.historyPending || s.controller || s.officePending) return
  s.historyPending = true
  try {
    await removeSession(s, id, fresh)
  } finally {
    s.historyPending = false
  }
}
export async function stop(s) {
  const controller = s.controller
  if (!controller || controller.signal.aborted) return
  controller.abort()
  try {
    await stopChat(s.conversation)
  } finally {
    // 已停止的进程由服务端重建，保留会话标识和已完成的历史。
    if (s.controller === controller) s.controller = null
  }
}

export function contextFor(route) {
  const id = String(route.params?.id || '')
  if (!/^[1-9]\d*$/.test(id)) return null
  if (route.name === 'ModelDetail' && hasPermission('model:view')) return { type: 'MODEL', id }
  if ((route.name === 'RuleDetail' || route.path.startsWith('/designer/')) && hasPermission('rule:view')) {
    const source = route.query?.sourceType === 'REVISION' ? String(route.query.sourceId) : ''
    return { type: 'RULE', id, ...(/^[1-9]\d*$/.test(source) ? { revisionId: source } : {}) }
  }
  return null
}

// 只定位当时选取的对象，目标标识来自引擎画布，模型输出不参与导航。
export async function locateReference(router, ref) {
  if (
    !hasPermission('rule:view') ||
    !['DecisionTree', 'DecisionFlow'].includes(ref.page) ||
    !ref.elementId ||
    !ref.revision ||
    ref.lockVersion == null
  )
    throw Error('原位置不可用，请重新点选')
  const current = router.currentRoute.value
  const same =
    current.name === ref.page &&
    String(current.params.id) === ref.objectId &&
    String(current.matched.at(-1)?.instances.default?.viewRevision?.id) === ref.revision
  if (!same) {
    const result = await router.push({
      name: ref.page,
      params: { id: ref.objectId },
      query: { sourceType: 'REVISION', sourceId: ref.revision },
    })
    if (result) throw Error('已保留当前页面')
    await new Promise((resolve) => requestAnimationFrame(resolve))
  }
  const route = router.currentRoute.value
  if (route.name !== ref.page || String(route.params.id) !== ref.objectId) throw Error('无法进入原设计器')
  const view = route.matched.at(-1)?.instances.default
  await view?.draftGuardPromise
  for (let i = 0; view && !view.contentLoaded && i < 120; i++)
    await new Promise((resolve) => requestAnimationFrame(resolve))
  if (
    router.currentRoute.value !== route ||
    !hasPermission('rule:view') ||
    !view?.contentLoaded ||
    String(view.viewRevision?.id) !== ref.revision ||
    view.viewRevision.lockVersion !== ref.lockVersion
  )
    throw Error('修订已变化或尚未加载，请重新核对引用')
  const graph = view.graphDataForTools()
  const node = graph.nodes.some((n) => n.id === ref.elementId)
  const edge = graph.edges.some((e) => e.id === ref.elementId)
  if (node === edge) throw Error('无法唯一定位节点或连线，请重新点选')
  if (view.activeElement?.id !== ref.elementId)
    await view.locateGraphElement({ baseType: edge ? 'edge' : 'node', elementId: ref.elementId })
  else await view.focusGraphElement(ref.elementId)
}

// OAuth 弹窗和确认框是异步的，批准的目标、参数和附件发生变化时必须重新确认。
export function captureApproval(s, context) {
  const files = s.files.slice()
  const fingerprint = (page) =>
    JSON.stringify([
      s.conversation,
      s.text,
      s.model,
      s.effort,
      s.skill,
      s.receipt,
      s.tool,
      s.workspaceTool,
      s.tools.find((t) => t.id === s.tool),
      s.args,
      s.files.map((f) => f.sftp),
      s.refs,
      s.page,
      s.referencedPage,
      s.permissionMode,
      s.networkAccess,
      page,
    ])
  const approved = fingerprint(context)
  return (page) => {
    if (
      s !== store ||
      !allowed() ||
      fingerprint(page) !== approved ||
      files.length !== s.files.length ||
      files.some((f, i) => f !== s.files[i])
    ) {
      throw Error('调用内容或授权已变化，请重新确认')
    }
  }
}

export function prepareWorkspace(s, kind, input) {
  if (!allowed() || s !== store || s.controller || s.historyPending || s.authorizing) return
  const task = workspaceTask(s, kind, kind === 'terminal' ? { command: input } : { url: input })
  s.messages.push({
    local: true, text: workspaceLabels[kind], model: workspaceLabels[kind],
    names: [], labels: [], targets: [], files: [], workspaceAction: { task },
  })
  s.workspaceTool = ''
  s.text = ''
  markSessionRun(s)
}

export async function executeWorkspace(s, item, currentController) {
  const action = item.workspaceAction
  if (!action || action.started || !s.messages.includes(item) || s !== store || !allowed() ||
      s.historyPending || s.engineBusy || s.authorizing || s.officePending || (s.controller && s.controller !== currentController) ||
      !canExecute(s, action.task.kind)) return
  const controller = currentController || new AbortController()
  const conversation = s.conversation
  s.controller = controller
  action.started = true
  action.running = true
  markSessionRun(s)
  try {
    const { data } = await runWorkspace(
      {
        ...action.task,
        conversation,
        permissionMode: s.permissionMode,
        networkAccess: action.task.kind === 'browser' ? s.networkAccess : false,
      }, controller.signal,
    )
    if (controller.signal.aborted || s !== store || !allowed() || s.conversation !== conversation ||
        s.controller !== controller || !canExecute(s, action.task.kind)) return
    const { deliveries, ...result } = data
    item.files.push(...generatedFiles('', deliveries))
    action.result = {
      ...result,
      deliveries: (deliveries || []).map((delivery) => {
        const metadata = { ...delivery }
        delete metadata.data
        return metadata
      }),
    }
    if (automatic(s) && action.autonomous) await continueWorkspace(s, item, controller)
  } catch (e) {
    action.error = controller.signal.aborted ? '已停止' : e.message || '执行失败，请核对工具配置'
  } finally {
    action.running = false
    if (!currentController && s.controller === controller && !controller.signal.aborted) s.controller = null
  }
}

async function continueWorkspace(s, item, controller) {
  const action = item.workspaceAction
  const signal = controller.signal
  const conversation = s.conversation
  const rounds = Number(action.rounds || 0)
  const current = () => store === s && s.controller === controller && !signal.aborted && allowed() &&
    automatic(s) && !s.archived && s.conversation === conversation
  if (rounds >= 8 || !current()) return
  const result = action.result || {}
  const evidence = JSON.stringify({
    workspace: true,
    kind: action.task.kind,
    result: action.task.kind === 'browser'
      ? { title: result.title, url: result.url, text: String(result.text || '').slice(0, 16000),
          requests: result.requests, blocked: result.blocked }
      : { exitCode: result.exitCode, stdout: result.stdout, stderr: result.stderr, deliveries: result.deliveries },
  })
  if (evidence.length > 64000) throw Error('工具回执过长，已停止自动执行')
  const question = '根据本次服务器工具回执继续原任务。仅执行原问题明确要求的剩余步骤，完成后直接总结。'
  const { data } = await askAssistant(
    {
      conversation: s.conversation,
      model: s.model,
      reasoningEffort: s.effort || undefined,
      question,
      text: question,
      saveHistory: s.settings.history,
      resumeHistory: false,
      sftp: [],
      skill: null,
      tool: null,
      arguments: {},
    },
      [], signal, '', evidence, false, [], undefined, 'danger-full-access', automaticWorkspaceTool(s), randomId(), s.networkAccess,
  )
  if (!current()) return
  const next = data.finish === 'completed' && workspaceProposal(s, 'auto', data.answer)
  const nextItem = reactive({
    local: true,
    text: question,
    model: modelLabel(s),
    modelId: s.model,
    answer: next ? next.answer : data.answer,
    files: generatedFiles(data.answer, data.deliveries),
    names: [],
    labels: [],
    targets: [],
    steps: ['分析服务器工具回执', '获取下一步回答'],
    startedAt: Date.now(),
    turnId: randomId(),
    workspaceAction: next ? { task: next.task, rounds: rounds + 1, autonomous: true } : null,
  })
  s.messages.push(nextItem)
  markSessionRun(s)
  if (next) await executeWorkspace(s, nextItem, controller)
}

function cloneMessageValue(value, seen = new WeakMap()) {
  if (value == null || typeof value !== 'object') return value
  if (typeof File !== 'undefined' && value instanceof File) return value
  if (typeof Blob !== 'undefined' && value instanceof Blob) return value
  if (seen.has(value)) return seen.get(value)
  if (Array.isArray(value)) {
    const copy = []
    seen.set(value, copy)
    for (const item of value) copy.push(cloneMessageValue(item, seen))
    return copy
  }
  const copy = {}
  seen.set(value, copy)
  for (const [key, item] of Object.entries(value)) {
    if (!key.startsWith('_')) copy[key] = cloneMessageValue(item, seen)
  }
  return copy
}

function messageSnapshot(message) {
  const snapshot = cloneMessageValue(message)
  if (message?._versionRootId) snapshot._versionRootId = message._versionRootId
  if (Array.isArray(message?._versions)) {
    snapshot._versions = message._versions.map((record) => {
      if (!record) return null
      const value = record.message || record
      return {
        message: messageSnapshot(value),
        tail: Array.isArray(record.tail) ? record.tail.map((item) => messageSnapshot(item)) : [],
      }
    })
    snapshot._versionIndex = messageVersionIndex(message)
  }
  return snapshot
}

function replaceMessageState(target, state) {
  for (const key of Object.keys(target)) if (!key.startsWith('_')) delete target[key]
  Object.assign(target, cloneMessageValue(state))
}

function messageTail(s, message) {
  const index = s.messages.indexOf(message)
  if (index < 0) return []
  return s.messages.slice(index + 1).map((item) => messageSnapshot(item))
}

function saveMessageVersion(s, message) {
  if (!Array.isArray(message?._versions)) return
  const index = Number.isInteger(message._versionIndex) ? message._versionIndex : 0
  message._versions[index] = { message: messageSnapshot(message), tail: messageTail(s, message) }
}

export function messageVersionCount(message) {
  return Array.isArray(message?._versions) && message._versions.length > 1 ? message._versions.length : 1
}

export function messageVersionIndex(message) {
  if (!Array.isArray(message?._versions) || !message._versions.length) return 0
  return Math.min(Math.max(Number.isInteger(message._versionIndex) ? message._versionIndex : 0, 0), message._versions.length - 1)
}

export function switchMessageVersion(s, message, index) {
  if (messageVersionCount(message) < 2 || !Number.isInteger(index) || index < 0 || index >= message._versions.length)
    return false
  const current = messageVersionIndex(message)
  if (current === index) return true
  saveMessageVersion(s, message)
  const record = message._versions[index]
  if (!record) return false
  const target = record.message || record
  replaceMessageState(message, target)
  message._versionIndex = index
  const position = s.messages.indexOf(message)
  if (position >= 0) {
    s.messages.splice(position + 1)
    const tail = Array.isArray(record.tail) ? record.tail.map((item) => reactive(cloneMessageValue(item))) : []
    s.messages.push(...tail)
  }
  return true
}

function replaceEditedMessage(s, target, next) {
  const index = s.messages.indexOf(target)
  if (index < 0) throw Error('原问题已不在当前会话中，请重新打开会话')
  const versions = Array.isArray(target._versions) ? target._versions : [messageSnapshot(target)]
  const current = messageVersionIndex({ _versions: versions, _versionIndex: target._versionIndex })
  const rootId = target._versionRootId || target.turnId
  versions[current] = { message: messageSnapshot(target), tail: messageTail(s, target) }
  versions.push(null)
  const nextIndex = versions.length - 1
  s.messages.splice(index + 1)
  replaceMessageState(target, next)
  target._versionRootId = rootId
  target._versions = versions
  target._versionIndex = nextIndex
  return target
}

function serializeVersionMessage(message) {
  if (!message?.turnId) return null
  const result = { turnId: message.turnId }
  if (Array.isArray(message._versions) && message._versions.length > 1) {
    result.versionIndex = messageVersionIndex(message)
    result.versions = message._versions.map((record) => {
      if (!record) return null
      const source = record.message || record
      return {
        message: serializeVersionMessage(source),
        tail: Array.isArray(record.tail) ? record.tail.map(serializeVersionMessage).filter(Boolean) : [],
      }
    })
  }
  return result
}

export function serializeConversationVersions(s) {
  const roots = s.messages
    .filter((message) => Array.isArray(message._versions) && message._versions.length > 1)
    .map((message) => ({
      rootId: message._versionRootId || message.turnId,
      current: serializeVersionMessage(message),
    }))
    .filter((root) => root.current)
  if (!roots.length) return null
  return {
    visible: s.messages.map((message) => message.turnId).filter(Boolean),
    roots,
  }
}

export async function persistVersionState(s) {
  if (!s.historyEnabled || !s.settings.history) return
  for (const message of s.messages) saveMessageVersion(s, message)
  const state = serializeConversationVersions(s)
  if (!state) return
  try {
    await saveConversationVersions(s.conversation, state)
  } catch {
    // 历史正文已保存，版本辅助索引失败不影响本轮回答。
  }
}

export async function send(s, context, token, clientTool, evidence, editTarget = null) {
  const text = s.text.trim()
  if (!text || s.controller || s.archived || s.historyPending || s !== store || !allowed()) return
  const mode = s.planning ? 'read-only' : s.permissionMode
  const workspaceTool = s.workspaceTool || automaticWorkspaceTool(s)
  if (workspaceTool && (!canExecute(s, workspaceTool) || s.tool || s.skill || text.startsWith('/')))
    throw Error('请核对授权模式，服务器浏览器或隔离终端须单独选择')
  const links = linkedIds(text)
  if (links.includes(s.conversation)) throw Error('不能引用当前会话自身')
  if (links.length > 6) throw Error('每次最多引用 6 个会话')
  if (!s.model) throw Error('尚未配置对话模型，请联系管理员')
  const args = s.tool ? JSON.parse(s.args) : {}
  if (!args || typeof args !== 'object' || Array.isArray(args)) throw Error('工具参数应为 JSON 对象')
  const labels = s.refs.map((r) => r.label + (r.tag ? ' [' + r.tag + ']' : ''))
  const pageLabel = s.referencedPage?.title || s.source?.title
  const references = []
  if (s.page && pageLabel) references.push('引用页面：' + pageLabel)
  if (labels.length && s.source?.title && (!s.page || pageLabel !== s.source.title))
    references.push('点选页面：' + s.source.title)
  if (labels.length) {
    const counts = new Map()
    for (const label of labels) counts.set(label, (counts.get(label) || 0) + 1)
    references.push(
      '引用元素：' + Array.from(counts, ([label, n]) => (n === 1 ? label : label + ' × ' + n)).join('、'),
    )
  }
  if ([text, ...references].join('\n').length > 16000) throw Error('引用内容过长，请缩小框选范围或分次提问')
  const names = s.files.map((f) => f.location || f.name)
  if (s.receipt) {
    if (evidence || s.tool) throw Error('已有回执，请先分析回执或移除引用')
    evidence = JSON.stringify(s.receipt)
    names.push((s.receipt.workspace ? '工具回执 · ' : '天枢回执 · ') + s.receipt.title)
  }
  const payload = {
    conversation: s.conversation,
    question: text,
    saveHistory: s.settings.history,
    resumeHistory: s.messages.length > 0,
    model: s.model,
    ...(s.effort ? { reasoningEffort: s.effort } : {}),
    text: [text, ...references].join('\n'),
    context: s.page ? context : null,
    sftp: s.files.filter((f) => !f.file).map((f) => f.sftp || f.name),
    skill: s.skill || suggestedSkill(s) || null,
    tool: clientTool ? null : s.tool || null,
    arguments: args,
  }
  const tools = text.startsWith('/') ? [] : proposalTools(s, payload.skill)
  const controller = new AbortController()
  const inputFiles = s.files.slice()
  let item = reactive({
    turnId: randomId(),
    text,
    files: inputFiles,
    inputFiles,
    labels: [...new Set([s.page && pageLabel, labels.length && s.source?.title, ...labels].filter(Boolean))],
    names,
    targets: s.refs.filter(
      (r) =>
        ['DecisionFlow', 'DecisionTree'].includes(r.page) && r.elementId && r.revision && r.lockVersion != null,
    ),
    context: payload.context,
    model: modelLabel(s),
    modelId: s.model,
    partial: '',
    trace: [],
    status: '正在等待 DeepSeek Harness',
    pending: true,
    startedAt: Date.now(),
  })
  s.controller = controller
  if (editTarget) item = replaceEditedMessage(s, editTarget, item)
  else s.messages.push(item)
  markSessionRun(s)
  s.text = ''
  const original = s.conversation
  const monitor = async () => {
    if (s.controller !== controller || controller.signal.aborted || store !== s) return
    try {
      const { data } = await aiStatus(original)
      if (item.pending && !item.partial && data) item.status = data
    } catch {
      // 状态查询失败不影响正在运行的请求。
    }
    if (item.pending && !item.partial) timer = setTimeout(monitor, 2000)
  }
  let timer = setTimeout(monitor, 1500)
  try {
    const response = await askAssistant(
      payload,
      inputFiles.filter((f) => f.file).map((f) => f.file),
      controller.signal,
      token,
      evidence,
      tools.length > 0,
      links,
      (delta, reset) => {
        if (store !== s || s.controller !== controller || controller.signal.aborted || !item.pending) return
        clearTimeout(timer)
        item.partial = (reset ? '' : item.partial) + delta
        item.status = '正在生成回答'
      },
      mode,
      workspaceTool,
      item.turnId,
      s.networkAccess,
      (entry) => {
        if (store !== s || s.controller !== controller || controller.signal.aborted || !item.pending || !entry) return
        const key = entry.id || [entry.type, entry.time, entry.label].join('|')
        if (!item.trace.some((current) => (current.id || [current.type, current.time, current.label].join('|')) === key)) {
          item.trace.push(entry)
        }
        item.status = '正在执行 · ' + (entry.label || 'Harness 事件')
      },
    )
    if (store !== s || !allowed() || s.conversation !== original || controller.signal.aborted) return
    const result = response.data
    item.answer = result.answer
    item.partial = ''
    item.trace = Array.isArray(result.trace) ? result.trace : []
    for (const delivery of result.deliveries || []) {
      if (delivery.kind !== 'UPLOAD') continue
      const file = item.files.find((f) => f.file && f.name === delivery.name)
      if (file) {
        file.delivery = delivery
        if (delivery.status === 'SAVED') file.unsaved = false
      }
    }
    if (result.finish === 'completed' || !result.finish)
      item.files.push(...generatedFiles(result.answer, result.deliveries))
    if (payload.saveHistory && s.historyEnabled) s.persisted = true
    if (/^\/(plan|计划)(?:\s|$)/.test(text) && result.finish === 'completed')
      s.planning = !/^\/(plan|计划)\s+off$/.test(text)
    item.unchanged = result.finish === 'unchanged'
    item.steps = [
      payload.context && '读取已授权的' + (payload.context.type === 'RULE' ? '规则' : '模型'),
      s.files.length && '扫描并解析 ' + s.files.length + ' 份附件',
      links.length && '读取 ' + links.length + ' 个引用会话的全部已保存问答',
      s.receipt && (s.receipt.workspace ? '分析当前选择的工具回执' : '分析当前选择的天枢回执'),
      result.skill && '执行 Skill · ' + result.skill,
      (result.tool || clientTool) && '调用 MCP · ' + (clientTool || result.tool),
      text.startsWith('/') ? '处理 DSH 命令' : '获取 ' + item.model + ' 的回答',
    ].filter(Boolean)
    item.status = [
      result.skill && 'Skill · ' + result.skill,
      (result.tool || clientTool) && 'MCP · ' + (clientTool || result.tool),
      result.finish,
      (result.elapsedMs / 1000).toFixed(1) + ' 秒',
    ]
      .filter(Boolean)
      .join('  /  ')
    s.files = []
    s.refs = []
    s.skill = ''
    s.skipSkill = false
    s.receipt = null
    s.tool = ''
    s.workspaceTool = ''
    s.args = '{}'
    clearTimeout(timer)
    if (workspaceTool && result.finish === 'completed') {
      const proposal = workspaceProposal(s, workspaceTool, result.answer)
      if (proposal) {
        item.answer = proposal.answer
        item.workspaceAction = { task: proposal.task, rounds: 0, autonomous: workspaceTool === 'auto' }
        if (mode === 'danger-full-access' && automatic(s)) await executeWorkspace(s, item, controller)
      }
    }
    if (tools.length && !text.startsWith('/') && result.finish === 'completed') {
      const proposal = parseProposal(result.answer, tools)
      if (proposal) {
        item.answer = proposal.answer
        item.engineAction = { tool: proposal.tool, args: proposal.args, turnId: item.turnId }
        if (isQuery(proposalTools(s, payload.skill).find((t) => t.tool === proposal.tool)) || (mode === 'danger-full-access' && automatic(s)))
          await runAutomatic(s, item, payload, controller, mode)
      }
    }
  } catch (error) {
    item.failed = true
    item.status = controller.signal.aborted ? '已停止，可在本会话继续提问' : error.message || '请求失败'
    if (!s.text) s.text = text
  } finally {
    clearTimeout(timer)
    item.pending = false
    saveMessageVersion(s, item)
    await persistVersionState(s)
    if (s.controller === controller && !controller.signal.aborted) s.controller = null
  }
}

// 只从刚完成的回答进入。组件挂载、历史恢复和切换模式都不会启动操作。
async function runAutomatic(s, first, payload, controller, mode) {
  const { signal } = controller
  const seen = new Set()
  let item = first
  const current = () => store === s && s.controller === controller && !signal.aborted && allowed() &&
    (s.planning ? 'read-only' : s.permissionMode) === mode &&
    !s.archived && s.conversation === payload.conversation && s.model === payload.model &&
    (automatic(s) || isQuery(s.tools.find((tool) => tool.tool === item.engineAction?.tool)))
  while (current()) {
    const action = item.engineAction
    const tools = proposalTools(s, payload.skill)
    const tool = tools.find((t) => t.tool === action.tool)
    action.automatic = true
    const guard = () => {
      if (!current() || !tool || !proposalTools(s, payload.skill).includes(tool) || item.engineAction !== action)
        throw Error('身份、会话或授权已变化，已停止执行')
    }
    action.running = true
    action.status = '正在校验并执行'
    try {
      guard()
      const key = JSON.stringify([action.tool, action.args], sortedKeys)
      if (seen.has(key) || seen.size >= 8) {
        action.error = seen.has(key) ? '已停止重复操作' : '本次已执行 8 步，自动执行已停止'
        return
      }
      seen.add(key)
      const { prepareAction, commitAction, summaryOnly } = await import('./engineActions')
      const context = {
        tool, signal, guard,
        markRun: () => markSessionRun(s),
        update: Object.assign((patch) => Object.assign(action, patch), {
          turnId: item.turnId || first.turnId,
          recordChange: (change) => s.historyEnabled && payload.saveHistory && saveTurnChange(payload.conversation, {
            turnId: item.turnId || first.turnId, change, local: false,
          }),
        }),
      }
      const plan = await prepareAction({ ...context, args: action.args })
      if (plan) await commitAction(plan, context)
      guard()
      action.running = false
      const state = action.result?.state || action.result?.status
      if (plan && (
        action.result?.valid === false || action.result?.compileSuccess === false ||
        action.result?.issues?.some?.(issue => issue.severity === 'ERROR') ||
        action.result?.success === false ||
        ['CONFLICT', 'REJECTED', 'FAILED'].includes(state) ||
        (tool.mode === 'review' && state !== 'APPROVED')
      )) return
      // 不重复发送原附件、凭据或外部工具调用。下一步仅接收已脱敏的本次回执。
      const receipt = JSON.stringify({ tool: action.tool, result: summaryOnly(action.result) })
      if (receipt.length > 64000) throw Error('回执过长，已停止自动执行')
      const question = '根据本次回执继续原任务。仅执行原问题明确要求的剩余步骤，完成后直接总结。'
      const { data } = await askAssistant(
        {
          conversation: payload.conversation, model: payload.model, reasoningEffort: payload.reasoningEffort,
          skill: payload.skill, saveHistory: payload.saveHistory, question, text: question, sftp: [], arguments: {},
        },
          [], signal, '', receipt, true, [], undefined, mode, undefined, randomId(),
      )
      guard()
      const next = data.finish === 'completed' && parseProposal(data.answer, proposalTools(s, payload.skill))
      item = reactive({
        local: true, text: question, model: first.model, modelId: payload.model,
        answer: next ? next.answer : data.answer, files: generatedFiles(data.answer, data.deliveries),
        names: [], labels: [], targets: [], steps: [], startedAt: Date.now(),
        turnId: randomId(),
        engineAction: next ? { tool: next.tool, args: next.args, turnId: randomId() } : null,
      })
      s.messages.push(item)
      if (!next) return
    } catch (e) {
      action.error = signal.aborted ? '已停止自动执行' : e.message || '自动执行未完成'
      return
    } finally {
      action.running = false
    }
  }
}
function sortedKeys(key, value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return value
  return Object.fromEntries(Object.keys(value).sort().map((k) => [k, value[k]]))
}
