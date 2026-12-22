import { pythonSyntax } from './pythonIntelligence'

// 只解析静态名称、成员及显式导入，不执行模型代码，也不按同名函数搜索整个包。
function qualifiedName(node, read) {
  const names = []
  while (node?.name === 'MemberExpression' && node.lastChild?.name === 'PropertyName') {
    names.push(read(node.lastChild))
    node = node.firstChild
    if (node.name === 'CallExpression') node = node.firstChild
  }
  if (node?.name !== 'VariableName') return null
  names.push(read(node))
  return names.reverse()
}

function imports(statement, read) {
  let from = statement.firstChild.name === 'from' ? '' : null
  let inModule = from !== null
  const result = []
  let current
  for (let token = statement.firstChild; token; token = token.nextSibling) {
    if (token.name === 'import') inModule = false
    else if (token.name === ',') current = null
    else if (['VariableName', '.', 'Ellipsis'].includes(token.name)) {
      if (inModule) from += read(token)
      else if (token.name === 'VariableName') {
        if (token.prevSibling?.name === 'as' && current) current.alias = read(token)
        else {
          if (!current) {
            current = { from, names: [], start: token.from }
            result.push(current)
          }
          current.names.push(read(token))
        }
        current.end = token.to
      }
    }
  }
  return result
}

// 作用域索引只与当前版本的语法树同寿命。重复绑定、参数和普通赋值都不能回退到外层同名函数。
const indexes = new WeakMap()
function indexOf({ tree, read }) {
  if (indexes.has(tree)) return indexes.get(tree)
  const root = { bindings: new Map(), nested: [] }
  let scope = root
  function bind(name, value) {
    scope.bindings.set(name, scope.bindings.has(name) ? null : value)
  }
  tree.iterate({
    enter(ref) {
      if (ref.name === 'FunctionDefinition' || ref.name === 'ClassDefinition') {
        const node = ref.node
        const name = node.getChild('VariableName')
        const body = node.getChild('Body')
        const child = { parent: scope, bindings: new Map(), nested: [], name, isClass: ref.name === 'ClassDefinition',
          start: body?.from ?? ref.to, end: ref.to }
        if (name) bind(read(name), child)
        scope.nested.push(child)
        scope = child
        for (const param of node.getChild('ParamList')?.getChildren('VariableName') || []) {
          if (param.prevSibling?.name !== 'AssignOp') bind(read(param), null)
        }
      } else if (ref.name === 'ImportStatement') {
        for (const item of imports(ref.node, read)) {
          const name = item.alias || item.names[0]
          // 多条 import pkg.x、import pkg.y 会共同绑定 pkg，仍按完整模块名区分。
          if (item.from === null && !item.alias) {
            const previous = scope.bindings.get(name)
            if (!scope.bindings.has(name)) bind(name, { modules: [item] })
            else if (previous?.modules) previous.modules.push(item)
            else bind(name, null)
          } else bind(name, item)
        }
      } else if (ref.name === 'ForStatement') {
        for (let token = ref.node.firstChild; token && token.name !== 'in'; token = token.nextSibling) {
          if (token.name === 'VariableName') bind(read(token), null)
        }
      } else if (ref.name === 'AssignStatement') {
        const node = ref.node
        const target = node.firstChild
        if (target?.name === 'VariableName') {
          const call = node.lastChild
          const type = call?.name === 'CallExpression' && qualifiedName(call.firstChild, read)
          bind(read(target), type ? { type } : null)
        }
      }
    },
    leave(ref) {
      if (ref.name === 'FunctionDefinition' || ref.name === 'ClassDefinition') scope = scope.parent
    },
  })
  indexes.set(tree, root)
  return root
}

function importTarget(path, item, members, hasFile) {
  let module
  let names
  if (item.from === null) {
    // import a.b 要求使用 a.b.f；import a.b as b 则使用 b.f。
    const tail = item.alias ? [] : item.names.slice(1)
    if (!tail.every((name, i) => members[i] === name)) return null
    module = item.names
    names = members.slice(tail.length)
  } else {
    const dots = item.from.match(/^\.+/)?.[0].length || 0
    const folders = path.split('/').slice(0, -1)
    if (dots > folders.length) return null
    module = dots ? folders.slice(0, folders.length - dots + 1) : []
    const suffix = item.from.slice(dots)
    if (suffix) module.push(...suffix.split('.'))
    names = [...item.names, ...members]
  }
  if (!names.length) return null
  // from pkg import sub 后可以调用 sub.f()，也可能是 pkg 导出的类方法。
  for (let i = names.length - 1; i >= 0; i--) {
    const base = [...module, ...names.slice(0, i)].join('/')
    if (!base) continue
    const file = [base + '/__init__.py', base + '.py'].find(hasFile)
    if (file) return { path: file, names: names.slice(i) }
  }
  return null
}

function lookup(state, path, scope, [name, ...members], hasFile) {
  let binding
  if (members.length && ['self', 'cls'].includes(name) && scope.parent?.isClass) {
    binding = scope.parent
  } else {
    while (scope && !scope.bindings.has(name)) {
      scope = scope.parent
      if (scope?.isClass) scope = scope.parent
    }
    binding = scope?.bindings.get(name)
  }
  if (binding?.type && members.length) {
    const [base, ...rest] = binding.type
    members.unshift(...rest)
    while (scope && !scope.bindings.has(base)) scope = scope.parent
    binding = scope?.bindings.get(base)
  }
  if (binding?.modules) {
    for (const item of binding.modules) {
      const target = importTarget(path, item, members, hasFile)
      if (target) return target
    }
    return null
  }
  if (binding?.names) return importTarget(path, binding, members, hasFile)
  for (const member of members) {
    if (!binding?.isClass) return null
    binding = binding.bindings.get(member)
  }
  if (!binding?.name) return null
  if (!binding.position) {
    const lines = state.read({ from: 0, to: binding.name.from }).split(/\r\n?|\n/)
    binding.position = { lineNumber: lines.length, column: lines.at(-1).length + 1 }
  }
  return { path, ...binding.position }
}

const isName = node => node.name === 'VariableName' || node.name === 'PropertyName'

// 悬停只查看当前文件和包清单。返回的目标可能需要在点击后读取另一个模块。
export function pythonDefinitionLink(model, position, path, hasFile) {
  const offset = model.getOffsetAt(position)
  const state = pythonSyntax(model)
  let node = state.tree.resolveInner(offset, 1)
  if (!isName(node)) node = state.tree.resolveInner(offset, -1)
  if (!isName(node)) return null
  let scope = indexOf(state)
  let child
  while ((child = scope.nested.find(s => s.start <= node.from && node.from < s.end))) scope = child
  let names
  if (node.parent.name === 'ImportStatement') {
    const item = imports(node.parent, state.read).find(entry => entry.start <= node.from && node.to <= entry.end)
    if (!item || item.from === null) return null
    names = [item.alias || item.names[0]]
  } else {
    names = qualifiedName(node.name === 'PropertyName' ? node.parent : node, state.read)
  }
  if (!names) return null
  const target = lookup(state, path, scope, names, hasFile)
  return target && { from: node.from, to: node.to, target }
}

// 支持经 __init__.py 等文件再次导出的函数。遇到循环导入即停止。
export async function followPythonDefinition(target, readSource, hasFile) {
  const visited = new Set()
  while (target?.names) {
    const { path, names } = target
    const key = path + ':' + names[0]
    if (visited.has(key)) return null
    visited.add(key)
    const source = await readSource(path)
    if (source == null) return null
    const state = pythonSyntax(source)
    target = lookup(state, path, indexOf(state), names, hasFile)
  }
  return target
}
