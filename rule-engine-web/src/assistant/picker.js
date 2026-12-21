import { captureCode, scrubCode } from './referenceCode'

// 从可见节点重建用于对话的 HTML 片段，不复制事件、URL、任意 data 属性和表单原值。
const blocked =
  '.ts-ai-chat,.ts-ai-side,.ts-official-ai,.ts-workbench,iframe,object,embed,head,svg script,[hidden],[inert],[aria-hidden="true"],.ts-ai-options,.ts-model-menu,.ts-ai-launch,.ts-pick-box,.ts-pick-tip,.ts-pick-range,.ts-pick-marks,.ts-office-window,script,style,noscript,template,link,meta,input[type=hidden],input[type=file],.layout-account,.ts-ai-dialog,[data-ai-picker-toolbar],input[type=password],[autocomplete*=password],[data-sensitive],.monaco-editor,.el-input--password,[contenteditable=true]'
const sensitive = /密码|口令|令牌|密钥|凭据|验证码|password|passwd|credential|cookie|token|secret|api[_ -]?key|bearer|authorization|private[_ -]?key|sk-[\w-]{10,}/i
function privateNode(node) {
  if (node.matches(blocked)) return true
  if (node.matches('input,textarea,select,.el-form-item,.el-input,.el-textarea,.el-descriptions__content,td')) {
    const field = node.closest('.el-form-item')
    const header = node.matches('td') && (node.closest('.el-table')?.querySelectorAll('.el-table__header th')?.[node.cellIndex]
      || node.closest('table')?.querySelectorAll('thead th')?.[node.cellIndex])
    const info = [node.id, node.getAttribute('name'), node.getAttribute('placeholder'), node.getAttribute('aria-label'),
      field?.querySelector('.el-form-item__label')?.textContent, header?.textContent,
      node.previousElementSibling?.matches('.el-descriptions__label') && node.previousElementSibling.textContent]
    if (info.some(value => sensitive.test(value || ''))) return true
  }
  return false
}

const structuralAttributes = new Set([
  'lang', 'dir', 'alt', 'colspan', 'rowspan', 'tabindex', 'readonly', 'disabled', 'required', 'multiple',
  'aria-expanded', 'aria-disabled', 'aria-haspopup', 'aria-pressed', 'aria-current', 'aria-controls',
  'viewBox', 'width', 'height', 'x', 'y', 'x1', 'y1', 'x2', 'y2', 'cx', 'cy', 'r', 'rx', 'ry', 'points',
  'fill', 'stroke', 'stroke-width', 'transform', 'd', 'preserveAspectRatio', 'stroke-linecap', 'stroke-linejoin',
])
const escapeHtml = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')

// 只在确认选择时构建快照。限制遍历量，避免大表格或设计器画布拖慢悬停。
export function visibleFragment(element, limit = 3200, elements) {
  let remaining = limit, visited = 0
  const words = []
  const maxNodes = elements ? Infinity : 1200
  let tooDeep = false
  function render(node, depth) {
    if (remaining <= 0 || ++visited > maxNodes) return ''
    if (depth > 256) { tooDeep = true; return '' }
    if (node.nodeType === Node.TEXT_NODE) {
      const text = cleanBusiness(node.textContent, elements ? remaining : Math.min(320, remaining))
      if (!text) return ''
      words.push(text)
      const escaped = escapeHtml(text)
      remaining -= escaped.length
      return escaped
    }
    if (!(node instanceof Element) || privateNode(node)) return ''
    const style = getComputedStyle(node)
    if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return ''
    const tag = node.localName
    if (!/^[a-z][a-z0-9-]*$/i.test(tag)) return ''
    elements?.push(node)
    let start = '<' + tag
    for (const name of ['role', 'aria-label', 'aria-checked', 'aria-selected', 'type', 'placeholder', 'title', 'id', 'class']) {
      const value = cleanBusiness(node.getAttribute(name), elements ? Infinity : 96)
      if (value) start += ' ' + name + '="' + escapeHtml(value) + '"'
    }
    if (elements) {
      const inline = scrubCode(node.getAttribute('style'))
      if (inline) start += ' style="' + escapeHtml(inline) + '"'
      for (const attr of node.attributes) {
        if (structuralAttributes.has(attr.name) && !sensitive.test(attr.value))
          start += ' ' + attr.name + '="' + escapeHtml(scrubCode(attr.value)) + '"'
      }
    }
    start += '>'
    const end = ['input', 'img', 'br', 'hr'].includes(tag) ? '' : '</' + tag + '>'
    remaining -= start.length + end.length
    let content = ''
    if (tag !== 'textarea') {
      for (const child of node.childNodes) {
        if (remaining <= 0 || visited >= maxNodes) break
        content += render(child, depth + 1)
      }
    }
    return start + content + end
  }
  if (!element || element.closest(blocked)) return null
  for (let parent = element.parentElement; parent; parent = parent.parentElement) {
    if (privateNode(parent)) return null
  }
  const html = render(element, 0)
  return html ? { html, text: words.join(' ').slice(0, 2400), truncated: tooDeep || remaining <= 0 || visited >= maxNodes } : null
}

