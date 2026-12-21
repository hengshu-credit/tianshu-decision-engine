// 只检查当前呈现的业务组件、浏览器允许读取的样式表和事件函数。
// 不抓取其他页面的脚本包，不序列化 Vue 响应式状态、闭包、网络响应或登录凭据。
export function scrubCode(value) {
  return String(value || '')
    .replace(/(?:https?:\/\/|file:\/\/\/)[^\s"'<>)]*/giu, '[地址已隐藏]')
    .replace(/(?:url|image-set)\([^)]*\)/giu, 'none')
    .replace(/\b(?:sk-[\w-]{10,}|bearer\s+[\w.~-]+|eyJ[\w-]+\.[\w-]+\.[\w-]+)\b/giu, '[已隐藏]')
    .replace(/((?:password|passwd|secret|api[_-]?key|credential|access[_-]?token|authorization|cookie|密码|密钥|令牌)["']?\s*[:=]\s*)(["'])(.*?)\2/giu, '$1$2[已隐藏]$2')
    .replace(/([?&](?:token|key|password|signature|access_token|secret)=)[^&\s"']+/giu, '$1[已隐藏]')
    .replace(/(?:[A-Za-z]:[\\/]|\/(?:home|Users|root)\/)[^\s"'<>]+/gu, '[路径已隐藏]')
    .replace(/[\w.+-]+@[\w.-]+/gu, '•••')
}

function rulesOf(sheet) {
  try { return Array.from(sheet.cssRules || []) } catch { return [] }
}

function applicableRules(roots, members) {
  const styles = new Map(roots.map(element => [element, new Set()]))
  const selectors = new Map()
  const visit = (sheet, groups = []) => {
    for (const rule of rulesOf(sheet)) {
      if (rule.selectorText) {
        const selector = rule.selectorText.replace(/::[\w-]+(?:\([^)]*\))?|:(?:hover|active|focus-visible|focus-within|focus)(?![\w-])/g, '')
        if (!selector) continue
        let matches = selectors.get(selector)
        if (!matches) {
          try {
            matches = new Set()
            for (const candidate of document.querySelectorAll(selector)) {
              for (const root of members.get(candidate) || []) matches.add(root)
            }
          } catch { continue }
          selectors.set(selector, matches)
        }
        if (!matches.size) continue
        const text = scrubCode(groups.reduceRight((body, group) => group + ' {\n' + body + '\n}', rule.cssText))
        for (const root of matches) styles.get(root).add(text)
      } else if (rule.cssRules) {
        visit(rule, [...groups, rule.cssText.split('{', 1)[0].trim()])
      }
    }
  }
  for (const sheet of [...document.styleSheets, ...(document.adoptedStyleSheets || [])]) {
    if (!sheet.disabled) visit(sheet)
  }
  return styles
}

const appearance = [
  'display', 'position', 'box-sizing', 'width', 'height', 'margin', 'padding', 'gap', 'flex', 'grid-template-columns',
  'justify-content', 'align-items', 'overflow', 'background-color', 'color', 'border', 'border-radius',
  'box-shadow', 'font-family', 'font-size', 'font-weight', 'font-variation-settings', 'line-height', 'text-align', 'cursor',
]

function cssOf(root, styles) {
  const computed = getComputedStyle(root)
  const matched = Array.from(styles).join('\n\n')
  const variables = new Set(Array.from(matched.matchAll(/var\((--[\w-]+)/g), m => m[1]))
  const declarations = [...appearance, ...variables].map(key => {
    const value = scrubCode(computed.getPropertyValue(key)).trim()
    return value && '  ' + key + ': ' + value + ';'
  }).filter(Boolean)
  return '/* 选中节点的计算样式 */\n' + root.localName + ' {\n' + declarations.join('\n') + '\n}\n\n' + matched
}

function sourceFor(fn) {
  if (typeof fn !== 'function') return ''
  try {
    const text = Function.prototype.toString.call(fn)
    return text.includes('[native code]') ? '' : scrubCode(text)
  } catch { return '' }
}

function componentSource(instance, full) {
  const type = instance?.type
  if (!type || typeof type !== 'object') return ''
  const name = type.name || type.__name || type.__file?.split(/[/\\]/).at(-1) || 'Vue'
  if (/^(El[A-Z]|Transition|KeepAlive|RouterView|RouterLink)/.test(name)) return ''
  const sources = new Set()
  const add = (key, value) => {
    const body = sourceFor(value)
    if (body) sources.add('// ' + key + '\n' + body)
  }
  if (full) {
    add('render', instance.render)
    add('setup', type.setup)
  }
  for (const group of ['methods', 'computed', 'watch']) {
    for (const [key, value] of Object.entries(type[group] || {})) {
      add(group + '.' + key, value?.handler || value)
      if (group === 'computed') {
        add(key + '.get', value?.get)
        add(key + '.set', value?.set)
      }
    }
  }
  for (const key of ['created', 'mounted', 'updated', 'activated', 'beforeUnmount']) add(key, type[key])
  return sources.size ? '// ' + name + '\n' + Array.from(sources).join('\n\n') : ''
}

function scriptsOf(roots, members, route, page) {
  const scripts = new Map(roots.map(root => [root, new Set()]))
  const sources = new Map()
  function include(root, instance) {
    if (!instance) return
    if (!sources.has(instance.type)) sources.set(instance.type, componentSource(instance, page || !instance.type?.methods))
    const text = sources.get(instance.type)
    if (text) scripts.get(root).add(text)
  }
  const instance = route?.matched?.at(-1)?.instances?.default?.$
  const seen = new Set()
  function visit(vnode, owner) {
    if (!vnode || seen.has(vnode)) return
    seen.add(vnode)
    const el = vnode.el
    if (el instanceof Element) {
      const related = members.get(el)
      if (related) {
        for (const root of related) {
          for (const [key, listener] of Object.entries(vnode.props || {})) {
            if (!/^on[A-Z]/.test(key)) continue
            for (const handler of Array.isArray(listener) ? listener : [listener]) {
              const source = sourceFor(handler)
              if (source) scripts.get(root).add('// ' + el.localName + ' · ' + key + '\n' + source)
            }
          }
          include(root, vnode.ctx)
          include(root, owner)
        }
      }
    }
    if (vnode.component) visit(vnode.component.subTree, vnode.component)
    if (Array.isArray(vnode.children)) for (const child of vnode.children) if (child?.__v_isVNode) visit(child, owner)
    if (vnode.suspense?.activeBranch) visit(vnode.suspense.activeBranch, owner)
  }
  if (instance?.subTree) visit(instance.subTree, instance)
  for (const [node, affected] of members) {
    for (const child of node.children) {
      if (child.localName !== 'script' || child.hasAttribute('src') || child.matches('[data-sensitive],[hidden]')) continue
      if (child.type && !['module', 'text/javascript', 'application/javascript'].includes(child.type)) continue
      const source = scrubCode(child.textContent)
      if (source) for (const root of affected) scripts.get(root).add(source)
    }
    for (const attr of node.attributes) {
      if (!/^on[a-z]+$/.test(attr.name)) continue
      for (const root of affected) scripts.get(root).add('// ' + node.localName + ' · ' + attr.name + '\n' + scrubCode(attr.value))
    }
  }
  for (const root of roots) {
    // Vue 会把 @click 绑定成原生函数代理。把页面方法一并带上，保留真正的业务处理函数。
    if (page || root.closest('.layout-main') || !scripts.get(root).size) include(root, instance)
    if (!scripts.get(root).size) include(root, root.__vueParentComponent)
  }
  return scripts
}

// 每次选择只遍历一次样式表和已挂载的组件树，框选时各标签分别持有自己的代码。
export function captureCode(fragments, route, page = false) {
  const roots = Array.from(fragments.keys())
  if (!roots.length) return
  const members = new Map()
  for (const [root, fragment] of fragments) {
    for (const node of fragment.elements) {
      if (!members.has(node)) members.set(node, new Set())
      members.get(node).add(root)
    }
    delete fragment.elements
  }
  const styles = applicableRules(roots, members)
  const scripts = scriptsOf(roots, members, route, page)
  for (const [root, fragment] of fragments) {
    fragment.css = cssOf(root, styles.get(root))
    fragment.javascript = Array.from(scripts.get(root)).join('\n\n')
  }
}
