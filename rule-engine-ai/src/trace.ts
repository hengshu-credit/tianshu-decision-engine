type JsonObject = Record<string, unknown>

export type HarnessTraceEntry = {
  id: string
  time: number
  offsetMs: number
  type: string
  label: string
  status: 'info' | 'running' | 'success' | 'error'
  turn?: number
  step?: number
  detail?: string
  usage?: {
    inputTokens?: number
    outputTokens?: number
    totalTokens?: number
    reasoningTokens?: number
  }
  scope?: 'root' | 'subagent'
}

function object(value: unknown): JsonObject | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : undefined
}

function string(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback
}

function number(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined
}

function redact(value: string): string {
  return value
    .replace(/bearer\s+\S+/gi, 'bearer [敏感内容已隐藏]')
    .replace(/(password|secret|api[_-]?key|token|密码|密钥|令牌)\s*[=:：]\s*\S+/gi, '$1=[敏感内容已隐藏]')
    .slice(0, 500)
}

function reason(data: JsonObject | undefined): string {
  const value = object(data?.reason)
  return string(value?.kind, '') || string(data?.status, '')
}

function statusFor(type: string, data: JsonObject | undefined): HarnessTraceEntry['status'] {
  if (type === 'turn/start' || type === 'step/start' || type === 'tool/call' || type === 'approval/asked') return 'running'
  if (type === 'turn/end' || type === 'step/end' || type === 'tool/result' || type === 'approval/decided') {
    const value = reason(data)
    return ['error', 'failed', 'aborted', 'blocked', 'rejected', 'cancelled'].includes(value) || data?.isError === true
      ? 'error' : 'success'
  }
  return 'info'
}

function labelFor(type: string, data: JsonObject | undefined): string {
  switch (type) {
    case 'turn/start': return '开始 Harness 轮次'
    case 'turn/end': return '结束 Harness 轮次'
    case 'step/start': return '开始模型步骤'
    case 'step/end': return '结束模型步骤'
    case 'user/message': return '接收用户输入'
    case 'developer/message': return '注入运行上下文'
    case 'system/message': return '准备系统指令'
    case 'assistant/message': return '生成助手回答'
    case 'assistant/attempt': return '模型输出尝试'
    case 'tool/call': return '调用工具 · ' + string(data?.name, '未命名工具')
    case 'tool/result': return '工具返回结果'
    case 'request/header': return '准备模型请求'
    case 'request/context': return '绑定模型路由'
    case 'llm/retry-started': return '准备模型重试'
    case 'llm/retry': return '模型重试'
    case 'web/deepseek-search-llm-request': return '联网检索请求'
    case 'approval/asked': return '等待操作授权'
    case 'approval/decided': return '处理操作授权'
    case 'sandbox/mode': return '应用沙箱权限'
    case 'permission/preset': return '应用授权模式'
    case 'plan/mode': return '更新计划模式'
    case 'compaction/start': return '开始压缩会话'
    case 'compaction/end': return '完成压缩会话'
    case 'command/run': return '执行 Harness 命令'
    case 'command/done': return '完成 Harness 命令'
    case 'subagent/descriptor': return '发现子任务'
    case 'subagent/catalog': return '读取子任务目录'
    default: return type || 'Harness 事件'
  }
}

function detailFor(type: string, data: JsonObject | undefined): string | undefined {
  if (!data) return undefined
  if (type === 'turn/end') return reason(data) || undefined
  if (type === 'tool/call') {
    const args = string(data.arguments)
    if (!args) return undefined
    try {
      const parsed = JSON.parse(args)
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const keys = Object.keys(parsed).slice(0, 20)
        return keys.length ? '参数字段 · ' + keys.join('、') : '无参数字段'
      }
    } catch {
      return '参数已隐藏'
    }
    return '参数已隐藏'
  }
  if (type === 'tool/result') {
    const error = object(data.error)
    if (data.isError === true || error) return redact(string(error?.reason || error?.code, '工具返回错误'))
    return undefined
  }
  if (type === 'request/header') {
    const header = object(data.header)
    const config = object(header?.config)
    const model = string(config?.model)
    return model ? '模型 · ' + model : undefined
  }
  if (type === 'web/deepseek-search-llm-request') return '仅记录联网检索元数据，正文不会进入轨迹'
  if (type === 'approval/decided') return string(data.decision || data.status) || undefined
  if (type === 'sandbox/mode' || type === 'permission/preset' || type === 'plan/mode')
    return redact(string(data.mode || data.preset || data.status)) || undefined
  return undefined
}

