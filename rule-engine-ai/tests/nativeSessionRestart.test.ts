import test from 'node:test'
import assert from 'node:assert/strict'
import { snapshotTasks, restoreTasks } from '../src/nativeSessionRestart.mjs'

const start = (turn: number) => ({ type: 'turn/start', data: { turn } })
const end = (reason: object, turn = 2) => ({ type: 'turn/end', data: { turn, reason } })
const message = (id: string, source: object) => ({ type: 'user/message', data: { id, source } })
type LogEvent = ReturnType<typeof start | typeof end | typeof message> | { type: 'goal/change', data: { operation: string } }
const paused = { kind: 'aborted', reason: { kind: 'user' } }
const interrupted = { kind: 'interrupted' }
const skipped = { resumed: 0, failed: 0 }
const resumed = { resumed: 1, failed: 0 }

// 新进程独立创建 Agent，只从原会话的事件日志恢复，进程内的目标授权会失效。
function agent(id: string) {
  const header: { origin?: 'subagent', delegationDepth: number } = { delegationDepth: 0 }
  const events: LogEvent[] = [start(1), end({ kind: 'completed' }, 1), start(2)]
  const followups: { source: object }[] = []
  return {
    id, status: 'running', events, followups,
    session: {
      id, header,
      readEvents: async (from: number) => events.slice(from),
    },
    followup(input: { source: object }) {
      followups.push(input)
      this.status = 'running'
    },
  }
}

type Agent = ReturnType<typeof agent>
function restored(original: Agent, reason: object = interrupted) {
  const next = agent(original.id)
  next.events.splice(0, next.events.length, ...structuredClone(original.events), end(reason))
  next.status = 'idle'
  return next
}

function host(...agents: Agent[]) {
  const get = (id: string) => agents.find(agent => agent.id === id)
  const pending: { agentId: string, event: string }[] = []
  const catalog: { status: string, lastDelivery: { targetSessionId: string, messageId: string } }[] = []
  const goals = new Map<Agent, object>()
  const rearmed: object[] = []
  return {
    pending, catalog, rearmed, goals: {
      get: (agent: Agent) => goals.get(agent),
      set: (agent: Agent, goal: object) => goals.set(agent, goal),
      resume: (agent: Agent, ref: object) => rearmed.push({ id: agent.id, ref }),
    },
    agents: {
      get, list: () => agents, withoutInitiator: (run: () => unknown) => run(),
      turnBoundaryOf: ({ id }: { id: string }) => {
        const events = get(id)!.events
        const seq = events.findLastIndex(e => e.type === 'turn/start')
        const closed = events.slice(seq).some(e => e.type === 'turn/end')
        const data = events[seq].data
        assert.ok('turn' in data)
        return { lastTurn: data.turn, openTurnStartSeq: closed ? null : seq }
      },
    },
    workspaceRegistry: { archivedSessionIds: [] as string[] },
    typertGateway: { getPendingRemoteEvents: () => pending },
    schedule: { catalog: async () => catalog },
    sessions: { flush: async () => true },
    sessionController: { resolveAgent: async (id: string) => ({ agent: get(id) }) },
  }
}

test('只续接重启时工作的主会话，重复清单和在其他窗口已继续的会话不会重复投递', async () => {
  const work = agent('work'), busy = agent('busy'), idle = agent('idle'), child = agent('child')
  const approval = agent('approval'), question = agent('question'), archived = agent('archived')
  idle.status = 'idle'
  child.session.header.origin = 'subagent'
  const old = host(work, busy, idle, child, approval, question, archived)
  old.workspaceRegistry.archivedSessionIds.push(archived.id)
  old.pending.push({ agentId: approval.id, event: 'approval/request' }, { agentId: question.id, event: 'user-questions/request' })
  const tasks = await snapshotTasks(old)
  assert.equal(tasks.length, 2)
  const next = restored(work, { kind: 'aborted', reason: { kind: 'disposed' } })
  const running = restored(busy)
  running.status = 'running'
  const current = host(next, running)
  assert.deepEqual(await restoreTasks(current, [...tasks, ...tasks]), resumed)
  assert.deepEqual(await restoreTasks(current, tasks), skipped)
  assert.deepEqual(next.followups.map(m => m.source), [{ kind: 'session-auto-resume' }])
  assert.equal(running.followups.length, 0)
})

