import { pageFragment, visibleFragment } from '@/assistant/picker'
import { retainQuote, pendingQuotes, clearQuote, referenceContext } from '@/assistant/nativeContext'

function referenced(name, view, context = { type: 'RULE', id: '7', revisionId: '90' }) {
  return referenceContext(context, {
    name, path: name === 'DecisionTree' ? '/designer/tree/7' : '/detail/7',
    matched: [{ instances: { default: view } }],
  })
}

test('页面引用取当前规则和真实修订，切换历史版本不带入旧地址或表单内容', () => {
  const page = { rule: { id: 7, projectId: '9223372036854775807', content: 'private' }, lifecycleRevisionId: 9 }
  const expected = { type: 'RULE', id: '7', projectId: '9223372036854775807' }
  expect(referenced('RuleDetail', page)).toEqual({ ...expected, revisionId: '9' })
  page.detailVersion = { group: 'VERSION', row: { id: 81 } }
  page.lifecycleRevisionId = 41
  expect(referenced('RuleDetail', page)).toEqual({ ...expected, versionId: '81', revisionId: '41' })
  page.lifecycleRevisionId = null
  expect(referenced('RuleDetail', page)).toEqual({ ...expected, versionId: '81' })
  page.loading = true
  expect(referenced('RuleDetail', page)).toEqual({ type: 'RULE', id: '7' })
  expect(referenced('RuleDetail', { ...page, loading: false, rule: { id: 2 } })).toEqual({ type: 'RULE', id: '7' })
  expect(referenced('RuleDetail', page, null)).toBeNull()
})

test('模型的历史版本、草稿和设计器的发布快照使用各自的标识', () => {
  const context = { type: 'MODEL', id: '7' }
  const page = { workspaceModel: { id: '7' }, workspaceDraft: { id: '11' } }
  expect(referenced('ModelDetail', page, context)).toEqual({ ...context, draftId: '11' })
  page.detailVersion = { group: 'REVISION', row: { id: '12' } }
  expect(referenced('ModelDetail', page, context)).toEqual({ ...context, draftId: '12' })
  page.detailVersion = { group: 'VERSION', row: { id: '55' } }
  expect(referenced('ModelDetail', page, context)).toEqual({ ...context, versionId: '55' })
  const designer = { definitionId: '7', viewRevision: { state: 'VERSION', sourceId: '13', id: 19 } }
  expect(referenced('DecisionTree', designer)).toEqual({ type: 'RULE', id: '7', versionId: '13' })
  designer.viewRevision = { state: 'DRAFT', id: 19 }
  expect(referenced('DecisionTree', designer)).toEqual({ type: 'RULE', id: '7', revisionId: '19' })
})

test('引用保留可见 HTML 标签和内容，忽略事件、链接、凭据、敏感列和隐藏子树', () => {
  const view = document.createElement('section')
  view.innerHTML = `
    <button class="create" title="新增" onclick="bad()">新建规则</button>
    <a href="?token=abc">详情</a>
    <input type="password" value="unseen">
    <div class="el-form-item"><label class="el-form-item__label">密钥</label><span>private</span></div>
    <table><thead><tr><th>口令</th></tr></thead><tbody><tr><td><span>blocked</span></td></tr></tbody></table>
    <p style="display:none">hidden</p><p data-sensitive>protected</p><p>读者 user@example.org</p>
  `
  const result = visibleFragment(view)
  expect(result.html).toContain('<button title="新增" class="create">新建规则</button>')
  expect(result.text).toContain('新建规则 详情')
  expect(JSON.stringify(result)).not.toMatch(/bad|onclick|token|unseen|private|blocked|hidden|protected|user@example/)
  expect(visibleFragment(view.querySelector('td span'))).toBeNull()
  expect(visibleFragment(view, 64).truncated).toBe(true)
})

test('跨页引用只返回给原身份的原面板，确认接收后不再重放', () => {
  const details = { requestId: 'r1', owner: 'user1:v3', sessionId: 'chat', panel: true }
  retainQuote(details, { quote: { text: '规则' } })
  expect(pendingQuotes('user1:v4', true)).toEqual([])
  expect(pendingQuotes('user1:v3', false)).toEqual([])
  clearQuote('r1', 'user2:v3')
  expect(pendingQuotes('user1:v3', true)[0].sessionId).toBe('chat')
  clearQuote('r1', 'user1:v3')
  expect(pendingQuotes('user1:v3', true)).toEqual([])
})

test('页面引用包含实际渲染的 HTML、匹配的 CSS 和 Vue 事件及业务方法，排除未选页面与凭据', () => {
  const sheet = document.createElement('style')
  sheet.textContent = '.ai-pick-submit { padding: 7px; color: red; } .unrelated-ctx { opacity: .4 }'
  const main = document.createElement('main')
  main.className = 'layout-main'
  main.innerHTML = '<button class="ai-pick-submit" style="width: 200px">提交</button><span data-sensitive>private</span>'
  const button = main.firstElementChild
  document.head.append(sheet)
  document.body.append(main)
  const component = {
    type: { name: 'MockRule', methods: { saveRule() { return 'saved' } } },
    render() { return 'rendered' },
    subTree: { el: button, props: { onClick() { return 'clicked' } } },
  }
  const route = { matched: [{ instances: { default: { $: component } } }] }
  try {
    const ref = pageFragment(main, route)
    expect(ref.html).toContain('width: 200px')
    expect(ref.html).not.toContain('private')
    expect(ref.css).toContain('.ai-pick-submit')
    expect(ref.css).toContain('padding: 7px')
    expect(ref.css).not.toContain('unrelated-ctx')
    expect(ref.javascript).toContain('onClick')
    expect(ref.javascript).toContain('clicked')
    expect(ref.javascript).toContain('saveRule')
    expect(ref.javascript).toContain('rendered')
    expect(ref).not.toHaveProperty('elements')
    expect(ref.truncated).toBe(false)
  } finally {
    main.remove()
    sheet.remove()
  }
})

test('超过旧的页面摘要长度也保留末尾元素，样式和事件中的秘密不出现在快照中', () => {
  const main = document.createElement('main')
  main.innerHTML = '<span>正文</span>'.repeat(1250) +
    '<button style="background-image: url(https://example.org/private)" onclick="send({apiKey: \'hidden-local-value\'})">最后一个操作</button>'
  const ref = pageFragment(main)
  expect(ref.html).toContain('最后一个操作')
  expect(ref.javascript).toContain('send(')
  expect(JSON.stringify(ref)).not.toMatch(/hidden-local-value|example\.org/)
})
