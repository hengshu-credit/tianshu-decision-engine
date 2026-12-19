import MarkdownIt from 'markdown-it'
import DOMPurify from 'dompurify'
import hljs from 'highlight.js/lib/common'
import katex from 'katex'
import 'katex/dist/katex.min.css'

const md = new MarkdownIt({ html: false, linkify: true, breaks: true })
const escape = md.utils.escapeHtml
const previewLanguages = new Set(['html', 'htm', 'svg', 'mermaid'])
const imageData = /^data:image\/(?:png|jpe?g|gif|webp);base64,[a-z0-9+/]+=*$/i
const languageOf = (token) => token.info.trim().split(/\s+/)[0].toLowerCase()

function formula(text, block) {
  return '<span class="ts-formula" data-display="' + block + '">' + escape(text) + '</span>'
}

// 在 Markdown 转义与强调规则之前识别 TeX，代码块及行内代码仍由 Markdown 解析器处理。
md.inline.ruler.before('escape', 'tianshu-math', (state, silent) => {
  const { src, pos } = state
  if (src[pos] !== '$' && src[pos] !== '\\') return false
  const pair = src.slice(pos, pos + 2)
  const close =
    pair === '\\(' ? '\\)' : pair === '\\[' ? '\\]' : pair === '$$' ? '$$' : src[pos] === '$' ? '$' : ''
  if (!close) return false
  const start = pos + close.length
  if (close === '$' && /\s/.test(src[start])) return false
  let end = src.indexOf(close, start)
  while (end !== -1 && src[end - 1] === '\\') end = src.indexOf(close, end + close.length)
  if (end <= start || end + close.length > state.posMax) return false
  if (
    close === '$' &&
    (/\s/.test(src[end - 1]) || /\d/.test(src[end + 1]) || src.slice(start, end).includes('\n'))
  )
    return false
  if (!silent) {
    const token = state.push('tianshu_formula', '', 0)
    token.content = src.slice(start, end)
    token.block = close === '$$' || close === '\\]'
  }
  state.pos = end + close.length
  return true
})
md.renderer.rules.tianshu_formula = (tokens, index) => formula(tokens[index].content, tokens[index].block)
md.renderer.rules.link_open = (tokens, index) => {
  const href = tokens[index].attrGet('href') || ''
  return /^(https?:\/\/|mailto:)/i.test(href)
    ? '<a href="' + escape(href) + '" target="_blank" rel="noreferrer noopener">'
    : '<a>'
}
md.renderer.rules.image = (tokens, index) => {
  const token = tokens[index]
  const src = token.attrGet('src') || ''
  const alt = escape(token.content || '图片')
  if (imageData.test(src)) return '<img loading="lazy" alt="' + alt + '" src="' + src + '">'
  // 禁止回答一出现就把用户的网络信息发送到任意图片地址。
  if (/^https:\/\//i.test(src)) {
    try {
      const url = new URL(src)
      if (!url.username && !url.password)
        return (
          '<button type="button" data-image="' +
          escape(url.href) +
          '">加载图片 · ' +
          alt +
          '（' +
          escape(url.host) +
          '）</button>'
        )
    } catch {
      /* 无效地址使用替代文字 */
    }
  }
  return '［图片 · ' + alt + '］'
}

function code(text, language) {
  const lang = /^[\w.+-]{1,32}$/.test(language) ? language : ''
  const highlighted =
    lang && text.length < 50000 && hljs.getLanguage(lang)
      ? hljs.highlight(text, { language: lang, ignoreIllegals: true }).value
      : escape(text)
  return (
    '<div class="ts-code"><div><b>' +
    escape(lang || '文本') +
    '</b><button type="button" data-copy>复制代码</button></div><pre><code>' +
    highlighted +
    '</code></pre></div>'
  )
}
md.renderer.rules.fence = (tokens, index) => {
  const lang = languageOf(tokens[index])
  const content = tokens[index].content
  return ['math', 'tex', 'latex'].includes(lang) ? formula(content, true) : code(content, lang)
}
md.renderer.rules.code_block = (tokens, index) => code(tokens[index].content, '')
md.renderer.rules.table_open = () => '<div class="ts-table"><table>'
md.renderer.rules.table_close = () => '</table></div>'

function renderTokens(tokens, env) {
  const html = md.renderer.render(tokens, md.options, env)
  const el = document.createElement('div')
  el.innerHTML = DOMPurify.sanitize(html, {
    USE_PROFILES: { html: true },
    ADD_ATTR: ['target'],
    FORBID_TAGS: ['form', 'style', 'script', 'iframe', 'object', 'embed'],
    FORBID_ATTR: ['style', 'srcset'],
  })
  for (const formula of el.querySelectorAll('.ts-formula')) {
    const source = formula.textContent
    try {
      if (source.length > 6000) continue
      katex.render(source, formula, {
        displayMode: formula.dataset.display === 'true',
        throwOnError: true,
        trust: false,
        strict: 'ignore',
        maxExpand: 500,
        maxSize: 12,
      })
    } catch {
      formula.textContent = source
      formula.title = '公式无法解析，已展示源码'
    }
  }
  for (const li of el.querySelectorAll('li')) {
    const first = li.firstChild
    if (first?.nodeType !== 3 || !/^\[[ xX]\]\s/.test(first.textContent)) continue
    const checkbox = document.createElement('input')
    checkbox.type = 'checkbox'
    checkbox.disabled = true
    checkbox.defaultChecked = first.textContent[1] !== ' '
    first.textContent = first.textContent.slice(3)
    li.prepend(checkbox)
  }
  return el.innerHTML
}

