// 表单只拆分可独立修改的包名和版本。环境标记、注释及空行也属于同一份清单。
const constraint = /^(?:[<>=!~]|\()/

export function parseRequirementLine(raw) {
  if (!raw.trim() || raw.trimStart().startsWith('#')) return { kind: 'note', raw }
  const split = raw.search(/;|\s+#/)
  const body = split < 0 ? raw : raw.slice(0, split)
  const match = body.trim().match(/^([a-z0-9][a-z0-9._-]*(?:\s*\[[^\]]+\])?)\s*(.*)$/i)
  // 不猜测 URL、指令和不完整的输入，整行保留给用户修正，最终由 Runtime 校验。
  if (!match || (match[2] && !constraint.test(match[2]))) return { kind: 'literal', raw }
  const name = match[1]
  const version = match[2].replace(/^==(?!=)(?!.*,)\s*/, '')
  const suffix = raw.slice(body.trimEnd().length)
  return { name, version, suffix, original: { name, version, raw } }
}

export function formatRequirementLine(item) {
  if (item.kind === 'note' || item.kind === 'literal') return item.raw
  if (item.original && item.name === item.original.name && item.version === item.original.version) {
    return item.original.raw
  }
  const name = item.name.trim()
  const version = item.version.trim()
  const operator = version && !constraint.test(version) ? '==' : ''
  return name + operator + version + (item.suffix || '')
}
