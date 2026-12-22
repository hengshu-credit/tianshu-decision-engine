import { TreeFragment } from '@lezer/common'
import { parser } from '@lezer/python'

function fn(label, parameters, documentation) {
  return { label, parameters: parameters.filter(param => param !== '*' && param !== '/'),
    detail: label + '(' + parameters.join(', ') + ')', documentation, kind: 'FUNCTION', insertText: label }
}

const tianshu = [
  fn('model', ['fn=None', '*', 'inputs=None', 'outputs=None', 'input_mode=None', 'output_name=None'],
    '声明模型入口。PAYLOAD 接收完整输入对象，PARAMETERS 按函数参数绑定。inputs 和 outputs 描述输入输出契约。'),
  fn('field', ['type_hint', '**options'], '声明字段类型、别名和约束。alias 指定公开名，ge 和 le 指定上下限，default 补齐缺失输入。'),
  fn('resource', ['fn=None', '*', 'preload=True'], '登记可复用的模型资源，例如只需加载一次的模型文件。'),
  fn('warmup', ['fn'], '登记模型预热函数。'),
  fn('shutdown', ['fn'], '登记关闭时释放资源的函数。'),
]
const builtins = [
  fn('len', ['obj'], '返回对象的长度，例如列表元素个数或字符串字符数。'),
  fn('round', ['number', 'ndigits=None'], '将数值舍入到指定小数位数，省略位数时返回最接近的整数。'),
  fn('sum', ['iterable', 'start=0'], '从初始值开始累加可迭代对象中的元素。'),
  fn('min', ['iterable', '*', 'key=None'], '返回最小元素，也可传入多个值进行比较。'),
  fn('max', ['iterable', '*', 'key=None'], '返回最大元素，也可传入多个值进行比较。'),
  fn('abs', ['x'], '返回数值的绝对值。'),
  fn('int', ['x=0', 'base=10'], '转换为整数，解析字符串时可以指定进制。'),
  fn('float', ['x=0.0'], '将数值或字符串转换为浮点数。'),
  fn('str', ['object=""'], '返回对象的字符串表示。'),
  fn('bool', ['x=False'], '根据对象的真值返回 True 或 False。'),
  fn('list', ['iterable=()'], '从可迭代对象创建列表。'),
  fn('dict', ['mapping', '**kwargs'], '从映射、键值对或关键字参数创建字典。'),
  fn('set', ['iterable=()'], '创建元素不重复的集合。'),
  fn('tuple', ['iterable=()'], '创建不可变的元组。'),
  fn('isinstance', ['obj', 'classinfo'], '判断对象是否属于给定的类型或其子类型。'),
  fn('range', ['start', 'stop', 'step=1'], '生成不包含终点的整数序列。仅传终点时从 0 开始。'),
  fn('enumerate', ['iterable', 'start=0'], '依次返回序号和对应的元素。'),
  fn('zip', ['*iterables', 'strict=False'], '并行遍历多个可迭代对象，将对应元素组成元组。'),
  fn('sorted', ['iterable', '*', 'key=None', 'reverse=False'], '返回排序后的新列表。key 指定排序依据。'),
  fn('any', ['iterable'], '至少一个元素为真时返回 True。'),
  fn('all', ['iterable'], '所有元素为真时返回 True。'),
  fn('print', ['*objects', 'sep=" "', 'end="\\n"'], '输出对象，默认使用空格分隔并在末尾换行。'),
]
const methods = [
  fn('get', ['key', 'default=None'], '读取字典中的值，键不存在时返回默认值。'),
  fn('items', [], '返回字典的键值对视图。'),
  fn('keys', [], '返回字典的键视图。'),
  fn('values', [], '返回字典的值视图。'),
  fn('update', ['other'], '将键值对合并到当前字典，覆盖同名键。'),
  fn('append', ['value'], '向列表末尾追加一个元素。'),
  fn('extend', ['iterable'], '向列表末尾追加多个元素。'),
  fn('strip', ['chars=None'], '去掉字符串两端的指定字符，默认去掉空白字符。'),
  fn('split', ['sep=None', 'maxsplit=-1'], '按分隔符拆分字符串并返回列表。'),
]
const keywords = 'and as assert async await break class continue def del elif else except False finally for from if import in is lambda None not or pass raise return True try while with yield'
  .split(' ').map(label => ({ label, insertText: label, detail: 'Python 关键字' }))

// 同一次输入的补全、签名和悬停共享语法树。关闭文件后不保留其源码。
const parsed = new WeakMap()
export function pythonSyntax(model) {
  if (typeof model === 'string') return { tree: parser.parse(model), read: node => model.slice(node.from, node.to) }
  const version = model.getVersionId()
  let state = parsed.get(model)
  if (!state) {
    state = { fragments: [] }
    parsed.set(model, state)
    // 连续输入时复用未变动的语法节点。多光标同时改动时重新解析。
    model.onDidChangeContent(({ changes }) => {
      if (changes.length !== 1) { state.fragments = []; return }
      const { rangeOffset: from, rangeLength, text } = changes[0]
      state.fragments = TreeFragment.applyChanges(state.fragments, [
        { fromA: from, toA: from + rangeLength, fromB: from, toB: from + text.length },
      ])
    })
  }
  if (state.version !== version) {
    const source = model.getValue()
    state.version = version
    state.tree = parser.parse(source, state.fragments)
    state.fragments = TreeFragment.addTree(state.tree)
    state.read = node => source.slice(node.from, node.to)
  }
  return state
}