test('保存清单期间的用户停止立即生效，旧轮次的取消不影响新任务，未落盘时拒绝重启', async () => {
  const work = agent('work')
  const old = host(work)
  const abort = new AbortController()
  old.sessions.flush = async () => { abort.abort({ kind: 'user' }); return true }
  const signals = new WeakMap([[work, { turn: 2, signal: abort.signal }]])
  assert.deepEqual(await snapshotTasks(old, signals), [])
  signals.set(work, { turn: 1, signal: abort.signal })
  assert.equal((await snapshotTasks(old, signals)).length, 1)
  old.sessions.flush = async () => false
  await assert.rejects(snapshotTasks(old), /尚未保存/)
})

test('快照之后用户取消、正常完成、出错、阻塞、切换回合或归档都不得唤醒', async () => {
  const work = agent('work')
  const tasks = await snapshotTasks(host(work))
  for (const reason of [paused, { kind: 'completed' }, { kind: 'error' }, { kind: 'blocked' }]) {
    const next = restored(work, reason)
    assert.deepEqual(await restoreTasks(host(next), tasks), skipped)
    assert.equal(next.followups.length, 0)
  }
  const advanced = restored(work)
  advanced.events.push(start(3), end(interrupted, 3))
  assert.deepEqual(await restoreTasks(host(advanced), tasks), skipped)
  const current = host(restored(work))
  current.workspaceRegistry.archivedSessionIds.push(work.id)
  assert.deepEqual(await restoreTasks(current, tasks), skipped)
  const late = restored(work)
  late.events.splice(-1, 0, message('late', { kind: 'schedule' }))
  const changed = host(late)
  changed.catalog.push({ status: 'paused', lastDelivery: { targetSessionId: work.id, messageId: 'late' } })
  assert.deepEqual(await restoreTasks(changed, tasks), skipped)
  assert.equal(late.followups.length, 0)
})

test('仅匹配本轮真实自动化投递，重启前后任一时刻暂停都不唤醒，连续重启保留投递关联', async () => {
  const work = agent('automation')
  work.events.push(message('delivery', { kind: 'schedule' }))
  const receipt = { targetSessionId: work.id, messageId: 'delivery' }
  const old = host(work)
  old.catalog.push({ status: 'paused', lastDelivery: receipt })
  assert.deepEqual(await snapshotTasks(old), [])
  old.catalog[0].status = 'active'
  old.catalog.push({ status: 'paused', lastDelivery: { ...receipt, messageId: 'another' } })
  const tasks = await snapshotTasks(old)
  const next = restored(work)
  const current = host(next)
  current.catalog.push({ status: 'paused', lastDelivery: receipt })
  assert.deepEqual(await restoreTasks(current, tasks), skipped)
  assert.equal(next.followups.length, 0)
  current.catalog[0].status = 'active'
  assert.deepEqual(await restoreTasks(current, tasks), resumed)
  next.events.push(start(3), message('continued', next.followups[0].source))
  assert.equal((await snapshotTasks(current)).length, 1)
  current.catalog[0].status = 'paused'
  assert.deepEqual(await snapshotTasks(current), [])
})

