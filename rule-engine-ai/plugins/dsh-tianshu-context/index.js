import { defineTool } from '@deepseek-ai/dsh-tools'

const bridgeUrl = String(process.env.TIANSHU_AI_NATIVE_SFTP_URL || '').replace(/\/+$/u, '')
const bridgeToken = String(process.env.TIANSHU_AI_NATIVE_SFTP_TOKEN || '')

async function bridge(operation, payload, signal) {
  if (!bridgeUrl || !bridgeToken) throw Error('天枢 SFTP 桥接未就绪')
  const response = await fetch(`${bridgeUrl}/${operation}`, {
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
        path: { type: 'string', required: true },
        directories: { type: 'array', required: true, items: { type: 'string' } },
        files: { type: 'array', required: true, items: {
          type: 'object', additionalProperties: false,
          properties: { name: { type: 'string', required: true }, size: { type: 'integer', required: true } },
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
        name: { type: 'string', required: true },
        size: { type: 'integer', required: true },
        content: { type: 'string', required: true },
        truncated: { type: 'boolean', required: true },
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

export const inject = ['tools']
export function apply(ctx) {
  ctx.tools.register(listTool)
  ctx.tools.register(readTool)
}