export function pageFragment(element, route) {
  const elements = []
  const fragment = visibleFragment(element, Infinity, elements)
  if (fragment) {
    fragment.elements = elements
    captureCode(new Map([[element, fragment]]), route, true)
  }
  return fragment
}

function selectionRefs(items, route) {
  const fragments = new Map()
  const refs = []
  // 内层文字、图标和包装层经常指向同一个控件，只给每个实际元素创建一次标签。
  const picked = new Set(items.map(item => item.selected))
  const parents = new Set()
  for (const node of picked) {
    for (let p = node.parentElement; p; p = p.parentElement) {
      if (picked.has(p)) parents.add(p)
    }
  }
  for (const { selected, ref } of items) {
    if (fragments.has(selected) || (parents.has(selected) && !selected.matches(controls))) continue
    const elements = []
    const fragment = visibleFragment(selected, Infinity, elements)
    if (!fragment) continue
    if (ref.label.startsWith('元素 · ') && fragment.text) ref.label = selected.localName + ' · ' + fragment.text.slice(0, 44)
    Object.assign(ref, { tag: selected.localName, html: fragment.html, elements })
    fragments.set(selected, ref)
    refs.push(ref)
  }
  captureCode(fragments, route)
  return refs
}

const controls =
  'button,a,[role=button],[role=tab],[role=switch],.el-select,.el-input,.el-checkbox,.el-radio-button,.el-textarea,input,select,textarea'
const containers =
  '.el-form-item,td,th,.el-tag,.section-title,.el-alert,.prop-title,.toolbar-title,.el-descriptions__label,.el-descriptions__content,dt,dd,h1,h2,h3,summary,label'
function clean(value) {
  const label = String(value || '')
    .replace(/\s+/g, ' ')
    .trim()
  if (!label || sensitive.test(label)) return ''
  return label
    .replace(/\d{7,}/g, '•••')
    .replace(/[\w.+-]+@[\w.-]+/g, '•••')
    .slice(0, 46)
}
function cleanBusiness(value, limit = 320) {
  const text = String(value || '').replace(/\s+/g, ' ').trim()
  if (!text || sensitive.test(text)) return ''
  return text
    .replace(/\d{7,}/g, '•••')
    .replace(/[\w.+-]+@[\w.-]+/g, '•••')
    .slice(0, limit)
}
function graphInfo(element, designer) {
  const graph = designer?.lf?.getGraphData()
  if (!graph) return
  if (element.matches('.lf-node')) {
    const rect = element.getBBox()
    const nodes = graph.nodes.filter(
      (node) =>
        Math.abs(node.x - rect.x - rect.width / 2) < 3 && Math.abs(node.y - rect.y - rect.height / 2) < 3,
    )
    if (nodes.length === 1) return { id: nodes[0].id, label: clean(nodes[0].properties?.nodeName) }
  } else {
    const points = element.querySelector('polyline')?.points
    if (!points?.length) return
    const same = (a, b) => a && Math.hypot(a.x - b.x, a.y - b.y) < 1
    const edges = graph.edges.filter(
      (e) => same(e.startPoint, points[0]) && same(e.endPoint, points[points.length - 1]),
    )
    if (edges.length === 1)
      return { id: edges[0].id, label: clean(edges[0].properties?.conditionName) || '连接线' }
  }
}
// DOM 路径只用作同一页面内的去重依据，不读取 id、class、表单值或 HTML。
function elementPath(target) {
  const path = []
  for (let e = target; e && e !== document.body; e = e.parentElement) {
    let i = 0
    for (let prev = e.previousElementSibling; prev; prev = prev.previousElementSibling) i++
    path.push(e.localName + ':' + i)
    if (e.matches('.layout-main')) break
  }
  return path.reverse().join('/')
}

