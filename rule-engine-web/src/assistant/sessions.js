import { aiHistory, archiveAiHistory, deleteAiHistory, stopChat } from '@/api/assistant'
import { historyFiles, messageInputFiles } from './conversationFiles'
import {
  releaseDocuments,
  officeCleanupMinutes,
  officeMaxMiB,
  OFFICE_DEFAULT_CLEANUP_MINUTES,
  OFFICE_DEFAULT_MAX_MIB,
} from './office'
import { effortFor, effortLabel } from './modelOptions.mjs'

const SESSION_META_PREFIX = 'tianshu:ai:session-meta:'

export function sessionMetadata(key) {
  try {
    const saved = JSON.parse(localStorage.getItem(SESSION_META_PREFIX + key) || '{}')
    return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {}
  } catch {
    return {}
  }
}

function persistSessionMetadata(s) {
  try {
    localStorage.setItem(SESSION_META_PREFIX + s.key, JSON.stringify(s.sessionMeta || {}))
  } catch {
    /* 当前页面仍可使用 */
  }
}

export function updateSessionMetadata(s, id, patch) {
  if (!s?.sessionMeta || !id) return
  const current = s.sessionMeta[id] || {}
  const next = { ...current, ...patch }
  if (!next.title && !next.pinned) delete s.sessionMeta[id]
  else s.sessionMeta[id] = next
  persistSessionMetadata(s)
}

export function removeSessionMetadata(s, id) {
  if (!s?.sessionMeta || !id) return
  delete s.sessionMeta[id]
  persistSessionMetadata(s)
}

export function preferences(key) {
  const defaults = {
    summary: true,
    steps: true,
    expanded: false,
    history: true,
    enter: true,
    model: '',
    effort: '',
    skills: true,
    disabledTools: [],
    disabledSkills: [],
    disabledModels: [],
    builtinMcp: true,
    matchSkills: true,
    panelWidth: 460,
    rightSidebarWidth: 360,
    officeMaxMiB: OFFICE_DEFAULT_MAX_MIB,
    officeCleanupMinutes: OFFICE_DEFAULT_CLEANUP_MINUTES,
  }
  try {
    const saved = JSON.parse(localStorage.getItem('tianshu:ai:preferences:' + key) || '{}')
    for (const k of Object.keys(defaults)) {
      if (typeof saved[k] === typeof defaults[k] && (!Array.isArray(defaults[k]) || Array.isArray(saved[k])))
        defaults[k] = saved[k]
    }
  } catch {
    /* 当前页面仍可使用 */
  }
  defaults.officeMaxMiB = officeMaxMiB(defaults)
  defaults.officeCleanupMinutes = officeCleanupMinutes(defaults)
  return defaults
}

export function savePreferences(s) {
  try {
    localStorage.setItem('tianshu:ai:preferences:' + s.key, JSON.stringify(s.settings))
  } catch {
    /* 禁用本地存储时仅本次生效 */
  }
}

function cloneHistoryMessage(message) {
  return {
    ...message,
    files: (message.files || []).map((file) => ({
      ...file,
      sftp: file.sftp ? { ...file.sftp } : file.sftp,
    })),
    inputFiles: (message.inputFiles || []).map((file) => ({
      ...file,
      sftp: file.sftp ? { ...file.sftp } : file.sftp,
    })),
  }
}

