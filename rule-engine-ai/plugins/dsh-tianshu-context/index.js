import { defineTool } from '@deepseek-ai/dsh-tools'

const bridgeUrl = String(process.env.TIANSHU_AI_NATIVE_SFTP_URL || '').replace(/\/+$/u, '')
const engineBridgeUrl = String(process.env.TIANSHU_AI_NATIVE_ENGINE_URL || bridgeUrl.replace(/\/native-sftp$/u, '/native-engine')).replace(/\/+$/u, '')
const bridgeToken = String(process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN || '')

async function bridge(operation, payload, signal, endpoint = bridgeUrl) {
  if (!endpoint || !bridgeToken) throw Error('天枢桥接未就绪')
  const response = await fetch(`${endpoint}/${operation}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', 'x-tianshu-ai-bridge-token': bridgeToken },
    body: JSON.stringify(payload),
    signal,
  })
  let body = null
  try { body = await response.json() } catch { /* 统一返回桥接错误。 */ }
  if (!response.ok || body?.success === false) throw Error(body?.message || `SFTP 桥接返回 HTTP ${response.status}`)
  return body?.data || {}
}

const listTool = defineTool({
  name: 'tianshu_sftp_list',
  host: 'independent',
  timeoutMs: 30_000,
  description: '列出当前账户所有已授权可读的天枢 SFTP 目录。路径是虚拟相对路径，不是宿主机路径。',
  parameters: {
    path: { type: 'string', description: '目录路径，留空列出个人 /ai、授权项目目录和授权外部 SFTP 来源。' },
  },
  output: {
    schema: {
      type: 'object',
      additionalProperties: false,
      properties: {
        path: { type: 'string' },
        directories: { type: 'array', items: { type: 'string' } },
        files: { type: 'array', items: {
          type: 'object', additionalProperties: false,
          properties: { name: { type: 'string' }, size: { type: 'integer' } },
        } },
      },
    },
    render: (_args, value) => [{ type: 'text', text: JSON.stringify(value) }],
  },
  async execute(args, exec) {
    const result = await bridge('list', { path: args.path || '' }, exec.signal)
    return {
      path: args.path || '',
      directories: Array.isArray(result.entries) ? result.entries : [],
      files: Array.isArray(result.files) ? result.files.filter((file) => file && typeof file.name === 'string')
        .map((file) => ({ name: file.name, size: Number(file.size) || 0 })) : [],
    }
  },
})

const readTool = defineTool({
  name: 'tianshu_sftp_read',
  host: 'independent',
  timeoutMs: 30_000,
  description: '读取当前账户已授权 SFTP 文件的 UTF-8 文本内容。不能读取宿主机路径、绝对路径或未授权来源。',
  parameters: { path: { type: 'string', required: true, description: 'tianshu_sftp_list 返回的虚拟文件路径。' } },
  output: {
    schema: {
      type: 'object',
      additionalProperties: false,
      properties: {
        name: { type: 'string' },
        size: { type: 'integer' },
        content: { type: 'string' },
        truncated: { type: 'boolean' },
      },
    },
    render: (_args, value) => [{ type: 'text', text: JSON.stringify(value) }],
  },
  async execute(args, exec) {
    const result = await bridge('read', { path: args.path }, exec.signal)
    return {
      name: String(result.name || ''),
      size: Number(result.size) || 0,
      content: String(result.content || ''),
      truncated: result.truncated === true,
    }
  },
})

const engineDescription = '查询和分析天枢决策引擎内容，或准备受权限与审批约束的配置变更。可用 operation 包括 rule_summary、model_summary、variable_info、project_info、rule_schema、execution_find、execution_summary、execution_trace、order_find、order_timeline、execution_funnel、external_api_health、resource_lineage、billing_trace、list_match、inspect_settings、inspect_compare、approval_pending，以及 prepare_rule、prepare_variable、prepare_model、prepare_design、prepare_mock、prepare_settings、prepare_submit 等。查询结果用于解释和原因分析，prepare_* 只生成预检与变更预案，executed 始终由天枢控制台按当前授权模式决定，不要把预案当成已写入结果。'

const engineCatalogTool = defineTool({
  name: 'tianshu_engine_catalog',
  host: 'independent',
  timeoutMs: 30_000,
  description: '读取当前账户可见的天枢能力目录、权限和参数样例。需要查询规则、配置、订单、日志、账单、外数、血缘或准备修改前先使用。',
  parameters: {},
  output: {
    schema: { type: 'array', items: { type: 'object', additionalProperties: true } },
    render: (_args, value) => [{ type: 'text', text: JSON.stringify(value) }],
  },
  async execute(_args, exec) {
    return bridge('catalog', {}, exec.signal, engineBridgeUrl)
  },
})

const engineTool = defineTool({
  name: 'tianshu_engine',
  host: 'independent',
  timeoutMs: 45_000,
  description: engineDescription,
  parameters: {
    tool: { type: 'string', required: true, description: '天枢工具名，先从 tianshu_engine_catalog 获取。' },
    arguments: { type: 'object', required: true, additionalProperties: true, description: '该工具的参数对象，必须使用真实 ID 和已知值。' },
  },
  output: {
    schema: {
      type: 'object', additionalProperties: true,
      properties: {
        operation: { type: 'string' },
        mode: { type: 'string' },
        executed: { type: 'boolean' },
        data: { type: 'object', additionalProperties: true },
      },
    },
    render: (_args, value) => [{ type: 'text', text: JSON.stringify(value) }],
  },
  async execute(args, exec) {
    return bridge('query', { tool: args.tool, arguments: args.arguments || {} }, exec.signal, engineBridgeUrl)
  },
})

export const inject = ['tools']
export function apply(ctx) {
  ctx.tools.register(listTool)
  ctx.tools.register(readTool)
  ctx.tools.register(engineCatalogTool)
  ctx.tools.register(engineTool)
}
