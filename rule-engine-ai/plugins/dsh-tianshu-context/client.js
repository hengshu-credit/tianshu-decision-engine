window.__ModuleLoader__.load({
  id: 'dsh-tianshu-context',
  factory(require) {
    const React = require('react')
    const h = React.createElement
    const { useEffect, useState } = React
    const channel = 'tianshu-dsh-context'
    const pending = new Map()

    function requestHost(type, sessionId, payload = {}) {
      const requestId = crypto.randomUUID()
      return new Promise((resolve) => {
        pending.set(requestId, resolve)
        window.parent.postMessage({ channel, type, requestId, sessionId, ...payload }, window.location.origin)
        window.setTimeout(() => {
          const callback = pending.get(requestId)
          if (!callback) return
          pending.delete(requestId)
          callback({ ok: false, error: '天枢页面响应超时，请确认业务页面仍在打开。' })
        }, 30_000)
      })
    }

    window.addEventListener('message', (event) => {
      if (event.source !== window.parent || event.origin !== window.location.origin) return
      const message = event.data
      if (!message || message.channel !== channel || typeof message.requestId !== 'string') return
      const callback = pending.get(message.requestId)
      if (!callback) return
      pending.delete(message.requestId)
      callback(message)
    })

    function notice(inputActions, text, level = 'info') {
      inputActions?.notify?.(level, text)
    }

    function ContextButton({ label, title, onClick, disabled }) {
      return h('button', {
        type: 'button',
        title,
        'aria-label': label,
        disabled,
        onClick,
        style: {
          border: '0',
          borderRadius: '999px',
          padding: '6px 10px',
          color: 'var(--dsw-alias-label-primary, inherit)',
          background: 'var(--dsw-alias-interactive-bg, transparent)',
          cursor: disabled ? 'wait' : 'pointer',
          font: 'inherit',
          lineHeight: '20px',
          whiteSpace: 'nowrap',
        },
      }, label)
    }

    function PageMenu({ pages, onPick, onClose }) {
      return h('div', {
        role: 'menu',
        'aria-label': '选择天枢页面',
        style: {
          position: 'absolute',
          zIndex: 20,
          bottom: 'calc(100% + 8px)',
          left: 0,
          width: '280px',
          maxHeight: '260px',
          overflow: 'auto',
          padding: '8px',
          border: '1px solid var(--dsw-alias-border-l2, #ddd)',
          borderRadius: '10px',
          background: 'var(--dsw-alias-bg-elevated, #fff)',
          boxShadow: '0 8px 24px rgb(0 0 0 / 16%)',
        },
      }, [
        ...pages.map((page) => h('button', {
          key: page.fullPath,
          type: 'button',
          role: 'menuitem',
          onClick: () => onPick(page),
          style: {
            display: 'block',
            width: '100%',
            border: 0,
            borderRadius: '7px',
            padding: '8px 10px',
            color: 'inherit',
            background: page.current ? 'var(--dsw-alias-interactive-bg-hover, #f2f4f7)' : 'transparent',
            cursor: 'pointer',
            font: 'inherit',
            textAlign: 'left',
          },
        }, page.title + (page.current ? ' · 当前' : ''))),
        h('button', {
          key: 'close',
          type: 'button',
          role: 'menuitem',
          onClick: onClose,
          style: {
            display: 'block',
            width: '100%',
            border: 0,
            borderTop: '1px solid var(--dsw-alias-border-l2, #eee)',
            marginTop: '4px',
            padding: '8px 10px',
            color: 'var(--dsw-alias-label-secondary, #666)',
            background: 'transparent',
            cursor: 'pointer',
            font: 'inherit',
            textAlign: 'left',
          },
        }, '取消'),
      ])
    }

    function TianshuContextControls({ sessionId, inputActions }) {
      const [busy, setBusy] = useState('')
      const [menu, setMenu] = useState(null)
      useEffect(() => () => setMenu(null), [])

      async function pick() {
        if (busy) return
        setBusy('pick')
        const result = await requestHost('begin-pick', sessionId)
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法进入天枢页面点选模式', 'error')
        if (result.quote?.text && !inputActions.insertQuote(result.quote.text, result.quote.summary))
          notice(inputActions, '当前对话正在发送，不能加入新的页面引用。', 'error')
      }

      async function openPages() {
        if (busy) return
        setBusy('pages')
        const result = await requestHost('list-pages', sessionId)
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法读取天枢页面列表', 'error')
        setMenu(Array.isArray(result.pages) ? result.pages : [])
      }

      async function choosePage(page) {
        setMenu(null)
        setBusy('page')
        const result = await requestHost('reference-page', sessionId, { fullPath: page.fullPath })
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法引用天枢页面', 'error')
        if (result.quote?.text && !inputActions.insertQuote(result.quote.text, result.quote.summary))
          notice(inputActions, '当前对话正在发送，不能加入新的页面引用。', 'error')
      }

      return h('div', {
        style: { position: 'relative', display: 'flex', alignItems: 'center', gap: '4px' },
      }, [
        h(ContextButton, { label: '🎯 点选元素', title: '进入天枢页面点选或框选，并引用实际业务数据', disabled: Boolean(busy), onClick: pick }),
        h(ContextButton, { label: '🔗 引用页面', title: '选择当前或已打开的天枢业务页面', disabled: Boolean(busy), onClick: openPages }),
        menu ? h(PageMenu, { pages: menu, onPick: choosePage, onClose: () => setMenu(null) }) : null,
      ])
    }

    return {
      inject: ['slots'],
      apply(ctx) {
        ctx.slots.inject('conversation.input.left', () => ctx.slots.register({
          name: 'conversation.input.left',
          id: 'dsh-tianshu-context',
          order: 30,
        }, TianshuContextControls))
      },
    }
  },
})
