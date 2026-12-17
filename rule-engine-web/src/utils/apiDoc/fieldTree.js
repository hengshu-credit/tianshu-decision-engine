import { escapeAttribute, escapeHtml } from './escape'

function displayExample(value) {
  if (value === undefined) return ''
  if (typeof value === 'string') return value
  return JSON.stringify(value)
}

export function buildFieldTreeRows(fields) {
  const roots = []
  const nodes = new Map()

  ;(fields || []).forEach(field => {
    // 开放接口用已解析的路径分组，不能再次按点切开 ["case.id"]，也不能把 [1] 和 ["1"] 合并。
    const parts = field.parts || String(field.path || '').split('.').filter(Boolean)
    let parent = null
    const segments = field.parts && !parts.length ? ['$'] : parts
    segments.forEach((part, depth) => {
      const name = typeof part === 'number' ? `[${part}]` : part
      const prefix = parts.slice(0, depth + 1)
      const id = field.parts ? JSON.stringify(prefix) : prefix.join('.')
      let node = nodes.get(id)
      if (!node) {
        node = {
          id,
          name,
          path: field.parts ? name : id,
          depth,
          parentId: parent ? parent.id : '',
          type: typeof parts[depth + 1] === 'number' ? 'ARRAY' : 'OBJECT',
          required: false,
          label: '',
          exampleValue: undefined,
          children: []
        }
        nodes.set(id, node)
        if (parent) parent.children.push(node)
        else roots.push(node)
      }
      if (field.parts && field.required) node.required = true
      if (depth === segments.length - 1) {
        node.path = field.path
        node.type = field.type || node.type
        if (!field.parts) node.required = Boolean(field.required)
        node.label = field.label || field.description || ''
        node.exampleValue = field.exampleValue
      }
      parent = node
    })
  })

  const rows = []
  function append(node) {
    rows.push({
      id: node.id,
      name: node.name,
      path: node.path,
      depth: node.depth,
      parentId: node.parentId,
      type: node.type,
      required: node.required,
      label: node.label,
      exampleValue: node.exampleValue,
      hasChildren: node.children.length > 0
    })
    node.children.forEach(append)
  }
  roots.forEach(append)
  return rows
}

export function renderFieldTreeRows(fields) {
  return renderRows(buildFieldTreeRows(fields))
}

export function renderRequiredCell(required) {
  return required ? '<td class="field-required">是</td>' : '<td>否</td>'
}

function renderRows(rows) {
  return rows.map(row => {
    const toggle = row.hasChildren
      ? `<button class="field-toggle" type="button" data-field-toggle="${escapeAttribute(row.id)}" aria-expanded="true" aria-label="折叠 ${escapeAttribute(row.name)}"><svg aria-hidden="true" viewBox="0 0 16 16"><path d="m4 6 4 4 4-4"/></svg></button>`
      : '<span class="field-toggle-placeholder" aria-hidden="true"></span>'
    return `<tr data-field-row="${escapeAttribute(row.id)}" data-parent-id="${escapeAttribute(row.parentId)}" style="--field-depth:${row.depth}">
      <td><div class="field-name">${toggle}<code title="${escapeAttribute(row.path)}">${escapeHtml(row.name)}</code></div></td>
      <td>${escapeHtml(row.type || 'OBJECT')}</td>
      ${renderRequiredCell(row.required)}
      <td>${escapeHtml(row.label || '—')}</td>
      <td><code>${escapeHtml(displayExample(row.exampleValue))}</code></td>
    </tr>`
  }).join('')
}

export function renderFieldTable(title, fields) {
  const rows = buildFieldTreeRows(fields)
  const toggle = rows.some(row => row.hasChildren)
    ? '<button type="button" data-field-all aria-expanded="true" title="单击父行可单独展开或折叠">全部折叠</button>'
    : ''
  return `<h3>${escapeHtml(title)}</h3><div class="table-wrap">
    <table class="field-tree" aria-label="${escapeAttribute(title)}">
      <thead><tr><th>字段名称${toggle}</th><th>类型</th><th>必填</th><th>说明</th><th>示例值</th></tr></thead>
      <tbody>${renderRows(rows) || '<tr><td colspan="5" class="muted">无字段</td></tr>'}</tbody>
    </table>
  </div>`
}

export function renderFieldTreeScript() {
  return `(function () {
  function toggleFields(button) {
    var table = button.closest('table');
    var all = table.querySelector('[data-field-all]');
    var expand = button.getAttribute('aria-expanded') !== 'true';
    var collapsed = new Set();
    // 父行始终先于子行。逐行传递隐藏状态，保留每个子树自己的开合选择。
    table.querySelectorAll('[data-field-row]').forEach(function (row) {
      var toggle = row.querySelector('[data-field-toggle]');
      if (toggle && (button === all || button === toggle)) {
        toggle.setAttribute('aria-expanded', String(expand));
        toggle.setAttribute('aria-label', (expand ? '折叠 ' : '展开 ') + row.querySelector('.field-name code').textContent);
      }
      row.hidden = collapsed.has(row.dataset.parentId);
      if (row.hidden || (toggle && toggle.getAttribute('aria-expanded') === 'false')) collapsed.add(row.dataset.fieldRow);
    });
    all.setAttribute('aria-expanded', String(!collapsed.size));
    all.textContent = collapsed.size ? '全部展开' : '全部折叠';
  }
  document.addEventListener('click', function (event) {
    var button = event.target.closest('[data-field-toggle]') || event.target.closest('[data-field-all]');
    if (button) return toggleFields(button);
    var row = event.target.closest('[data-field-row]');
    if (!row) return;
    var selection = window.getSelection();
    if (selection && !selection.isCollapsed && row.contains(selection.anchorNode)) return;
    var toggle = row.querySelector('[data-field-toggle]');
    if (toggle) toggleFields(toggle);
  });
}());`
}