function normalizeMarkdownEmphasis(text) {
  let fence = ''
  return text
    .split('\n')
    .map((line) => {
      const fenceMatch = /^\s*(`{3,}|~{3,})/.exec(line)
      if (fenceMatch) {
        const marker = fenceMatch[1][0]
        if (!fence) fence = marker
        else if (fence === marker) fence = ''
        return line
      }
      if (fence) return line
      const segments = line.split(/(`+[^`]*`+)/g)
      return segments
        .map((segment, index) => {
          if (index % 2) return segment
          return segment
            .replace(/\*\*([\p{L}\p{N}\u3400-\u9fff][^*\n]*?)\s+\*\*(?=\S)/gu, '**$1** ')
            .replace(/\*\*([\p{L}\p{N}\u3400-\u9fff][^*\n]*?)\s+\*\*(?!\S)/gu, '**$1**')
            .replace(/\*\*\s+([\p{L}\p{N}\u3400-\u9fff][^*\n]*?)\*\*(?=\S)/gu, '**$1** ')
            .replace(/\*\*\s+([\p{L}\p{N}\u3400-\u9fff][^*\n]*?)\*\*(?!\S)/gu, '**$1**')
            .replace(/\*\*(\S[^*\n]*?)\*\*(?=[\p{L}\p{N}\u3400-\u9fff])/gu, '**$1** ')
            .replace(/__([\p{L}\p{N}\u3400-\u9fff][^_\n]*?)\s+__(?=\S)/gu, '__$1__ ')
            .replace(/__([\p{L}\p{N}\u3400-\u9fff][^_\n]*?)\s+__(?!\S)/gu, '__$1__')
            .replace(/__\s+([\p{L}\p{N}\u3400-\u9fff][^_\n]*?)__(?=\S)/gu, '__$1__ ')
            .replace(/__\s+([\p{L}\p{N}\u3400-\u9fff][^_\n]*?)__(?!\S)/gu, '__$1__')
            .replace(/__(\S[^_\n]*?)__(?=[\p{L}\p{N}\u3400-\u9fff])/gu, '__$1__ ')
        })
        .join('')
    })
    .join('\n')
}

export function renderReply(content) {
  const text = normalizeMarkdownEmphasis(content.trim())
  if (/^(<!doctype\s+html|<html\b|<(?:body|section|article|main|div|table|style|head|img)\b)/i.test(text))
    return [{ type: 'html', text }]
  if (/^<svg\b/i.test(text)) return [{ type: 'svg', text }]
  if (imageData.test(text)) return [{ type: 'image', text }]
  const env = {}
  const tokens = md.parse(text, env)
  const result = []
  let start = 0
  function flush(end) {
    if (end > start) result.push({ type: 'markdown', html: renderTokens(tokens.slice(start, end), env) })
  }
  tokens.forEach((token, index) => {
    if (token.type !== 'fence' || token.level || !previewLanguages.has(languageOf(token))) return
    flush(index)
    result.push({ type: languageOf(token), text: token.content })
    start = index + 1
  })
  flush(tokens.length)
  return result
}

// 预览域与天枢页面隔离，即使 HTML 包含链接、刷新指令和样式，也不能跳转、执行脚本或访问网络。
export function pageDocument(text) {
  const body = DOMPurify.sanitize(text, {
    WHOLE_DOCUMENT: true,
    USE_PROFILES: { html: true, svg: true },
    FORBID_TAGS: [
      'script',
      'iframe',
      'object',
      'embed',
      'form',
      'base',
      'link',
      'meta',
      'foreignObject',
      'animate',
      'set',
    ],
    FORBID_ATTR: ['href', 'xlink:href', 'srcset', 'action', 'formaction', 'srcdoc', 'target'],
  })
  return (
    '<!doctype html><meta http-equiv="Content-Security-Policy" content="default-src \u0027none\u0027; style-src \u0027unsafe-inline\u0027; img-src data:; base-uri \u0027none\u0027; form-action \u0027none\u0027">' +
    '<meta name="referrer" content="no-referrer"><style>:root{color-scheme:light dark}body{font:14px/1.6 system-ui;overflow-wrap:anywhere}img,svg{max-width:100%;height:auto}svg text:not([fill]){fill:currentColor}</style>' +
    body
  )
}