function genericLabel(target) {
  const tag = target.localName
  const direct = Array.from(target.childNodes)
    .filter((n) => n.nodeType === 3)
    .map((n) => n.textContent)
    .join(' ')
  const text = clean(
    target.getAttribute('aria-label') ||
      target.getAttribute('alt') ||
      target.getAttribute('title') ||
      target.dataset?.aiLabel ||
      direct,
  )
  return '元素 · ' + tag + (text ? ' · ' + text : '')
}

function businessDataFor(element, selected, control, form, graph) {
  if (!(selected instanceof Element) || privateNode(selected) || selected.querySelector(blocked)) return
  if (selected.querySelector('.el-form-item,td,.el-descriptions__content')) return
  const input = selected.matches('input,textarea,select')
    ? selected
    : element?.querySelector?.('input,textarea,select') || control?.querySelector?.('input,textarea,select')
  if (input && privateNode(input)) return
  if (graph) {
    const text = cleanBusiness(graph.innerText || graph.textContent)
    return text ? { kind: graph.matches('.lf-node') ? 'DECISION_NODE' : 'DECISION_EDGE', text } : undefined
  }
  const cell = selected.matches('td,th') ? selected : selected.closest('td,th')
  if (cell) {
    const row = cell.closest('tr')
    const index = cell.cellIndex
    const head = cell.closest('.el-table')?.querySelectorAll('.el-table__header th')?.[index]
    const column = cleanBusiness(head?.innerText || '')
    const value = cleanBusiness(cell.innerText)
    return {
      kind: 'TABLE_CELL',
      ...(column ? { column } : {}),
      ...(row?.sectionRowIndex >= 0 ? { row: row.sectionRowIndex + 1 } : {}),
      ...(value ? { value } : {}),
    }
  }
  if (input) {
    const value = cleanBusiness(input.value)
    const field = cleanBusiness(
      form?.querySelector('.el-form-item__label')?.textContent || input.getAttribute('aria-label') || input.placeholder,
    )
    if (field || value) return { kind: 'FIELD', ...(field ? { field } : {}), ...(value ? { value } : {}) }
  }
  const text = cleanBusiness(selected.innerText || selected.textContent)
  if (!text) return
  if (selected.matches('.dashboard-metric,.dashboard-chart-card'))
    return { kind: selected.matches('.dashboard-metric') ? 'METRIC' : 'CHART', text }
  return { kind: 'VISIBLE_TEXT', text }
}