test('每次新建会话的同一自动化可有两次在途投递，按历史分页核对，恢复时重新检查暂停状态', async () => {
  const older = agent('older'), newer = agent('newer')
  older.events.push(message('m1', { kind: 'schedule' }))
  newer.events.push(message('m2', { kind: 'schedule' }))
  const task = { id: 'daily', target: { kind: 'new' }, status: 'active',
    lastDelivery: { targetSessionId: 'newer', messageId: 'm2' } }
  const schedule = {
    catalog: async () => [task],
    history: async ({ id, before }: { id: string, before?: string }) => {
      assert.equal(id, 'daily')
      if (!before) return { records: [task.lastDelivery], nextBefore: 'm2' }
      assert.equal(before, 'm2')
      return { records: [{ targetSessionId: 'older', messageId: 'm1' }] }
    },
  }
  const tasks = await snapshotTasks({ ...host(older, newer), schedule })
  assert.deepEqual(tasks.map(t => t.sessionId), ['older', 'newer'])
  const left = restored(older), right = restored(newer)
  const current = { ...host(left, right), schedule }
  task.status = 'paused'
  assert.deepEqual(await restoreTasks(current, tasks), skipped)
  assert.equal(left.followups.length + right.followups.length, 0)
  task.status = 'active'
  assert.deepEqual(await restoreTasks(current, tasks), { resumed: 2, failed: 0 })
  assert.deepEqual(left.followups[0].source, { kind: 'session-auto-resume', deliveryIds: ['m1'] })
  assert.deepEqual(right.followups[0].source, { kind: 'session-auto-resume', deliveryIds: ['m2'] })
})

test('无法核实投递的归属时保留原进程，恢复期间丢失凭据按失败计数', async () => {
  const work = agent('automation')
  work.events.push(message('m', { kind: 'schedule' }))
  const old = host(work)
  await assert.rejects(snapshotTasks(old), /投递/)
  old.catalog.push({ status: 'active', lastDelivery: { targetSessionId: work.id, messageId: 'm' } })
  const next = restored(work)
  assert.deepEqual(await restoreTasks(host(next), await snapshotTasks(old)), { resumed: 0, failed: 1 })
  assert.equal(next.followups.length, 0)
})

test('已完成的旧目标不能阻断后续普通问答，也不能重新授权该目标', async () => {
  const work = agent('chat')
  work.events.push(message('ask', { kind: 'user' }))
  const old = host(work)
  const completed = { id: 'history', revision: 3, phase: 'complete', activation: 'disarmed' }
  old.goals.set(work, completed)
  const tasks = await snapshotTasks(old)
  assert.equal(tasks.length, 1)
  const next = restored(work)
  const current = host(next)
  current.goals.set(next, completed)
  assert.deepEqual(await restoreTasks(current, tasks), resumed)
  assert.deepEqual(current.rearmed, [])
  assert.deepEqual(next.followups[0].source, { kind: 'session-auto-resume' })
  work.events.push({ type: 'goal/change', data: { operation: 'complete' } })
  assert.deepEqual(await snapshotTasks(old), [])
})

test('仅重新授权原本已激活的同一目标版本，不唤醒暂停、未授权、阻塞或耗尽轮数的目标', async () => {
  const work = agent('goal')
  const old = host(work)
  const goal = { id: 'g', revision: 4, phase: 'active', activation: 'armed', roundsStarted: 2, maxGoalRounds: 3 }
  for (const state of [{ phase: 'paused' }, { phase: 'blocked' }, { activation: 'disarmed' }]) {
    old.goals.set(work, { ...goal, ...state })
    assert.deepEqual(await snapshotTasks(old), [])
  }
  old.goals.set(work, goal)
  const tasks = await snapshotTasks(old)
  const next = restored(work)
  const current = host(next)
  const inactive = { ...goal, activation: 'disarmed' }
  for (const state of [{ phase: 'paused' }, { phase: 'blocked' }, { revision: 5 }, { id: 'other' }, { roundsStarted: 3 }]) {
    current.goals.set(next, { ...inactive, ...state })
    assert.deepEqual(await restoreTasks(current, tasks), skipped)
  }
  current.goals.set(next, inactive)
  assert.deepEqual(await restoreTasks(current, [...tasks, ...tasks]), resumed)
  assert.deepEqual(current.rearmed, [{ id: work.id, ref: { id: goal.id, revision: goal.revision } }])
  assert.equal(next.followups.length, 0)
})

test('已投递后刷盘失败只报告失败，不在本次恢复中重试', async () => {
  const work = agent('flush')
  const tasks = await snapshotTasks(host(work))
  const next = restored(work)
  const current = host(next)
  current.sessions.flush = async () => false
  assert.deepEqual(await restoreTasks(current, [...tasks, ...tasks]), { resumed: 0, failed: 1 })
  assert.equal(next.followups.length, 1)
})
