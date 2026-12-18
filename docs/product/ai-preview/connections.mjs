import {endpoint,checkedFetch,asJSON} from '../../../rule-engine-web/src/assistant/http.js'
export {isLoopback,endpoint,checkedFetch,asJSON,readLimited} from '../../../rule-engine-web/src/assistant/http.js'
// 预览只在明确点击时读取目录。密钥仅传给本次请求，不进入连接记录。
export const providers = [
  { type: 'compatible', name: 'OpenAI 兼容接口', url: '' },
  { type: 'deepseek', name: 'DeepSeek', url: 'https://api.deepseek.com', example: 'deepseek-flash', additional: ['deepseek-v4-pro'] },
  { type: 'openai', name: 'OpenAI', url: 'https://api.openai.com/v1', example: 'gpt-5' },
  { type: 'anthropic', name: 'Anthropic', url: 'https://api.anthropic.com/v1', example: 'claude-sonnet-4-6' },
  { type: 'openrouter', name: 'OpenRouter', url: 'https://openrouter.ai/api/v1', example: 'openai/gpt-5' },
  { type: 'ollama', name: 'Ollama', url: 'http://127.0.0.1:11434' },
  { type: 'vllm', name: 'vLLM', url: 'http://localhost:8000/v1' },
]

export function initialProviders() {
  return providers
    .filter((p) => p.example)
    .map((p) => ({
      id: p.type,
      name: p.name,
      url: p.url,
      type: p.type,
      choices: [p.example, ...(p.additional || [])],
      selected: [p.example, ...(p.additional || [])],
      enabled: true,
      status: '示例',
      timeout: 15,
    }))
}
export function availableModels(items) {
  return items
    .filter((p) => p.enabled)
    .flatMap((p) =>
      p.selected.map((id) => ({
        key: JSON.stringify([p.id, id]),
        name: id,
        provider: p.name,
        label: p.name + ' · ' + id,
        efforts: p.type === 'deepseek' ? ['off', 'low', 'high', 'max'] : ['low', 'medium', 'high'],
        defaultEffort: p.type === 'deepseek' ? 'low' : 'medium',
      })),
    )
}
export function modelsURL(config) {
  const url = endpoint(config.url)
  const path = url.pathname.replace(/\/+$/, '')
  if (/\/(?:chat\/completions|responses|messages|models|tags|generate)$/.test(path))
    throw Error('请填写 API 基础地址，去掉具体接口路径。')
  url.pathname = path + (config.type === 'ollama' ? (/\/api$/.test(path) ? '/tags' : '/api/tags') : '/models')
  return url.href
}
export function modelId(input) {
  if (typeof input !== 'string' || !input.trim() || input.trim().length > 256 || /\s/.test(input.trim()))
    throw Error('模型 ID 必须为非空文本，不能含空白。')
  return input.trim()
}
export function validateConnection(item, list, mcp) {
  const name = item.name.trim()
  if (!name) throw Error('请填写连接名称。')
  if (list.some((other) => other.id !== item.id && other.name.toLowerCase() === name.toLowerCase()))
    throw Error('已存在同名连接，请换一个名称。')
  const result = {
    id: item.id || crypto.randomUUID(),
    name,
    type: item.type,
    enabled: item.enabled,
    status: item.status,
  }
  if (mcp && item.type === 'stdio') {
    if (!item.command.trim() || /[\r\n]/.test(item.command))
      throw Error('请单独填写可执行程序，启动参数每行一个。')
    return {
      ...result,
      command: item.command.trim(),
      args: item.args
        .split(/\r?\n/)
        .map((s) => s.trim())
        .filter(Boolean),
      enabled: false,
      status: '待运行时接入',
      tools: [],
    }
  }
  const url = endpoint(item.url).href
  if (!Number.isInteger(item.timeout) || item.timeout < 1 || item.timeout > 120)
    throw Error('超时时间必须为 1 至 120 秒的整数。')
  if (mcp) {
    if (list.some((other) => other.id !== item.id && other.url === url)) throw Error('该 MCP 地址已经添加。')
    const oauth = item.auth === 'oauth'
    if (oauth && !item.clientId?.trim()) throw Error('请填写 OAuth Client ID。')
    return {
      ...result,
      url,
      timeout: item.timeout,
      auth: item.auth,
      tools: item.tools,
      ...(oauth ? { clientId: item.clientId.trim(), scope: item.scope?.trim() || '' } : {}),
    }
  }
  modelsURL(item)
  if (!item.selected.length) throw Error('请至少选择或手动添加一个模型。')
  if (
    item.temperature !== '' &&
    item.temperature != null &&
    (!Number.isFinite(item.temperature) || item.temperature < 0 || item.temperature > 2)
  )
    throw Error('温度需在 0 至 2 之间。')
  if (
    item.maxTokens !== '' &&
    item.maxTokens != null &&
    (!Number.isSafeInteger(item.maxTokens) || item.maxTokens < 1)
  )
    throw Error('最大输出 Token 须为正整数。')
  return {
    ...result,
    url: url.replace(/\/$/, ''),
    timeout: item.timeout,
    stream: item.stream,
    temperature: item.temperature,
    maxTokens: item.maxTokens,
    choices: [...new Set(item.choices.map(modelId))],
    selected: [...new Set(item.selected.map(modelId))],
  }
}

export async function fetchModels(config, secret, signal) {
  const headers = { Accept: 'application/json' }
  if (config.type === 'anthropic') {
    headers['anthropic-version'] = '2023-06-01'
    if (secret) headers['x-api-key'] = secret
  } else if (secret) headers.Authorization = 'Bearer ' + secret
  const url = new URL(modelsURL(config))
  const names = new Set()
  for (let i = 0; i < 10; i++) {
    const result = await asJSON(await checkedFetch(url, { headers, signal }))
    const records = config.type === 'ollama' ? result?.models : result?.data
    if (!Array.isArray(records)) throw Error('返回格式与所选协议不匹配。也可以手动添加模型 ID。')
    for (const row of records) names.add(modelId(config.type === 'ollama' ? row.name : row.id))
    if (!result.has_more || config.type !== 'anthropic') break
    if (!result.last_id || i === 9) throw Error('模型目录分页未完成，请缩小服务端目录。')
    url.searchParams.set('after_id', result.last_id)
  }
  if (!names.size) throw Error('服务没有返回可用模型，请检查访问权限。')
  return [...names]
}

export {discoverTools} from '../../../rule-engine-web/src/assistant/mcp.js'