function inspect({ model, position }) {
  const state = pythonSyntax(model)
  const offset = model.getOffsetAt(position)
  return { ...state, offset, node: state.tree.resolveInner(offset, -1) }
}

// 目录和 Monaco 符号跳转共用补全的语法树，位置按编辑器的 UTF-16 偏移量计算。
export function pythonOutline(model) {
  const { tree, read } = pythonSyntax(model)
  const entries = []
  tree.iterate({ enter(ref) {
    if (ref.name !== 'FunctionDefinition' && ref.name !== 'ClassDefinition') return
    const name = ref.node.getChild('VariableName')
    if (!name) return
    const { lineNumber, column } = model.getPositionAt(name.from)
    entries.push({ name: read(name), kind: ref.name === 'ClassDefinition' ? 'Class' : 'Function',
      lineNumber, column, endLine: model.getPositionAt(ref.to).lineNumber })
  } })
  return entries
}

function parameters(params, read) {
  const result = []
  let start = params.from + 1
  for (let child = params.firstChild; child; child = child.nextSibling) {
    if (child.name !== ',' && child.name !== ')') continue
    const value = read({ from: start, to: child.from }).trim()
    if (value) result.push(value)
    start = child.to
  }
  return result
}

function symbols({ tree, read, offset }) {
  const items = new Map([...keywords, ...builtins, ...tianshu].map(item => [item.label, item]))
  tree.iterate({ enter(ref) {
    if (ref.name === 'FunctionDefinition' || ref.name === 'ClassDefinition') {
      const node = ref.node
      const name = node.getChild('VariableName')
      const params = node.getChild('ParamList')
      const first = node.getChild('Body')?.firstChild?.nextSibling
      const doc = first?.name === 'ExpressionStatement' && first.getChild('String')
      if (name) {
        const label = read(name)
        const description = doc ? read(doc).replace(/^["']+|["']+$/g, '').trim().split('\n')[0] : '当前文件定义'
        // Monaco 将补全和悬停的说明视为 Markdown，文件中的文档字符串只作文本展示。
        items.set(label, fn(label, params ? parameters(params, read) : [], description.replace(/([\\[\]<>`*_])/g, '\\$1')))
      }
      // 函数外不提示它的局部变量。
      return ref.from <= offset && offset <= ref.to
    }
    if (ref.name !== 'AssignStatement' && ref.name !== 'ParamList' && ref.name !== 'ImportStatement') return
    const node = ref.node
    const names = ref.name === 'AssignStatement' ? [node.firstChild] : node.getChildren('VariableName')
    for (const name of names) {
      if (name?.name !== 'VariableName' || name.prevSibling?.name === 'AssignOp') continue
      const label = read(name)
      if (ref.name === 'ImportStatement' && items.has(label)) continue
      items.set(label, { label, insertText: label, detail: ref.name === 'ParamList' ? '函数参数' : '当前文件' })
    }
    return false
  } })
  return [...items.values()]
}

export function pythonCompletions(context, snippets = []) {
  const { position, linePrefix } = context
  const prefix = linePrefix.slice(0, context.model.getWordUntilPosition(position).startColumn - 1)
  if (/(?:\btianshu\.|\bfrom\s+tianshu\s+import\s+)$/.test(prefix)) return tianshu
  if (prefix.endsWith('.')) return methods
  const items = symbols(inspect(context))
  // 片段快捷指令最长 80 字符，连字符也是指令的一部分。
  const trigger = linePrefix.slice(-80).match(/[\p{ID_Continue}-]+$/u)?.[0] || ''
  const range = { startLineNumber: position.lineNumber, endLineNumber: position.lineNumber,
    startColumn: position.column - trigger.length, endColumn: position.column }
  return [...items, ...snippets.map(item => ({ ...item, range: item.label.startsWith(trigger) ? range : undefined, insertText: item.code }))]
}

function lookup(state, name) {
  const member = name.parent?.name === 'MemberExpression'
  const items = member ? (state.read(name.parent.firstChild) === 'tianshu' ? tianshu : methods) : symbols(state)
  const label = state.read(name)
  return items.find(item => item.label === label)
}

export function pythonHover(context) {
  const state = inspect(context)
  let name = state.node
  if (!['VariableName', 'PropertyName'].includes(name.name)) name = state.tree.resolveInner(state.offset, 1)
  if (!['VariableName', 'PropertyName'].includes(name.name)) return null
  const item = lookup(state, name)
  if (!item?.documentation) return null
  return { contents: [{ value: '```python\n' + item.detail.replaceAll('```', '') + '\n```' }, { value: item.documentation }] }
}

export function pythonSignatureHelp(context) {
  const state = inspect(context)
  let list = state.node
  while (list && list.name !== 'ArgList') list = list.parent
  if (!list || (list.lastChild?.name === ')' && state.offset === list.to)) return null
  const callee = list.prevSibling
  const name = callee?.name === 'MemberExpression' ? callee.getChild('PropertyName') : callee
  if (!name) return null
  const item = lookup(state, name)
  if (!item?.parameters) return null
  const commas = list.getChildren(',').filter(node => node.to <= state.offset).length
  return { label: item.detail, parameters: item.parameters.map(label => ({ label, documentation: item.documentation })),
    activeParameter: Math.min(commas, Math.max(0, item.parameters.length - 1)) }
}