function applyVersionState(entry, state) {
  if (!entry || !state || !Array.isArray(state.roots)) return
  const byId = new Map(entry.messages.filter((message) => message.turnId).map((message) => [message.turnId, message]))
  const versioned = new Map()
  function hydrate(spec, path = new Set()) {
    if (!spec?.turnId) return null
    const source = byId.get(spec.turnId)
    if (!source) return null
    if (path.has(spec.turnId)) return cloneHistoryMessage(source)
    if (versioned.has(spec.turnId)) return versioned.get(spec.turnId)
    const message = cloneHistoryMessage(source)
    versioned.set(spec.turnId, message)
    if (Array.isArray(spec.versions)) {
      const nextPath = new Set(path)
      nextPath.add(spec.turnId)
      message._versions = spec.versions.map((record) => {
        if (!record) return null
        const current = hydrate(record.message, nextPath)
        if (!current) return null
        return {
          message: current,
          tail: Array.isArray(record.tail) ? record.tail.map((item) => hydrate(item, nextPath)).filter(Boolean) : [],
        }
      })
      message._versionIndex = Number.isInteger(spec.versionIndex) ? spec.versionIndex : 0
    }
    return message
  }
  let rootsResolved = true
  for (const root of state.roots) {
    const current = hydrate(root.current)
    if (current) current._versionRootId = root.rootId || current.turnId
    else rootsResolved = false
  }
  if (!rootsResolved || !Array.isArray(state.visible)) return
  const visible = state.visible.map((id) => versioned.get(id) || byId.get(id)).filter(Boolean)
  if (visible.length) entry.messages = visible
}

export async function loadHistory(s, current) {
  try {
    const { data } = await aiHistory()
    if (!current()) return
    const loaded = new Map()
    const versionStates = new Map()
    for (const e of data) {
      if (
        s.conversation === e.conversation ||
        s.archives.some((a) => a.conversation === e.conversation && !a.remote)
      )
        continue
      if (!loaded.has(e.conversation))
        loaded.set(e.conversation, {
          conversation: e.conversation,
          messages: [],
          model: e.modelId,
          effort: e.effort,
          remote: true,
          persisted: true,
          archived: Boolean(e.archived),
        })
      const entry = loaded.get(e.conversation)
      if (e.versions && !versionStates.has(e.conversation)) versionStates.set(e.conversation, e.versions)
      entry.model = e.modelId
      entry.effort = e.effort
      entry.updated = e.time
      const files = historyFiles(e)
      entry.messages.push({
        text: e.text,
        turnId: e.turnId,
        changes: e.changes || [],
        modelId: e.modelId,
        answer: e.answer,
        files,
        inputFiles: messageInputFiles(files),
        model: e.model + (e.effort ? ' · 思考强度 ' + effortLabel(e.effort) : ''),
        names: [],
        labels: [],
        targets: [],
        steps: [],
        historical: true,
        status: '历史回答 · ' + (e.elapsedMs / 1000).toFixed(1) + ' 秒',
      })
    }
    for (const [conversation, state] of versionStates) applyVersionState(loaded.get(conversation), state)
    s.archives = [...s.archives.filter((a) => !a.remote), ...loaded.values()]
    s.historyError = false
  } catch {
    if (current()) s.historyError = true
  }
}

export function markSessionRun(s) {
  // 同毫秒运行或浏览器时钟稍慢时，本轮仍排在所有已有记录之前。
  s.updated = s.archives.reduce((time, item) => Math.max(time, Number(item.updated) + 1), Date.now())
}

export function sessionById(s, id) {
  return s.conversation === id ? s : s.archives.find((a) => a.conversation === id)
}

function hasSessionContent(item) {
  return Boolean(
    item.messages.length || item.text?.trim() || item.files?.length || item.documents?.length || item.refs?.length,
  )
}