function targetInfo(target, route) {
  if (!(target instanceof Element) || target.closest(blocked) || privateNode(target)) return
  const field = target.closest('.el-form-item,td,.el-descriptions__content')
  if (field && privateNode(field)) return
  const view = route.matched.at(-1)?.instances?.default
  const graph = target.closest('.lf-node,.lf-edge')
  const nearest = target.closest(controls)
  const control = nearest?.matches('input,textarea')
    ? nearest.closest('.el-input,.el-textarea,.el-select') || nearest
    : nearest
  const element =
    graph ||
    control ||
    target.closest(containers) ||
    target.closest(
      '.dashboard-metric,.dashboard-chart-card,.hint-title,[role=heading],.el-card__header,.el-statistic__head,.el-tabs__item,.el-button,.el-link,h4,h5,h6,[data-ai-label]',
    )
  const selected = element || target
  if (privateNode(selected)) return
  const form = element?.closest('.el-form-item')
  const label = clean(form?.querySelector('.el-form-item__label')?.textContent)
  const property = element?.closest('.flow-property')
  const owner = property ? view?.activeElement?.id : ''
  const ref = {
    page: route.name,
    objectId: String(route.params.id || ''),
    revision: String(view?.viewRevision?.id || ''),
    lockVersion: view?.viewRevision?.lockVersion,
    elementId: owner || '',
  }
  let title
  if (!element || element.querySelector(blocked)) {
    title = genericLabel(target)
  } else if (graph) {
    const info = graphInfo(graph, view)
    ref.elementId = info?.id || ''
    const kind = graph.matches('.lf-node') ? '节点' : '连线'
    title = kind + ' · ' + (info?.label || clean(graph.querySelector('title,text')?.textContent) || kind)
  } else if (element.matches('.dashboard-metric,.dashboard-chart-card')) {
    const metric = element.matches('.dashboard-metric')
    const heading = clean(element.querySelector(metric ? 'span' : 'header h3')?.textContent)
    if (!heading) title = genericLabel(target)
    // 指标只取卡片标题，图表不截取底层样本和鼠标提示中的业务内容。
    title ||= (metric ? '指标 · ' : '图表 · ') + heading
  } else if (element.matches('td,th,.el-descriptions__content')) {
    const row = element.closest('tr')
    const index = element.cellIndex
    const head = element.closest('.el-table')?.querySelectorAll('.el-table__header th')?.[index]
    const column = clean(
      head?.innerText ||
        (element.previousElementSibling?.matches('dt,th,.el-descriptions__label') &&
          element.previousElementSibling.innerText),
    )
    title = '表格 · ' + (column || (Number.isInteger(index) ? '第 ' + (index + 1) + ' 列' : '字段'))
    ref.row = row?.sectionRowIndex
    if (element.matches('td') && ref.row >= 0) title += ' · 第 ' + (ref.row + 1) + ' 行'
  } else if (element.matches('button,a,[role=button],[role=tab],.el-radio-button')) {
    const text = clean(element.innerText || element.getAttribute('aria-label') || element.title)
    if (!text) title = genericLabel(target)
    title ||= (element.matches('[role=tab]') ? '页签' : '操作') + ' · ' + text
  } else if (control || form) {
    const input = element.matches('input,textarea') ? element : element.querySelector('input,textarea')
    const operand = input?.placeholder?.includes('右操作数')
      ? '条件右操作数'
      : input?.placeholder?.includes('左操作数')
        ? '条件左操作数'
        : ''
    const tag =
      label ||
      operand ||
      clean(element.getAttribute('aria-label') || input?.placeholder || input?.getAttribute('aria-label'))
    if (!tag) title = genericLabel(target)
    const threshold =
      operand === '条件右操作数' &&
      /^-?\d{1,6}(\.\d{1,4})?$/.test(input.value) &&
      element.closest('.cond-builder')
    const name = property && ['节点名称', '分支标签'].includes(tag) && clean(input?.value)
    title ||= threshold ? '阈值 · ' + input.value : '字段 · ' + tag + (name ? ' · ' + name : '')
  } else {
    const text = clean(
      element.dataset.aiLabel || element.querySelector('.el-alert__title')?.textContent || element.innerText,
    )
    if (!text) title = genericLabel(target)
    title ||= '页面 · ' + text
  }
  ref.label = title
  const businessData = businessDataFor(element, selected, control, form, graph)
  const stable = businessData ? { ...ref, businessData } : ref
  stable.key = JSON.stringify(stable) + '|' + elementPath(target)
  return { element: target, selected, ref: stable }
}

