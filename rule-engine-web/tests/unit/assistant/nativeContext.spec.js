import { pageFragment, visibleFragment } from '@/assistant/picker'
import { retainQuote, pendingQuotes, clearQuote } from '@/assistant/nativeContext'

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