export function listSessions(s, query = '', archived = false) {
  const words = query.toLowerCase().trim().split(/\s+/)
  const metadata = (item) => s.sessionMeta?.[item.conversation] || {}
  const sessions = [s, ...s.archives].sort(
    (a, b) => Number(Boolean(metadata(b).pinned)) - Number(Boolean(metadata(a).pinned)) ||
      b.updated - a.updated || a.conversation.localeCompare(b.conversation),
  )
  return sessions.flatMap((item) => {
    if (archived !== null && Boolean(item.archived) !== archived) return []
    if (!hasSessionContent(item)) return []
    const derivedTitle = (
      item.messages.find((m) => !m.text.startsWith('/'))?.text ||
      item.messages[0]?.text ||
      item.text?.trim() ||
      item.files?.[0]?.name ||
      item.documents?.[0]?.title ||
      item.refs?.[0]?.label ||
      '未发送草稿'
    )
      .replace(/\s+/g, ' ')
      .slice(0, 60)
    const meta = metadata(item)
    const title = String(meta.title || derivedTitle).trim().slice(0, 60) || derivedTitle
    const rows = [title, item.text || '', ...item.messages.flatMap((m) => [m.text, m.answer || ''])]
    if (!words.every((w) => rows.some((row) => row.toLowerCase().includes(w)))) return []
    const match = rows.find((r) => r.toLowerCase().includes(words[0])) || title
    const start = Math.max(0, match.toLowerCase().indexOf(words[0]) - 16)
    return [{
      id: item.conversation, title, updated: item.updated, excerpt: match.slice(start, start + 90),
      archived: Boolean(item.archived), persisted: Boolean(item.persisted), pinned: Boolean(meta.pinned), messages: item.messages,
    }]
  })
}

export function archive(s) {
  if (s.messages.length) stopChat(s.conversation).catch(() => {})
  if (!hasSessionContent(s)) return
  releaseDocuments(s)
  s.archives.unshift({
    conversation: s.conversation,
    messages: s.messages,
    model: s.model,
    effort: s.effort,
    text: s.text,
    files: s.files,
    receipt: s.receipt,
    refs: s.refs,
    page: s.page,
    referencedPage: s.referencedPage,
    permissionMode: s.permissionMode,
    networkAccess: s.networkAccess,
    planning: s.planning,
    sourcePath: s.source?.fullPath,
    documents: [],
    archived: s.archived,
    persisted: s.persisted,
    updated: s.updated,
  })
}

export function restore(s, id, fresh) {
  if (s.controller || s.officePending || s.conversation === id) return
  const index = s.archives.findIndex((a) => a.conversation === id)
  if (id && index < 0) return
  const target = index < 0 ? null : s.archives.splice(index, 1)[0]
  archive(s)
  Object.assign(s, fresh())
  if (!target) return
  if (target.documents?.length) releaseDocuments(target)
  const model = s.models.find((m) => m.key === target.model)
  s.conversation = target.conversation
  s.messages = target.messages
  s.updated = target.updated
  s.text = target.text || ''
  s.files = target.files || []
  s.receipt = target.receipt || null
  s.documents = []
  if (target.permissionMode) s.permissionMode = target.permissionMode
  s.networkAccess = Boolean(target.networkAccess)
  s.planning = Boolean(target.planning)
  s.archived = Boolean(target.archived)
  s.persisted = Boolean(target.persisted)
  if (model) {
    s.model = model.key
    s.effort = effortFor(model, target.effort)
  } else if (target.remote) {
    s.model = ''
    s.effort = ''
  }
  if (target.sourcePath && s.source?.fullPath === target.sourcePath) {
    s.refs = target.refs || []
    s.page = Boolean(target.page)
  }
  if (target.referencedPage) {
    s.referencedPage = target.referencedPage
    s.page = true
  }
}

export async function setArchived(s, id, archived, fresh) {
  const target = sessionById(s, id)
  if (!target || s.controller || s.officePending || s.historyPending) return
  s.historyPending = true
  try {
    if (target.persisted) await archiveAiHistory(id, archived)
    if (sessionById(s, id) !== target) return
    target.archived = archived
    if (archived && target === s) restore(s, null, fresh)
  } finally {
    s.historyPending = false
  }
}

export async function removeSession(s, id, fresh) {
  if (s.controller || s.officePending) return
  if (s.historyEnabled) await deleteAiHistory(id)
  if (id === s.conversation) {
    releaseDocuments(s)
    Object.assign(s, fresh())
    removeSessionMetadata(s, id)
  } else {
    const i = s.archives.findIndex((a) => a.conversation === id)
    if (i < 0) return
    const [item] = s.archives.splice(i, 1)
    if (item.documents) releaseDocuments(item)
    removeSessionMetadata(s, id)
  }
}
