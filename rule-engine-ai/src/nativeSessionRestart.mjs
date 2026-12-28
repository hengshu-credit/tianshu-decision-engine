import { createInterface } from 'node:readline'
import { createUserMessage } from '@deepseek-ai/dsh-llm'

// 仅由管理端启动的原生 Web 进程加载。重启清单走父子进程管道，不进入浏览器或工作区。
export const inject = ['agents', 'sessions', 'sessionController', 'typertGateway', 'goals', 'schedule', 'workspaceRegistry']

function unavailable(ctx, agent) {
  return agent.session.header.origin === 'subagent' || agent.session.header.delegationDepth > 0
    || ctx.workspaceRegistry.archivedSessionIds.includes(agent.id)
    || ctx.typertGateway.getPendingRemoteEvents().some(event => String(event.agentId) === agent.id)
}

function runningTurn(ctx, agent, signals) {
  if (agent.status !== 'running' || ctx.agents.get(agent.id) !== agent || unavailable(ctx, agent)) return
  const { openTurnStartSeq: start, lastTurn: turn } = ctx.agents.turnBoundaryOf(agent.session)
  const step = signals.get(agent)
  if (start == null || (step?.turn === turn && step.signal.aborted)) return
  const current = ctx.goals.get(agent)
  // 已完成的目标仍保留在会话投影中。后续的普通问题不授予旧目标新的执行轮次。
  const goal = current?.phase === 'complete' ? undefined : current
  if (goal && (goal.phase !== 'active' || goal.activation !== 'armed')) return
  return { sessionId: agent.id, start, turn, ...(goal && { goal: { id: goal.id, revision: goal.revision } }) }
}

// 只关联本轮实际收到的投递。创建者、编辑者和同会话中的其他定时任务不代表本轮任务。
function deliveryIds(events) {
  const ids = new Set()
  for (const { type, data } of events) {
    if (type !== 'user/message') continue
    if (data.source.kind === 'schedule') ids.add(data.id)
    if (data.source.kind === 'session-auto-resume') {
      for (const id of data.source.deliveryIds ?? []) ids.add(id)
    }
  }
  return [...ids]
}

function completedGoal(events) {
  return events.some(({ type, data }) => type === 'goal/change' && data.operation === 'complete')
}

// 每次创建独立会话的自动化可以同时有多次在途投递。目录只给出最新一条，
// 因此仅在缺失时翻查本账户历史。存入清单的仍然只有投递 ID，不复制提示词。
async function deliveryCheck(schedule, tasks) {
  const pending = new Map()
  for (const { sessionId, deliveryIds } of tasks) {
    for (const id of deliveryIds) pending.set(id, sessionId)
  }
  if (!pending.size) return () => true
  let catalog = await schedule.catalog()
  for (const { lastDelivery: receipt } of catalog) {
    if (receipt && pending.get(receipt.messageId) === receipt.targetSessionId) pending.delete(receipt.messageId)
  }
  const history = new Map()
  for (const task of catalog) {
    if (!pending.size) break
    if (task.target?.kind !== 'new') continue
    let before
    do {
      const page = await schedule.history({ id: task.id, before, limit: 100 })
      if (!Array.isArray(page.records)) throw Error('无法确认自动化投递历史')
      for (const { messageId, targetSessionId } of page.records) {
        if (pending.get(messageId) !== targetSessionId) continue
        history.set(messageId, task.id)
        pending.delete(messageId)
      }
      before = page.nextBefore
    } while (pending.size && before)
  }
  if (pending.size) throw Error('无法确认自动化投递归属')
  if (history.size) catalog = await schedule.catalog()
  return ({ sessionId, deliveryIds }) => deliveryIds.every(id => {
    const matched = catalog.filter(task => history.has(id) ? task.id === history.get(id) :
      task.lastDelivery?.targetSessionId === sessionId && task.lastDelivery.messageId === id)
    if (!matched.length) throw Error('自动化投递已变化')
    return matched.every(task => task.status === 'active' || task.status === 'ended')
  })
}

export async function snapshotTasks(ctx, signals = new WeakMap()) {
  const candidates = []
  for (const agent of ctx.agents.list()) {
    const task = runningTurn(ctx, agent, signals)
    if (task) candidates.push({ agent, task })
  }
  if (!candidates.length) return []
  // 等待落盘后再核对。期间若被用户停止、进入等待或开始了其他轮次，不携带原来的执行授权。
  const saved = await Promise.all(candidates.map(async ({ agent, task }) => {
    if (!await ctx.sessions.flush(agent.session)) throw Error('会话尚未保存')
    const events = await agent.session.readEvents(task.start)
    if (completedGoal(events)) return []
    return [{ agent, task: { ...task, deliveryIds: deliveryIds(events) } }]
  }))
  const active = saved.flat()
  const allowed = await deliveryCheck(ctx.schedule, active.map(({ task }) => task))
  return active.flatMap(({ agent, task }) => {
    const current = runningTurn(ctx, agent, signals)
    if (!current || current.start !== task.start || current.turn !== task.turn
        || current.goal?.id !== task.goal?.id || current.goal?.revision !== task.goal?.revision
        || !allowed(task)) return []
    return [task]
  })
}

