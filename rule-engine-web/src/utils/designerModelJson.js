import { parseTree } from 'jsonc-parser'
import { parseMetadataResponse } from './metadataResponse'

const LEGACY_REFERENCE_IDS = new Set([
  '_varId', '_targetVarId', '_condVarId', '_matchVarId', '_checkVarId', '_rightVarId',
  'leftVarId', 'rightVarId',
])
const LITERAL_VALUES = new Set(['value', 'values', 'constantValue', 'defaultValue', 'condValue', 'testParams', 'sampleParams'])

/**
 * 先定位设计器协议中的资源 ID，再把超出安全整数范围的有效标识保留为十进制字符串。
 * 新增引用节点时同时检查 kind、type 及字段所在位置，避免把固定值或画布节点 ID 当作资源主键。
 *
 * @param {string} json 服务端返回的 modelJson 原文，不能先经 JSON.parse 再序列化
 * @returns {*} 解析后的模型，非引用字段沿用普通 JSON 语义
 * @throws {SyntaxError} 模型为空或不是严格 JSON
 */
export function parseDesignerModelJson(json) {
  const errors = []
  const root = parseTree(json, errors, { disallowComments: true, allowTrailingComma: false, allowEmptyContent: false })
  if (!root || errors.length) throw new SyntaxError('规则设计内容不是有效 JSON')
  const replacements = []
  const pending = [{ node: root, identity: false, scriptReferences: false }]
  while (pending.length) {
    const { node, identity, scriptReferences } = pending.pop()
    if (identity && node.type === 'number') {
      const token = json.slice(node.offset, node.offset + node.length)
      // 复用服务端Long标识边界，仅传一个已确认的引用token，不遍历业务对象。
      const id = parseMetadataResponse(`{"id":${token}}`).id
      if (typeof id === 'string') replacements.push({ start: node.offset, end: node.offset + node.length, value: JSON.stringify(id) })
    } else if (node.type === 'array') {
      for (const child of node.children || []) pending.push({ node: child, identity, scriptReferences })
    } else if (node.type === 'object') {
      const properties = node.children || []
      const field = key => properties.find(property => property.children[0].value === key)?.children[1]?.value
      const kind = field('kind')
      const type = field('type')
      if (kind === 'LITERAL') continue
      for (const property of properties) {
        const [key, value] = property.children
        if (LITERAL_VALUES.has(key.value)) continue
        const reference = LEGACY_REFERENCE_IDS.has(key.value)
          || key.value === 'refId' && ['REFERENCE', 'PATH'].includes(kind)
          || key.value === 'functionId' && (kind === 'FUNCTION' || type === 'func-call')
          || ['ruleId', 'versionBindingId'].includes(key.value) && type === 'rule-call'
          || key.value === 'apiId' && type === 'api-call'
          || key.value === 'listIds' && (kind === 'LIST_QUERY' || type === 'list-write')
          || key.value === 'varId' && (scriptReferences || !!field('refType'))
        pending.push({ node: value, identity: reference, scriptReferences: key.value === 'scriptVarRefs' })
      }
    }
  }
  replacements.sort((a, b) => a.start - b.start)
  const parts = []
  let cursor = 0
  for (const replacement of replacements) {
    parts.push(json.slice(cursor, replacement.start), replacement.value)
    cursor = replacement.end
  }
  parts.push(json.slice(cursor))
  return JSON.parse(parts.join(''))
}