function rectangle(a, b) {
  return {
    left: Math.min(a.x, b.x),
    top: Math.min(a.y, b.y),
    right: Math.max(a.x, b.x),
    bottom: Math.max(a.y, b.y),
  }
}
function inside(r, bounds) {
  return (
    r.width > 0 &&
    r.height > 0 &&
    r.left >= bounds.left &&
    r.right <= bounds.right &&
    r.top >= bounds.top &&
    r.bottom <= bounds.bottom
  )
}
function paint(box, r) {
  Object.assign(box.style, {
    left: r.left + 'px',
    top: r.top + 'px',
    width: r.right - r.left + 'px',
    height: r.bottom - r.top + 'px',
  })
}
function candidates() {
  const result = []
  const viewport = { left: 0, top: 0, right: innerWidth, bottom: innerHeight }
  // 敏感节点、助手自身及已隐藏子树不参加框选。
  const walk = document.createTreeWalker(document.body, NodeFilter.SHOW_ELEMENT, {
    acceptNode(el) {
      if (el.matches(blocked) || el.hidden || el.hasAttribute('inert')) return NodeFilter.FILTER_REJECT
      return NodeFilter.FILTER_ACCEPT
    },
  })
  for (let el = walk.nextNode(); el; el = walk.nextNode()) {
    const r = el.getBoundingClientRect()
    if (!inside(r, viewport)) continue
    if (el.checkVisibility && !el.checkVisibility({ opacityProperty: true, visibilityProperty: true })) continue
    const style = getComputedStyle(el)
    if (style.visibility !== 'visible' || style.opacity === '0') continue
    result.push({ el, r })
  }
  return result
}
function covered(list, area) {
  return list.filter(({ el, r }) => {
    if (!el.isConnected || !inside(r, area)) return false
    // 排除滚动容器外不可见的项及弹窗后面的业务控件。
    const at = document.elementFromPoint?.((r.left + r.right) / 2, (r.top + r.bottom) / 2)
    return !at || el.contains(at) || at.contains(el)
  })
}