function interrupted(events, task) {
  const first = events[0]
  if (first?.type !== 'turn/start' || first.data.turn !== task.turn) return false
  if (events.slice(1).some(event => event.type === 'turn/start')) return false
  const end = events.findLast(event => event.type === 'turn/end')
  if (!end) return true
  const reason = end.data.reason
  return end.data.turn === task.turn && (reason.kind === 'interrupted'
    || (reason.kind === 'aborted' && reason.reason.kind === 'disposed'))
}

async function restoreTask(ctx, task) {
  const { sessionId, start } = task
  if (ctx.workspaceRegistry.archivedSessionIds.includes(sessionId)) return false
  const resolved = await ctx.sessionController.resolveAgent(sessionId)
  if ('error' in resolved) throw resolved.error
  const { agent } = resolved
  const events = await agent.session.readEvents(start)
  if (!interrupted(events, task) || completedGoal(events)) return false
  // 快照完成到进程退出之间仍可能有投递进入本轮，需要和原清单一起核对。
  const ids = [...new Set([...task.deliveryIds, ...deliveryIds(events)])]
  if (ids.length) {
    const pending = { sessionId, deliveryIds: ids }
    const allowed = await deliveryCheck(ctx.schedule, [pending])
    if (!allowed(pending)) return false
  }
  if (ctx.agents.get(sessionId) !== agent || agent.status !== 'idle' || unavailable(ctx, agent)
      || ctx.agents.turnBoundaryOf(agent.session).lastTurn !== task.turn) return false
  const goal = ctx.goals.get(agent)
  if (task.goal || (goal && goal.phase !== 'complete')) {
    // goals.resume 本身也允许恢复已暂停的目标。只为同一版本、原来已激活的目标重新授权一次。
    if (!task.goal || goal?.phase !== 'active' || goal.activation !== 'disarmed'
        || goal.id !== task.goal.id || goal.revision !== task.goal.revision
        || goal.roundsStarted >= goal.maxGoalRounds) return false
    ctx.goals.resume(agent, task.goal)
  } else {
    // 沿用原生会话续接语义。保留原会话的上下文和权限，不重新投递自动化任务或重放命令。
    agent.followup(createUserMessage({
      source: { kind: 'session-auto-resume', ...(ids.length && { deliveryIds: ids }) },
      content: [{ type: 'text', text: 'Harness 重启前此任务正在运行。请从中断处继续，先核对已完成的工作和被中断的工具调用结果，避免重复执行。需要用户确认的操作仍须等待确认。' }],
    }))
  }
  if (!await ctx.sessions.flush(agent.session)) throw Error('无法确认恢复状态')
  return true
}

export async function restoreTasks(ctx, tasks) {
  let resumed = 0, failed = 0
  const seen = new Set()
  for (const task of tasks) {
    if (seen.has(task.sessionId)) continue
    seen.add(task.sessionId)
    try {
      if (await ctx.agents.withoutInitiator(() => restoreTask(ctx, task))) resumed++
    } catch {
      // 已经送入队列的任务不能因后续写入失败再次提交。
      failed++
    }
  }
  return { resumed, failed }
}

export function apply(ctx) {
  const signals = new WeakMap()
  ctx.on('agent/pre-step', ({ agent, turn, signal }, next) => {
    signals.set(agent, { turn, signal })
    return next()
  })
  const commands = createInterface({ input: process.stdin, terminal: false })
  let received = false
  commands.on('line', async line => {
    let request
    try { request = JSON.parse(line) } catch { return }
    if (!request?.id) return
    const reply = { id: request.id, ok: false }
    try {
      if (request.action === 'snapshot') {
        reply.tasks = await snapshotTasks(ctx, signals)
      } else if (request.action === 'restore' && !received && Array.isArray(request.tasks)) {
        received = true
        Object.assign(reply, await restoreTasks(ctx, request.tasks))
      } else return
      reply.ok = true
    } catch { /* 进程间只传回结果，不回传会话内容或内部错误。 */ }
    process.stdout.write('\nTIANSHU_RESTART ' + JSON.stringify(reply) + '\n')
  })
  ctx.effect(() => () => commands.close())
}
