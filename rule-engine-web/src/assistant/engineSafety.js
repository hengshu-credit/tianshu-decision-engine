import { hasPermission } from '@/security/permissionState'
import { stringifyExactJson, isExactNumber, exactNumberText } from '@/utils/exactJson'
import { canonicalNumber } from '@/utils/testCaseTools'

export const check = (ok, message) => {
  if (!ok) throw Error(message)
}
export function engineId(value) {
  const n = String(value ?? '')
  check(/^[1-9]\d{0,18}$/.test(n) && BigInt(n) <= 9223372036854775807n, '需要明确有效的资源 ID，请先查询')
  return n
}
export const plain = (o) => o && typeof o === 'object' && !Array.isArray(o)
export const secret =
  /password|passwd|secret|credential|token|api[-_]?key|authorization|cookie|privatekey|passphrase|authconfig|headerconfig|密码|密钥|令牌/i
export const dangerous = (k) => ['constructor', '__proto__', 'prototype'].includes(k)
export function assertArguments(input, depth = 0) {
  check(depth < 24, '参数嵌套过深')
  if (typeof input === 'string')
    check(
      !/\bsk-[\w-]{12,}|\bbearer\s+\S+|(?:password|secret|api[_-]?key|密码|密钥)\s*[:=：]\s*\S+/i.test(input),
      '凭据必须在原业务页面填写',
    )
  if (typeof input === 'number')
    check(!Number.isInteger(input) || Number.isSafeInteger(input), '大整数请使用字符串，避免精度丢失')
  if (!input || typeof input !== 'object') return
  for (const [k, v] of Object.entries(input)) {
    check(
      !dangerous(k) &&
        !secret.test(k) &&
        !/^(systemConstant|builtIn|actorUserId|creatorId|clearCredentials|approvalId|confirmed|forcePublish|publishRules|permissionOverrides|roleIds)$/i.test(
          k,
        ),
      '操作参数不允许包含 ' + k,
    )
    assertArguments(v, depth + 1)
  }
}
export function summaryOnly(raw) {
  let used = 0
  function visit(x, depth) {
    if (isExactNumber(x)) {
      const raw = exactNumberText(x)
      const n = Number(raw)
      // 确保不会丢失精度。长整数和精确小数仍可按离线单原值复用。
      if (!Number.isFinite(n) || (Number.isInteger(n) && !Number.isSafeInteger(n))) return raw
      return String(n) === raw || canonicalNumber(x) === canonicalNumber(n) ? n : raw
    }
    if (depth > 12 || used > 23000) return '[已截断]'
    if (typeof x === 'string') {
      if ((x.startsWith('{') || x.startsWith('[')) && x.length < 500000) {
        try {
          return visit(JSON.parse(x), depth + 1)
        } catch {
          /* 普通文本 */
        }
      }
      used += Math.min(750, x.length)
      return (x.length > 750 ? x.slice(0, 750) + '…' : x).replace(
        /\bsk-[\w-]{10,}|\bbearer\s+\S+|(?:password|secret|api[_-]?key|密码|密钥)\s*[:=：]\s*\S+|(?<!\d)(?:1[3-9]\d{9}|\d{15,19}[xX]?)(?!\d)|[\w.+-]+@[\w.-]+/gi,
        '[已隐藏]',
      )
    }
    if (Array.isArray(x)) return x.slice(0, 80).map((i) => visit(i, depth + 1))
    if (!plain(x)) return x
    const output = {}
    for (const [k, v] of Object.entries(x)) {
      if (
        dangerous(k) ||
        secret.test(k) ||
        /phone|mobile|address|idcard|accountno|bankcard|email|rawbody|binary|scriptcontent|modelcontent|headers|logindetail/i.test(
          k,
        )
      )
        continue
      used += k.length + 4
      if (used > 23000) {
        output._truncated = true
        break
      }
      if ((k === 'id' || k.endsWith('Id')) && typeof v === 'string' && /^[1-9]\d{0,18}$/.test(v) &&
          !/^(traceId|orderId|requestId|callId|rootTraceId|ruleTraceId)$/.test(k)) {
        output[k] = v
      } else output[k] = visit(v, depth + 1)
    }
    return output
  }
  return visit(raw, 0)
}
export const pick = (row, allowed) =>
  Object.fromEntries(
    allowed
      .split(' ')
      .filter((k) => Object.hasOwn(row || {}, k))
      .map((k) => [k, row[k]]),
  )
export const scopeOf = (p) => (p && String(p) !== '0' ? { scope: 'PROJECT', projectId: engineId(p) } : { scope: 'GLOBAL', projectId: null })
export function requireAction(code, project) {
  check(hasPermission(code, scopeOf(project)), '当前账户在目标范围没有 ' + code + ' 权限')
}
export function same(a, b) {
  check(stringifyExactJson(a) === stringifyExactJson(b), '对象、审批或版本已经变化，请重新预览')
}
export const unwrap = async (p) => (await p).data
