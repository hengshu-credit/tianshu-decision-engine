// 仅解析常用的单一地址与「姓名 <地址>」，无法识别的项保留给用户修正。
export function mailbox(token) {
  const raw = token.trim()
  const named = /^([^<>@\r\n]*)<\s*([^<>\s]+)\s*>$/.exec(raw)
  const address = named ? named[2] : raw
  const name = named ? named[1].trim().replace(/^"(.+)"$/, '$1') : ''
  const [local, domain, ...extra] = address.split('@')
  const valid =
    !!local &&
    !!domain &&
    !extra.length &&
    address.length <= 254 &&
    local.length <= 64 &&
    /^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+$/.test(local) &&
    !local.startsWith('.') &&
    !local.endsWith('.') &&
    !local.includes('..') &&
    domain.includes('.') &&
    domain.split('.').every((label) => /^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/i.test(label))
  return { name, address, valid, label: name ? name + ' <' + address + '>' : address }
}
export function recipientList(values) {
  const output = [],
    seen = new Set()
  for (const value of values) {
    for (const part of value.split(/[,，;；、\r\n]+/)) {
      const tokens = part.includes('<') ? [part.trim()] : part.trim().split(/\s+/)
      for (const token of tokens) {
        if (!token) continue
        const one = mailbox(token)
        const key = one.valid ? one.address.toLowerCase() : token
        if (!seen.has(key)) {
          seen.add(key)
          output.push(one.valid ? one.label : token)
        }
      }
    }
  }
  return output
}
export function recipientError(list, required = true) {
  if (required && !list.length) return '请添加至少一位收件人'
  return list.some((t) => !mailbox(t).valid) ? '邮箱格式不正确，请修改标红的地址。' : ''
}
