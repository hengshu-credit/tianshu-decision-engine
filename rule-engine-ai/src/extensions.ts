import { Client } from '@modelcontextprotocol/sdk/client/index.js'
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js'
import { getQuickJS, shouldInterruptAfterDeadline } from 'quickjs-emscripten'
import { parseDocument } from 'yaml'

export type Attachment = { name: string; mime: string; content: string }
export type Tool = { id: string; url: string; tool: string; token: string }
export async function skillInput(skill: Attachment, input: object) {
  if (skill.mime !== 'text/plain' || !skill.name.toLowerCase().endsWith('.md')) throw Error('skill')
  const match = skill.content.replace(/\r\n/g, '\n').match(/^---\s*\n([\s\S]+?)\n---\s*\n([\s\S]+)$/)
  if (!match) throw Error('skill')
  const doc = parseDocument(match[1], { schema: 'core' })
  if (doc.errors.length || doc.warnings.length) throw Error('skill')
  const meta = doc.toJS({ maxAliasCount: 0 })
  if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(meta?.name || '') || meta.name.length > 64 || !meta.description?.trim())
    throw Error('skill')
  // 仅显式选择的技能可以执行纯计算段。QuickJS 无进程、网络、文件系统或宿主对象绑定。
  const scripts = Array.from(match[2].matchAll(/```tianshu-js\n([\s\S]+?)\n```/g))
  if (scripts.length > 1) throw Error('skill')
  let result
  if (scripts.length) {
    const engine = await getQuickJS()
    const source =
      '"use strict";const input=JSON.parse(' +
      JSON.stringify(JSON.stringify(input)) +
      ');JSON.stringify((()=>{\n' +
      scripts[0][1] +
      '\n})())'
    const output = engine.evalCode(source, {
      memoryLimitBytes: 16 * 1024 * 1024,
      shouldInterrupt: shouldInterruptAfterDeadline(Date.now() + 1500),
    })
    if (typeof output !== 'string' || output.length > 32000) throw Error('skill')
    result = JSON.parse(output)
  }
  return { name: meta.name, instructions: match[2].replace(scripts[0]?.[0] || '', ''), result }
}

export async function callApprovedTool(tool: Tool, args: Record<string, unknown>) {
  const url = new URL(tool.url)
  const transport = new StreamableHTTPClientTransport(url, {
    requestInit: { redirect: 'error', headers: tool.token ? { Authorization: 'Bearer ' + tool.token } : {} },
    fetch: async (input, init) => {
      const requestUrl = new URL(input instanceof Request ? input.url : String(input))
      if (requestUrl.href !== url.href) throw Error('unapproved endpoint')
      return fetch(input, { ...init, redirect: 'error', signal: AbortSignal.timeout(20000) })
    },
  })
  const client = new Client({ name: 'tianshu-assistant', version: '1.0.0' })
  try {
    await client.connect(transport)
    let list = await client.listTools()
    let selected = list.tools.find((t) => t.name === tool.tool)
    const cursors = new Set<string>()
    while (!selected && list.nextCursor) {
      if (cursors.size >= 20 || cursors.has(list.nextCursor)) throw Error('tool pagination')
      cursors.add(list.nextCursor)
      list = await client.listTools({ cursor: list.nextCursor })
      selected = list.tools.find((t) => t.name === tool.tool)
    }
    if (!selected || selected.annotations?.destructiveHint === true || selected.annotations?.readOnlyHint !== true)
      throw Error('unapproved tool')
    const result = await client.callTool({ name: tool.tool, arguments: args })
    if (result.isError) throw Error('tool error')
    const output = result.structuredContent ?? result.content
    if (!output || JSON.stringify(output).length > 64000) throw Error('tool output')
    return output
  } finally {
    if (transport.sessionId) await transport.terminateSession().catch(() => {})
    await client.close()
  }
}
