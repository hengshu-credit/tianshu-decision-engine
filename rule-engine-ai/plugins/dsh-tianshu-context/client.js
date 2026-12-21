window.__ModuleLoader__.load({
  id: 'dsh-tianshu-context',
  factory(require) {
    const React = require('react')
    const h = React.createElement
    const { useEffect, useState } = React
    const channel = 'tianshu-dsh-context'
    const pending = new Map()
    const themeKeys = [
      '--dsw-alias-brand-primary', '--dsw-alias-state-business-primary',
      '--dsw-alias-button-info-fill', '--dsw-alias-button-info-hover',
      '--dsw-alias-bg-base', '--dsw-alias-bg-layer-1', '--dsw-alias-bg-layer-2',
      '--dsw-alias-label-primary', '--dsw-alias-label-secondary',
      '--dsw-alias-border-l1', '--dsw-alias-border-l2',
      '--dsw-alias-interactive-bg', '--dsw-alias-interactive-bg-hover',
      '--dsw-alias-interactive-bg-selected', '--dsw-alias-label-on-brand',
      '--dsw-alias-font-family', '--dsw-alias-font-variation',
    ]

    function applyThemeSnapshot(snapshot) {
      const vars = snapshot?.vars
      if (!vars || typeof vars !== 'object') return
      for (const key of themeKeys) {
        const value = String(vars[key] || '').trim()
        if (value) document.documentElement.style.setProperty(key, value)
      }
      const dark = snapshot.colorScheme === 'dark'
      document.documentElement.classList.toggle('tianshu-dsh-dark', dark)
      document.documentElement.dataset.tianshuDshTheme = 'tianshu'
    }

    function installUiCustomization() {
      const style = document.createElement('style')
      style.id = 'tianshu-dsh-context-style'
      style.textContent = `
        html.tianshu-dsh-context [aria-label*="反馈"],
        html.tianshu-dsh-context [aria-label*="feedback" i],
        html.tianshu-dsh-context [title*="反馈"],
        html.tianshu-dsh-context [title*="feedback" i],
        html.tianshu-dsh-context [data-testid*="feedback" i] { display: none !important; }
        html.tianshu-dsh-context [data-composer-card] { border-color: var(--dsw-alias-border-l1) !important; }
        html.tianshu-dsh-context .tianshu-context-dialog { font-size: 13px; }
        html.tianshu-dsh-compact { --dsh-composer-card-max-width: 880px; --dsh-composer-text-max-height: 180px; }
        html.tianshu-dsh-context { font-family: var(--dsw-alias-font-family, system-ui, sans-serif); }
        html.tianshu-dsh-context.tianshu-dsh-dark { color-scheme: dark; }
        html.tianshu-dsh-context:not(.tianshu-dsh-dark) { color-scheme: light; }
        html.tianshu-dsh-context :where(
          select, option, [role='listbox'], [role='menu'], [role='option'], [role='menuitem'],
          [data-u-comp*='select' i], [data-u-comp*='option' i], [class*='-select'],
          [class*='-option'], [class*='-menu-item'], [class*='dropdown-item']
        ) {
          font-family: var(--dsw-alias-font-family, system-ui, sans-serif) !important;
          font-variation-settings: var(--dsw-alias-font-variation, normal) !important;
        }
        html.tianshu-dsh-context :where(
          select, [role='listbox'], [role='menu'], [data-u-comp*='select' i],
          [class*='dropdown-menu'], [class*='select-menu']
        ) {
          color: var(--dsw-alias-label-primary) !important;
          background-color: var(--dsw-alias-bg-layer-1) !important;
          border-color: var(--dsw-alias-border-l1) !important;
        }
        html.tianshu-dsh-context :where(option, [role='option'], [role='menuitem'], [data-u-comp*='option' i], [class*='-option'], [class*='-menu-item'], [class*='dropdown-item']) {
          color: var(--dsw-alias-label-primary) !important;
          background-color: transparent !important;
        }
        html.tianshu-dsh-context :where(
          option:checked, [role='option'][aria-selected='true'], [role='option'][data-state='checked'],
          [role='menuitem'][aria-checked='true'], [data-u-comp*='option' i][data-selected='true'],
          [class*='-option'].is-selected, [class*='-option'].selected,
          [class*='-option'][aria-selected='true'], [class*='dropdown-item'].active
        ) {
          color: var(--dsw-alias-label-on-brand) !important;
          background-color: var(--dsw-alias-brand-primary) !important;
        }
        html.tianshu-dsh-context :where(
          option:hover, [role='option']:hover, [role='option'][data-highlighted='true'],
          [role='menuitem']:hover, [data-u-comp*='option' i][data-highlighted='true'],
          [class*='-option']:hover, [class*='-menu-item']:hover, [class*='dropdown-item']:hover
        ) {
          color: var(--dsw-alias-label-primary) !important;
          background-color: var(--dsw-alias-interactive-bg-hover) !important;
        }
        html.tianshu-dsh-context .tianshu-dsh-send {
          width: 40px !important;
          min-width: 40px !important;
          height: 40px !important;
          min-height: 40px !important;
          padding: 0 !important;
          border-radius: 50% !important;
          display: inline-flex !important;
          align-items: center !important;
          justify-content: center !important;
          font-size: 0 !important;
          line-height: 0 !important;
        }
        html.tianshu-dsh-context .tianshu-dsh-send::before {
          content: '➤';
          display: block;
          color: currentColor;
          font-size: 20px;
          line-height: 1;
          transform: rotate(-35deg) translate(-1px, 1px);
        }
        html.tianshu-dsh-context .tianshu-dsh-send:disabled::before,
        html.tianshu-dsh-context .tianshu-dsh-send[aria-busy='true']::before {
          opacity: .65;
        }
      `
      document.head.append(style)
      document.documentElement.classList.add('tianshu-dsh-context')
      const hideFeedback = () => {
        document.querySelectorAll('button,[role="button"]').forEach((element) => {
          const text = [element.getAttribute('aria-label'), element.getAttribute('title'), element.textContent]
            .filter(Boolean).join(' ')
          if (/反馈|feedback/i.test(text)) element.style.setProperty('display', 'none', 'important')
        })
      }
      hideFeedback()
      const markSendButtons = () => {
        document.querySelectorAll('button,[role="button"]').forEach((element) => {
          const label = [element.getAttribute('aria-label'), element.getAttribute('title'), element.textContent]
            .filter(Boolean).join(' ').replace(/\s+/g, ' ').trim()
          if (/^(发送|发送消息|提交|send(?: message)?|submit)(?:\s|$)/i.test(label)) {
            element.classList.add('tianshu-dsh-send')
          }
        })
      }
      const refreshUi = () => {
        hideFeedback()
        markSendButtons()
      }
      refreshUi()
      new MutationObserver(refreshUi).observe(document.body, { childList: true, subtree: true })
    }

    function requestHost(type, sessionId, payload = {}) {
      const requestId = crypto.randomUUID()
      return new Promise((resolve) => {
        pending.set(requestId, resolve)
        window.parent.postMessage({ channel, type, requestId, sessionId, ...payload }, '*')
        window.setTimeout(() => {
          const callback = pending.get(requestId)
          if (!callback) return
          pending.delete(requestId)
          callback({ ok: false, error: '天枢页面响应超时，请确认业务页面仍在打开。' })
        }, 30_000)
      })
    }

    window.addEventListener('message', (event) => {
      if (event.source !== window.parent) return
      const message = event.data
      if (!message || message.channel !== channel) return
      if (message.type === 'theme-sync') {
        applyThemeSnapshot(message.theme)
        return
      }
      if (typeof message.requestId !== 'string') return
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
        installUiCustomization()
        ctx.slots.inject('conversation.input.left', () => ctx.slots.register({
          name: 'conversation.input.left',
          id: 'dsh-tianshu-context',
          order: 30,
        }, TianshuContextControls))
      },
    }
  },
})
