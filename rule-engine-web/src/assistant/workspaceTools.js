export const workspaceLabels = { browser: '服务器浏览器', terminal: '隔离终端' }

export function canExecute(s, kind) {
  if (s.planning || s.archived || !['workspace-write', 'danger-full-access'].includes(s.permissionMode)) return false
  if (kind === 'auto') return Boolean(s.workspace?.browserOrigins?.length || s.workspace?.terminal)
  return kind === 'terminal' ? s.workspace?.terminal === true : kind === 'browser' && Boolean(s.workspace?.browserOrigins?.length)
}

export function automaticWorkspaceTool(s) {
  return s.workspace?.auto !== false && s.permissionMode === 'danger-full-access' && !s.planning &&
    canExecute(s, 'auto') ? 'auto' : ''
}

export function workspaceTask(s, kind, args) {
  if (!canExecute(s, kind)) throw Error('未开通该工具或当前模式不允许执行')
  if (kind === 'terminal') {
    if (typeof args?.command !== 'string' || !args.command.trim() || args.command.length > 32000)
      throw Error('命令为空或超过 32000 字符')
    return { kind, command: args.command }
  }
  const { url, steps = [] } = args
  const target = new URL(url)
  if (target.username || target.password || !s.workspace.browserOrigins.some((v) => new URL(v).origin === target.origin))
    throw Error('站点不在授权范围内')
  if (!Array.isArray(steps) || steps.length > 12 || steps.some((step) =>
    !['click', 'fill', 'enter', 'wait', 'scroll'].includes(step?.action) ||
    typeof step.selector !== 'string' || !step.selector.trim() ||
    (step.action === 'fill' ? typeof step.value !== 'string' : step.value != null)))
    throw Error('浏览器步骤无效')
  return { kind, url, steps: steps.map(({ action, selector, value }) => ({ action, selector, value })) }
}

// 只解析本轮明确选用的一项工具。普通 Markdown、流式片段和历史记录不会触发执行。
export function workspaceProposal(s, kind, answer) {
  const matches = [...answer.matchAll(/^```tianshu-(browser|terminal)[ \t]*\r?\n([\s\S]+?)\r?\n```[ \t]*\r?$/gm)]
  if (matches.length !== 1 || (kind !== 'auto' && matches[0][1] !== kind)) return null
  try {
    const actual = matches[0][1]
    const task = workspaceTask(s, actual, JSON.parse(matches[0][2]))
    return { task, answer: answer.replace(matches[0][0], '').trim() || workspaceLabels[actual] + '操作提案' }
  } catch {
    return null
  }
}
