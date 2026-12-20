window.__ModuleLoader__.load({
  id: 'dsh-tianshu-context',
  factory(require) {
    const React = require('react')
    const h = React.createElement
    const { useEffect, useState } = React
    const channel = 'tianshu-dsh-context'
    const pending = new Map()
    const themeStorageKey = 'tianshu:dsh-context:theme'
    const styleStorageKey = 'tianshu:dsh-context:style'
    const themes = {
      tianshu: {
        label: '天枢蓝',
        vars: {
          '--dsw-alias-brand-primary': '#3b5ccc',
          '--dsw-alias-state-business-primary': '#3b5ccc',
          '--dsw-alias-button-info-fill': '#3b5ccc',
          '--dsw-alias-button-info-hover': '#2f4bb0',
          '--dsw-alias-bg-base': '#f5f7fb',
          '--dsw-alias-bg-layer-1': '#ffffff',
          '--dsw-alias-bg-layer-2': '#eef2fb',
          '--dsw-alias-label-primary': '#17233d',
          '--dsw-alias-label-secondary': '#5d6b85',
          '--dsw-alias-border-l1': '#d9e1f0',
          '--dsw-alias-border-l2': '#c4d0e4',
          '--dsw-alias-interactive-bg': '#f6f8fc',
          '--dsw-alias-interactive-bg-hover': '#e8eefc',
          '--dsw-alias-interactive-bg-selected': '#dce6ff',
          '--dsw-alias-label-on-brand': '#ffffff',
          '--dsw-alias-font-family': 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
          '--dsw-alias-font-variation': 'normal',
        },
      },
      graphite: {
        label: '石墨灰',
        vars: {
          '--dsw-alias-brand-primary': '#475569',
          '--dsw-alias-state-business-primary': '#475569',
          '--dsw-alias-button-info-fill': '#475569',
          '--dsw-alias-button-info-hover': '#334155',
          '--dsw-alias-bg-base': '#f6f7f9',
          '--dsw-alias-bg-layer-1': '#ffffff',
          '--dsw-alias-bg-layer-2': '#eef0f3',
          '--dsw-alias-label-primary': '#1f2937',
          '--dsw-alias-label-secondary': '#64748b',
          '--dsw-alias-border-l1': '#d7dce4',
          '--dsw-alias-border-l2': '#c4cbd6',
          '--dsw-alias-interactive-bg': '#f6f7f9',
          '--dsw-alias-interactive-bg-hover': '#e8ebf0',
          '--dsw-alias-interactive-bg-selected': '#e2e8f0',
          '--dsw-alias-label-on-brand': '#ffffff',
          '--dsw-alias-font-family': 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
          '--dsw-alias-font-variation': 'normal',
        },
      },
      emerald: {
        label: '青绿色',
        vars: {
          '--dsw-alias-brand-primary': '#0f8a72',
          '--dsw-alias-state-business-primary': '#0f8a72',
          '--dsw-alias-button-info-fill': '#0f8a72',
          '--dsw-alias-button-info-hover': '#0b6b59',
          '--dsw-alias-bg-base': '#f3faf8',
          '--dsw-alias-bg-layer-1': '#ffffff',
          '--dsw-alias-bg-layer-2': '#e8f5f1',
          '--dsw-alias-label-primary': '#12342e',
          '--dsw-alias-label-secondary': '#55756d',
          '--dsw-alias-border-l1': '#cfe8e1',
          '--dsw-alias-border-l2': '#b7d8ce',
          '--dsw-alias-interactive-bg': '#f3faf8',
          '--dsw-alias-interactive-bg-hover': '#def1eb',
          '--dsw-alias-interactive-bg-selected': '#ccebe2',
          '--dsw-alias-label-on-brand': '#ffffff',
          '--dsw-alias-font-family': 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
          '--dsw-alias-font-variation': 'normal',
        },
      },
    }
    const themeKeys = Object.keys(themes.tianshu.vars)

    function applyTheme(name) {
      const theme = themes[name] || themes.tianshu
      for (const key of themeKeys) document.documentElement.style.removeProperty(key)
      for (const [key, value] of Object.entries(theme.vars)) document.documentElement.style.setProperty(key, value)
      document.documentElement.dataset.tianshuDshTheme = name in themes ? name : 'tianshu'
      try { localStorage.setItem(themeStorageKey, name in themes ? name : 'tianshu') } catch { /* 当前浏览器不允许持久化时仍保持本次会话。 */ }
      return name in themes ? name : 'tianshu'
    }

    function applyUiStyle(compact) {
      document.documentElement.classList.toggle('tianshu-dsh-compact', compact)
      try { localStorage.setItem(styleStorageKey, compact ? 'compact' : 'comfortable') } catch { /* 仅影响本次会话。 */ }
    }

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
      let theme = 'tianshu'
      let compact = false
      try {
        theme = localStorage.getItem(themeStorageKey) || theme
        compact = localStorage.getItem(styleStorageKey) === 'compact'
      } catch { /* 使用默认主题。 */ }
      applyTheme(theme)
      applyUiStyle(compact)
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
      new MutationObserver(hideFeedback).observe(document.body, { childList: true, subtree: true })
    }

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

    function ThemeDialog({ theme, compact, onTheme, onCompact, onClose }) {
      return h('div', {
        className: 'tianshu-context-dialog',
        role: 'dialog',
        'aria-label': '天枢助手外观设置',
        style: {
          position: 'fixed',
          zIndex: 1000,
          right: '16px',
          bottom: '72px',
          width: '300px',
          padding: '16px',
          border: '1px solid var(--dsw-alias-border-l1, #ddd)',
          borderRadius: '14px',
          color: 'var(--dsw-alias-label-primary, #17233d)',
          background: 'var(--dsw-alias-bg-layer-1, #fff)',
          boxShadow: '0 16px 48px rgb(0 0 0 / 20%)',
        },
      }, [
        h('div', { key: 'title', style: { display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '12px' } }, [
          h('strong', { key: 'label' }, '天枢 AI 外观与功能'),
          h('button', { key: 'close', type: 'button', 'aria-label': '关闭外观设置', onClick: onClose, style: { border: 0, background: 'transparent', cursor: 'pointer', color: 'inherit', fontSize: '18px' } }, '×'),
        ]),
        h('div', { key: 'themes', style: { display: 'grid', gridTemplateColumns: 'repeat(3, 1fr)', gap: '8px' } }, Object.entries(themes).map(([key, item]) => h('button', {
          key,
          type: 'button',
          'aria-pressed': theme === key,
          onClick: () => onTheme(key),
          style: { border: theme === key ? '2px solid var(--dsw-alias-brand-primary)' : '1px solid var(--dsw-alias-border-l1)', borderRadius: '8px', padding: '8px 4px', color: 'inherit', background: item.vars['--dsw-alias-bg-layer-2'], cursor: 'pointer', font: 'inherit' },
        }, item.label))),
        h('label', { key: 'compact', style: { display: 'flex', alignItems: 'center', gap: '8px', marginTop: '14px', cursor: 'pointer' } }, [
          h('input', { type: 'checkbox', checked: compact, onChange: (event) => onCompact(event.target.checked) }),
          h('span', '紧凑对话框和输入区'),
        ]),
        h('p', { key: 'hint', style: { margin: '12px 0 0', color: 'var(--dsw-alias-label-secondary)', lineHeight: '1.5' } }, '已隐藏左下角反馈入口，主题和样式只作用于当前 DSH Web 页面。'),
      ])
    }

    function TianshuContextControls({ sessionId, inputActions }) {
      const [busy, setBusy] = useState('')
      const [menu, setMenu] = useState(null)
      const [dialogOpen, setDialogOpen] = useState(false)
      const [theme, setTheme] = useState(() => {
        try { return localStorage.getItem(themeStorageKey) || 'tianshu' } catch { return 'tianshu' }
      })
      const [compact, setCompact] = useState(() => {
        try { return localStorage.getItem(styleStorageKey) === 'compact' } catch { return false }
      })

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

      function changeTheme(name) {
        setTheme(applyTheme(name))
      }

      function changeCompact(value) {
        setCompact(Boolean(value))
        applyUiStyle(Boolean(value))
      }

      return h('div', {
        style: { position: 'relative', display: 'flex', alignItems: 'center', gap: '4px' },
      }, [
        h(ContextButton, { label: '🎯 点选元素', title: '进入天枢页面点选或框选，并引用实际业务数据', disabled: Boolean(busy), onClick: pick }),
        h(ContextButton, { label: '🔗 引用页面', title: '选择当前或已打开的天枢业务页面', disabled: Boolean(busy), onClick: openPages }),
        h(ContextButton, { label: '🎨 天枢主题', title: '调整天枢 AI 配色、对话框和输入区样式', disabled: Boolean(busy), onClick: () => setDialogOpen(true) }),
        menu ? h(PageMenu, { pages: menu, onPick: choosePage, onClose: () => setMenu(null) }) : null,
        dialogOpen ? h(ThemeDialog, { theme, compact, onTheme: changeTheme, onCompact: changeCompact, onClose: () => setDialogOpen(false) }) : null,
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
