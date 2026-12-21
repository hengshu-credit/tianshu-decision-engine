import { visibleFragment } from '@/assistant/picker'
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
