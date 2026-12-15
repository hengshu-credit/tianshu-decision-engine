// 只预览配置允许的等待区间，不能据此推断请求实际重试过。
// 对应 ExternalApiInvokeService.retryDelayMs 和 ExternalApiWorkflow 的轮询循环。
const retryKeys = ['retryCount', 'retryIntervalMs', 'retryBackoffMultiplier', 'retryMaxIntervalMs']
const pollKeys = ['maxAttempts', 'intervalMs', 'backoffMultiplier', 'maxIntervalMs']
const labels = ['次数', '初始间隔', '倍数', '上限']

export function backoffPlan(config, scope = 'retry', api = {}) {
  const poll = scope === 'poll'
  const keys = poll ? pollKeys : retryKeys
  const defaults = poll ? [20, 1000, 1, 60000] : [0, 0, 2, 1000]
  const linked = scope === 'step' && config.apiConfigId != null
  const inherit = !linked && (scope === 'step' || scope === 'branch')
  const origin = { inherited: [], fallback: [] }
  const values = keys.map((key, index) => {
    if (config[key] != null && config[key] !== '') return Number(config[key])
    if (inherit && (!Object.hasOwn(config, key) || scope === 'branch' && key === 'retryIntervalMs') && api[key] != null) {
      origin.inherited.push(labels[index])
      return Number(api[key])
    }
    if (linked && !Object.hasOwn(config, key)) return undefined
    origin.fallback.push(labels[index])
    return defaults[index]
  })
  const [count, interval, multiplier, limit] = values
  const plan = { poll, count, interval, multiplier, limit, waits: [], origin, reason: '' }
  if (count === 0 && !poll) plan.reason = '重试次数为 0，不执行重试'
  else if (linked && values.includes(undefined)) plan.reason = '缺失参数沿用关联 API，当前快照无法确定完整间隔'
  else if (!values.every(Number.isFinite) || !Number.isInteger(count) || count < 0 ||
      interval < (poll ? 1 : 0) || limit < (poll ? 1 : 0) || multiplier < 1) plan.reason = '退避参数无效，无法计算间隔'
  else if (poll && count === 1) plan.reason = '只查询一次，无需等待下一次轮询'
  else if ((scope === 'retry' && config.requestMode === 'ASYNC') || (scope === 'branch' && api.requestMode === 'ASYNC')) {
    plan.reason = '异步接口不整体重试，请查看各 HTTP 步骤'
  } else if (!poll) {
    const method = String(config.requestMethod || (inherit ? api.requestMethod : '') || (linked ? '' : 'POST')).toUpperCase()
    const allowed = config.retryNonIdempotent ?? (inherit ? api.retryNonIdempotent : undefined)
    if (linked && (!method || !['GET','HEAD','OPTIONS'].includes(method) && allowed == null)) {
      plan.reason = '需核对关联 API 的请求方法和重试权限'
    } else if (!['GET','HEAD','OPTIONS'].includes(method) && Number(allowed) !== 1) {
      plan.reason = method + ' 未允许非幂等重试'
    }
  }
  if (plan.reason) return plan
  const total = poll ? (count === 0 ? Infinity : count - 1) : Math.min(10, count)
  plan.more = total > 6
  for (let i = 0; i < Math.min(total, 6); i++) {
    const raw = interval * Math.pow(multiplier, i)
    const min = Math.min(limit, poll ? Math.trunc(raw) : Math.round(raw))
    const max = poll ? min : Math.min(limit, min + Math.min(100, Math.floor(min / 5)))
    plan.waits.push({ min, max })
  }
  return plan
}

// 在快照行上附加展示信息，不把推导的间隔计入版本差异。
export function attachBackoff(rows, api, steps, branches) {
  const plans = new Map()
  for (const row of rows) {
    const path = row.path
    const poll = path.length === 4 && path[0] === 'steps' && path[2] === 'poll'
    const step = path.length === 3 && path[0] === 'steps'
    const branch = path.length === 3 && path[0] === 'retryBranches'
    if (!poll && !step && !branch && path.length !== 1) continue
    if (poll && row.field === 'until') {
      const config = steps.get(path[1])?.poll
      if (config && !pollKeys.some(key => Object.hasOwn(config, key))) row.defaultPoll = backoffPlan(config, 'poll')
    }
    if (!(poll ? pollKeys : retryKeys).includes(row.field) && !(step && row.field === 'sortOrder')) continue
    const scope = poll ? 'poll' : step ? 'step' : branch ? 'branch' : 'retry'
    const id = JSON.stringify(path.slice(0,-1))
    if (!plans.has(id)) {
      const parent = step || poll ? steps.get(path[1]) : branch ? branches.get(path[1]) : api
      if (!parent || parent.type === 'CALLBACK') continue
      plans.set(id, backoffPlan(poll ? parent.poll : parent, scope, api))
    }
    if (row.field === 'sortOrder') row.stepRetry = plans.get(id)
    else row.backoff = { id, plan: plans.get(id) }
  }
}
