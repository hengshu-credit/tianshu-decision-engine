import { renderReply, pageDocument } from '@/assistant/reply'
import { groupModels, effortFor, orderedEfforts, matchingModels } from '@/assistant/modelOptions.mjs'

function render(text) {
  const container = document.createElement('div')
  container.innerHTML = renderReply(text)
    .map((part) => part.html || '')
    .join('')
  return container
}

test('表格、引用、任务、公式与高亮代码可共存，代码内美元符保留', () => {
  const el = render(
    [
      '### 样例',
      '> **条件**',
      '',
      '- [x] 已检查',
      '',
      '| 分数 | 结论 |',
      '|---|---|',
      '|487|拒绝|',
      '',
      '行内 $x^2$ 和 \\(a+b\\)',
      '',
      '$$\\frac{1}{4}$$',
      '',
      '\\[P=0.25\\]',
      '',
      '```sql',
      'SELECT 1 AS cost;',
      '```',
      '',
      '`$x$`',
    ].join('\n'),
  )
  expect(el.querySelector('h3').textContent).toBe('样例')
  expect(el.querySelector('blockquote strong').textContent).toBe('条件')
  expect(el.querySelector('input[type=checkbox]').checked).toBe(true)
  expect(el.querySelector('tbody tr').textContent).toContain('拒绝')
  expect(el.querySelectorAll('.katex')).toHaveLength(4)
  expect(el.querySelectorAll('.katex-display')).toHaveLength(2)
  expect(el.querySelector('.hljs-keyword').textContent).toBe('SELECT')
  expect(el.querySelector('p code').textContent).toBe('$x$')
})

test('链接与图片不执行脚本，不自动向外部站点加载图片', () => {
  const el = render(
    '[资料](https://example.org/a) ![样图](https://images.example.org/a.jpg) [不可用](javascript:alert) <script>alert(1)</script>',
  )
  expect(el.querySelectorAll('a')).toHaveLength(1)
  expect(el.querySelector('a').getAttribute('rel')).toContain('noreferrer')
  expect(el.querySelector('img,script,iframe')).toBeNull()
  expect(el.querySelector('button[data-image]').textContent).toContain('images.example.org')
  const preview = pageDocument(
    '<style>h1{color:blue}</style><h1 onclick="alert(1)">示例</h1><script>alert(1)</script><iframe src="https://bad.example.org"></iframe><meta http-equiv="refresh" content="0">',
  )
  expect(preview).toContain('示例')
  expect(preview).toContain("default-src 'none'")
  expect(preview).not.toMatch(/alert|<iframe|refresh|onclick/i)
})

test('网页与 Mermaid 块独立分段，保留前后的 Markdown', () => {
  const parts = renderReply(
    '前文\n\n```html\n<div>静态页</div>\n```\n\n```mermaid\nflowchart LR\n A-->B\n```\n后文',
  )
  expect(parts.map((p) => p.type)).toEqual(['markdown', 'html', 'mermaid', 'markdown'])
  expect(renderReply('<!doctype html><html></html>')[0].type).toBe('html')
  expect(renderReply('<svg viewBox="0 0 10 10"></svg>')[0].type).toBe('svg')
})

test('兼容强调标记闭合前的多余空格，同时保护代码内容', () => {
  const el = render(
    '- **示例 3： **分别传数值 `12` 和字符串 `"12"`\n\n**相邻**文字\n\n**有记录且统计为零 **、** 没有信用记录**和**查询失败**同时记录。\n\n**验证方式： **同时记录原始输入。\n\n`**代码里的标记 **`\n\n```text\n**代码块里的标记 **\n```',
  )
  expect(el.querySelector('li strong').textContent).toBe('示例 3：')
  expect([...el.querySelectorAll('strong')].map((node) => node.textContent)).toEqual([
    '示例 3：',
    '相邻',
    '有记录且统计为零',
    '没有信用记录',
    '查询失败',
    '验证方式：',
  ])
  expect(el.querySelector('li code').textContent).toBe('12')
  expect([...el.querySelectorAll('code')].find((node) => node.textContent.includes('代码里的标记')).textContent).toBe(
    '**代码里的标记 **',
  )
  expect(el.querySelector('pre code').textContent).toBe('**代码块里的标记 **\n')
})

test('按供应商分组保留同名模型身份，强度仅使用本连接支持的档位', () => {
  const rows = [
    { name: 'flash', key: 'one', provider: '甲', efforts: ['low', 'high'], defaultEffort: 'low' },
    { name: 'flash', key: 'two', provider: '乙', efforts: [] },
    { name: 'pro', key: 'three', provider: '甲', efforts: ['high'] },
  ]
  expect(groupModels(rows).map((g) => g.items.map((m) => m.key))).toEqual([['one', 'three'], ['two']])
  expect(effortFor(rows[0], 'max')).toBe('low')
  expect(effortFor(rows[1], 'low')).toBe('')
})

test('思考档位按强度递增，仅展示支持项，不影响原始默认值和会话选择', () => {
  const efforts = Object.freeze(['xhigh', 'medium', 'high', 'low', 'off'])
  expect(orderedEfforts(efforts)).toEqual(['off', 'low', 'medium', 'high', 'xhigh'])
  expect(orderedEfforts(['max', 'minimal', 'off', 'low', 'low'])).toEqual(['off', 'minimal', 'low', 'max'])
  expect(orderedEfforts()).toEqual([])
  expect(effortFor({ efforts })).toBe('xhigh')
  expect(effortFor({ efforts, defaultEffort: 'high' }, 'low')).toBe('low')
})

test('模型搜索忽略大小写和常用分隔符，支持多关键词，精确 ID 优先且保留原值', () => {
  const names = ['team/GPT-4o-Mini', 'gpt-4o-audio', 'gpt-4o', 'custom.v2:large']
  expect(matchingModels(names, '  ')).toEqual(names)
  expect(matchingModels(names, 'GPT-4O')).toEqual(['gpt-4o', 'gpt-4o-audio', 'team/GPT-4o-Mini'])
  expect(matchingModels(names, 'mini  GPT')).toEqual(['team/GPT-4o-Mini'])
  expect(matchingModels(names, '4oMi')).toEqual(['team/GPT-4o-Mini'])
  expect(matchingModels(names, 'V2 la')).toEqual(['custom.v2:large'])
  expect(matchingModels(names, '/')).toEqual(['team/GPT-4o-Mini'])
  expect(matchingModels(['gpt4o', 'gpt-4o', 'GPT-4o'], 'GPT-4o')).toEqual(['GPT-4o', 'gpt-4o', 'gpt4o'])
  expect(matchingModels(names, 'not-found')).toEqual([])
})
