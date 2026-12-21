// 只解释独立、已执行的内置调用。不能用丢失引号和类型的显示文本反推实参。
export function readRuntimeWrite(node) {
  if (node?.type !== 'FUNCTION' || node.token !== 'setRuntimeValue' || node.evaluated !== true ||
      !Array.isArray(node.children) || node.children.length !== 2) return null
  const [path, argument] = node.children
  if (!path || !argument || path.evaluated === false || argument.evaluated === false ||
      typeof path.value !== 'string' || !path.value.trim()) return null
  // RequestContext.setValue 返回原值。保留显式 null、false、0 和空字符串。
  const value = argument.value !== undefined ? argument.value : node.value
  if (value === undefined) return null
  const target = node.targetOperand
  const binding = target?.refType && target.refId != null ? target : null
  const display = Number.isSafeInteger(value) ? value.toLocaleString('zh-CN') : JSON.stringify(value)
  return { path: path.value, value, display, binding, trace: node,
    invocation: 'setRuntimeValue(' + JSON.stringify(path.value) + ', ' + JSON.stringify(value) + ')' }
}

// 编译器在赋值后直接读取同一变量同步上下文。仅折叠相邻、已执行、目标和值都一致的同步。
export function isRuntimeSync(previous, write) {
  if (!write || previous?.type !== 'OPERATOR' || previous.token !== '=' || previous.evaluated === false) return false
  const target = previous.children?.[0]
  const argument = write.trace.children[1]
  if (target?.token !== write.path || argument.token !== write.path ||
      !['VARIABLE', 'FIELD'].includes(argument.type)) return false
  const rhs = previous.children?.[1]
  const value = previous.value !== undefined ? previous.value : rhs?.token === 'null' ? null : rhs?.value
  return Object.is(value, write.value) || (value != null && typeof value === 'object' &&
    JSON.stringify(value) === JSON.stringify(write.value))
}

export function displayValue(value) {
  if (value === undefined) return '未记录'
  if (value === null) return 'null'
  if (value === '') return '""'
  return typeof value === 'object' ? JSON.stringify(value) : String(value)
}