export function installPicker(router, send) {
  const listener = new AbortController()
  const capture = { capture: true, signal: listener.signal }
  let withHtml = false
  let token,
    box,
    tip,
    marks,
    start,
    frame,
    swallow = false
  const stop = (e) => {
    e.preventDefault()
    e.stopImmediatePropagation()
  }
  function finish(type, payload) {
    const id = token
    token = null
    start = null
    cancelAnimationFrame(frame)
    frame = 0
    box.remove()
    tip.remove()
    marks.remove()
    document.documentElement.classList.remove('ts-choosing')
    send(type, { id, ...payload })
  }
  function cancel(navigation = false) {
    // 按住鼠标时 Esc 取消，浏览器仍可能在松开后派发一次业务点击。
    if (start) swallow = true
    if (token) finish('pick-cancel', { navigation })
  }
  function begin(id, html = false) {
    cancel()
    swallow = false
    token = id
    withHtml = html
    box = document.createElement('div')
    box.className = 'ts-pick-box'
    tip = document.createElement('div')
    tip.className = 'ts-pick-tip'
    marks = document.createElement('div')
    marks.className = 'ts-pick-marks'
    document.body.append(box, tip, marks)
    document.documentElement.classList.add('ts-choosing')
  }
  function hint(text, x, y) {
    tip.hidden = false
    tip.textContent = text
    tip.style.left = Math.max(4, Math.min(x + 13, innerWidth - tip.offsetWidth - 6)) + 'px'
    tip.style.top = Math.max(4, y + 54 < innerHeight ? y + 17 : y - tip.offsetHeight - 14) + 'px'
  }
  function drawArea() {
    frame = 0
    if (!start?.area || !token) return
    const group = covered(start.items, start.area)
    const fragment = document.createDocumentFragment()
    for (const { r } of group) {
      const mark = document.createElement('i')
      paint(mark, r)
      fragment.append(mark)
    }
    marks.replaceChildren(fragment)
    hint('已框选 ' + group.length + ' 个元素 · 松开鼠标引用', start.end.x, start.end.y)
  }
  function show(e) {
    if (!token) return
    const x = e.clientX,
      y = e.clientY
    if (start && e.pointerId === start.pointer) {
      stop(e)
      if (!start.area && Math.hypot(x - start.x, y - start.y) < 4) return
      start.items ||= candidates()
      start.end = { x, y }
      start.area = rectangle(start, start.end)
      box.hidden = false
      box.classList.add('is-range')
      paint(box, start.area)
      if (!frame) frame = requestAnimationFrame(drawArea)
      return
    }
    if (e.target.closest?.('[data-ai-picker-toolbar]')) return hide()
    const found = targetInfo(e.target, router.currentRoute.value)
    box.hidden = !found
    if (found) paint(box, (withHtml ? found.selected : found.element).getBoundingClientRect())
    hint(found?.ref.label || '此处不支持引用', x, y)
  }
  function hide() {
    if (!token) return
    box.hidden = true
    tip.hidden = true
    if (start) {
      swallow = true
      start = null
      box.classList.remove('is-range')
      marks.replaceChildren()
    }
  }
  function intercept(e) {
    if (e.type === 'pointerdown') swallow = false
    if (swallow && e.type === 'click') {
      swallow = false
      stop(e)
      return
    }
    if (!token) return
    if (!start && e.target.closest?.('[data-ai-picker-toolbar]')) return
    stop(e)
    if (e.type === 'pointerdown' && e.button === 0 && e.isPrimary !== false) {
      start = { x: e.clientX, y: e.clientY, pointer: e.pointerId }
      return
    }
    if (e.type === 'pointerup' && start && e.pointerId === start.pointer) {
      const drag = start
      start = null
      if (!drag.area && Math.hypot(e.clientX - drag.x, e.clientY - drag.y) < 4) return
      swallow = true
      const area = rectangle(drag, { x: e.clientX, y: e.clientY })
      const list = covered(drag.items || candidates(), area)
      const route = router.currentRoute.value
      const found = list.map(({ el }) => targetInfo(el, route)).filter(Boolean)
      const refs = withHtml ? selectionRefs(found, route) : found.map(({ ref, element }) => ({ ...ref, tag: element.localName }))
      if (refs.length) finish('picked', { refs, ref: refs[0] })
      else {
        box.hidden = true
        box.classList.remove('is-range')
        marks.replaceChildren()
        hint('没有完整框住的元素，请重新选择', e.clientX, e.clientY)
      }
      return
    }
    if (e.type !== 'click') return
    const found = targetInfo(e.target, router.currentRoute.value)
    if (!found) return show(e)
    const refs = withHtml ? selectionRefs([found], router.currentRoute.value) : [found.ref]
    if (!refs.length) return hint('此处不支持引用', e.clientX, e.clientY)
    finish('picked', { ref: refs[0], refs })
  }
  window.addEventListener('pointermove', show, capture)
  window.addEventListener('pointercancel', hide, capture)
  window.addEventListener('scroll', hide, capture)
  window.addEventListener('resize', hide, capture)
  // mouseleave 在捕获阶段也会经过 document，跨子元素拖动时不得终止选区。
  document.addEventListener(
    'mouseleave',
    (event) => {
      if (event.target === document && !event.relatedTarget) hide()
    },
    capture,
  )
  // 助手切换为 inert 时，原按钮可能在第一帧拖动中才失焦。仅在窗口失焦时取消框选。
  window.addEventListener('blur', hide, { signal: listener.signal })
  for (const name of [
    'pointerdown',
    'pointerup',
    'mousedown',
    'mouseup',
    'click',
    'dblclick',
    'auxclick',
    'contextmenu',
    'dragstart',
  ])
    window.addEventListener(name, intercept, capture)
  window.addEventListener(
    'keydown',
    (e) => {
      if (!token) return
      if (e.key === 'Escape') {
        stop(e)
        cancel()
      } else if (
        !e.target.closest?.('[data-ai-picker-toolbar]') &&
        !['Tab', 'Shift', 'PageDown', 'PageUp', 'ArrowDown', 'ArrowUp'].includes(e.key)
      )
        stop(e)
    },
    capture,
  )
  const unregister = router.beforeEach(() => {
    cancel(true)
  })
  return {
    begin,
    cancel,
    dispose() {
      cancel()
      listener.abort()
      unregister()
    },
  }
}