function usageFor(data: JsonObject | undefined): HarnessTraceEntry['usage'] | undefined {
  const usage = object(data?.usage)
  if (!usage) return undefined
  const result: NonNullable<HarnessTraceEntry['usage']> = {}
  for (const [source, target] of [
    ['inputTokens', 'inputTokens'],
    ['outputTokens', 'outputTokens'],
    ['totalTokens', 'totalTokens'],
    ['reasoningTokens', 'reasoningTokens'],
  ] as const) {
    const value = number(usage[source])
    if (value !== undefined) result[target] = value
  }
  return Object.keys(result).length ? result : undefined
}

function eventEntry(value: unknown, index: number, firstTime: number, scope: HarnessTraceEntry['scope']): HarnessTraceEntry | null {
  const event = object(value)
  const type = string(event?.type)
  if (!type) return null
  const data = object(event?.data)
  const time = number(event?.time) ?? firstTime + index
  const seq = number(event?.seq) ?? index + 1
  const turn = number(data?.turn)
  const step = number(data?.step)
  return {
    id: scope + '-' + seq + '-' + index,
    time,
    offsetMs: Math.max(0, time - firstTime),
    type,
    label: (scope === 'subagent' ? '子任务 · ' : '') + labelFor(type, data),
    status: statusFor(type, data),
    ...(turn === undefined ? {} : { turn }),
    ...(step === undefined ? {} : { step }),
    ...(detailFor(type, data) ? { detail: detailFor(type, data) } : {}),
    ...(usageFor(data) ? { usage: usageFor(data) } : {}),
    ...(scope === 'subagent' ? { scope } : {}),
  }
}

/** 将单个 Harness 事件压缩为可实时发送的安全摘要。 */
export function summarizeHarnessEvent(
  value: unknown,
  index = 0,
  firstTime?: number,
  scope: 'root' | 'subagent' = 'root',
): HarnessTraceEntry | null {
  const event = object(value)
  const eventTime = number(event?.time)
  return eventEntry(value, index, firstTime ?? eventTime ?? Date.now(), scope)
}

/**
 * 将 DeepSeek Harness 的事件压缩为可展示的执行轨迹。
 * 只保留事件类型、轮次、步骤、工具名和参数字段名，避免把提示词、参数值、凭据或模型思考正文发给浏览器。
 */
export function summarizeHarnessTrace(events: readonly unknown[], notifications: readonly unknown[] = [], sessionId = ''): HarnessTraceEntry[] {
  const root = events.map((value, index) => ({ value, index, scope: 'root' as const }))
  const descendants = notifications.flatMap((notification, notificationIndex) => {
    const packet = object(notification)
    if (string(packet?.method) !== 'session.event') return []
    const params = object(packet?.params)
    if (!params || (sessionId && string(params.sessionId) === sessionId)) return []
    return [{ value: params.event, index: root.length + notificationIndex, scope: 'subagent' as const }]
  })
  const all = [...root, ...descendants]
  if (!all.length) return []
  const firstTime = all.reduce((min, item, index) => {
    const value = number(object(item.value)?.time)
    return value === undefined ? min : Math.min(min, value)
  }, number(object(all[0].value)?.time) ?? Date.now())
  return all.map((item, index) => eventEntry(item.value, index, firstTime, item.scope)).filter(Boolean).slice(-400) as HarnessTraceEntry[]
}
