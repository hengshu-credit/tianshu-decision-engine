import { readFileSync } from 'node:fs'
import { parseDocument } from 'yaml'
import AgentPreset from '@deepseek-ai/dsh-agent-preset'

// 排除宿主机专用能力及自动时钟提醒，保留其他运行上下文和定时任务工具。
const excludedIds = new Set(['agent-instructions', 'skill-filesystem', 'tool-cordis', 'persistent-shell', 'tool-pwsh', 'time-context'])
const workspaceTools = [
  ['tool-fs', '@deepseek-ai/dsh-tool-fs'],
  ['tool-fs-search', '@deepseek-ai/dsh-tool-fs-search', { sampleOverCapGlobResults: false }],
  ['tool-bash', '@deepseek-ai/dsh-tool-bash'],
  ['present', '@deepseek-ai/dsh-tool-present'],
  ['tool-jobs', '@deepseek-ai/dsh-tool-jobs'],
  ['tool-plugin-manager', '@deepseek-ai/dsh-plugin-manager/tools'],
]

export function adaptPreset(plugins) {
  const rows = plugins.filter(row => !excludedIds.has(row.id) && row.name !== '@deepseek-ai/dsh-time-context').map(row => {
    if (row.id === 'tool-registry-native') return { ...row, config: { ...row.config, allow: undefined } }
    if (row.id === 'tool-bash' || row.id === 'tool-plugin-manager' || row.id === 'tool-plugin-market' && typeof row.disabled === 'string') return { ...row, disabled: false }
    if (row.id === 'tool-fs') return { ...row, config: { ...row.config, read: true, write: true, edit: true } }
    return row
  })
  for (const [id, name, config] of workspaceTools) {
    if (!rows.some(row => row.id === id)) rows.push({ id, name, ...(config && { config }) })
  }
  return rows
}

export default class TianshuPreset extends AgentPreset {
  constructor(ctx, config) {
    const preset = officialPreset(config.id)
    super(ctx, { ...preset, plugins: adaptPreset(preset.plugins) })
  }
}

// 直接读取当前安装版本的五套声明。只接收数据，不解释 YAML 中的 JavaScript。
export function officialPreset(id) {
  if (!['standard', 'chat', 'ptc', 'minimal', 'cordis'].includes(id)) throw Error('未知 Harness 预设')
  const source = new URL(import.meta.resolve('@deepseek-ai/dsh-web-app/presets/' + id + '.patch.yml'))
  const doc = parseDocument(readFileSync(source, 'utf8'))
  if (doc.errors.length) throw doc.errors[0]
  const preset = doc.toJS()[0].insert.find(row => row.id === 'preset-' + id)?.config
  if (preset?.id !== id || !Array.isArray(preset.plugins)) throw Error('Harness 预设结构已变化')
  return preset
}
