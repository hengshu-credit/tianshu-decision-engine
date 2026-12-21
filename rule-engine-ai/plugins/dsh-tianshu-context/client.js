window.__ModuleLoader__.load({
  id: 'dsh-tianshu-context',
  factory(require) {
    const React = require('react')
    const ReactDOM = (() => {
      try { return require('react-dom') } catch { return null }
    })()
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
        html.tianshu-dsh-context,
        html.tianshu-dsh-context body,
        html.tianshu-dsh-context body * {
          font-family: var(--dsw-alias-font-family, system-ui, sans-serif) !important;
          font-variation-settings: var(--dsw-alias-font-variation, normal) !important;
        }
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
          content: '';
          display: block;
          width: 19px;
          height: 19px;
          background: currentColor;
          -webkit-mask: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 20 20'%3E%3Cpath fill='black' d='M1.3 5.2 10.4 9.5 1.3 14.8l2.1-4.6L9 10 3.4 9.8z'/%3E%3Cpath d='M14.2 17V3.2M10.8 6.6l3.4-3.4 3.4 3.4' fill='none' stroke='black' stroke-width='1.7' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E") center / contain no-repeat;
          mask: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 20 20'%3E%3Cpath fill='black' d='M1.3 5.2 10.4 9.5 1.3 14.8l2.1-4.6L9 10 3.4 9.8z'/%3E%3Cpath d='M14.2 17V3.2M10.8 6.6l3.4-3.4 3.4 3.4' fill='none' stroke='black' stroke-width='1.7' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E") center / contain no-repeat;
        }
        html.tianshu-dsh-context .tianshu-dsh-send:disabled::before,
        html.tianshu-dsh-context .tianshu-dsh-send[aria-busy='true']::before {
          opacity: .65;
        }
        html.tianshu-dsh-context .tianshu-dsh-edit {
          width: 28px;
          height: 28px;
          margin-inline-start: 2px;
          padding: 0;
          border: 0;
          border-radius: 6px;
          color: var(--dsw-alias-label-secondary, currentColor);
          background: transparent;
          cursor: pointer;
          font: inherit;
          line-height: 28px;
        }
        html.tianshu-dsh-context .tianshu-dsh-edit:hover {
          color: var(--dsw-alias-label-primary, currentColor);
          background: var(--dsw-alias-interactive-bg-hover);
        }
        html.tianshu-dsh-context .tianshu-dsh-history-editor {
          width: min(100%, 720px);
          margin-top: 8px;
          padding: 10px;
          border: 1px solid var(--dsw-alias-border-l1);
          border-radius: 10px;
          background: var(--dsw-alias-bg-layer-1);
        }
        html.tianshu-dsh-context .tianshu-dsh-history-editor textarea {
          display: block;
          box-sizing: border-box;
          width: 100%;
          min-height: 72px;
          resize: vertical;
          padding: 8px 10px;
          border: 1px solid var(--dsw-alias-border-l2);
          border-radius: 7px;
          color: var(--dsw-alias-label-primary);
          background: var(--dsw-alias-bg-base);
          font: inherit;
          line-height: 1.5;
        }
        html.tianshu-dsh-context .tianshu-dsh-history-editor-actions {
          display: flex;
          justify-content: flex-end;
          gap: 8px;
          margin-top: 8px;
        }
        html.tianshu-dsh-context .tianshu-dsh-history-editor-actions button {
          padding: 5px 10px;
          border: 1px solid var(--dsw-alias-border-l2);
          border-radius: 7px;
          color: var(--dsw-alias-label-primary);
          background: transparent;
          cursor: pointer;
          font: inherit;
        }
        html.tianshu-dsh-context .tianshu-dsh-history-editor-actions button.primary {
          border-color: var(--dsw-alias-brand-primary);
          color: var(--dsw-alias-label-on-brand);
          background: var(--dsw-alias-brand-primary);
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

    const draftStoragePrefix = 'tianshu:dsh-context:draft:'
    function composerDraft() {
      const editor = document.querySelector('[data-composer-card] [contenteditable="true"], [contenteditable="true"][role="textbox"], [data-composer-card] textarea')
      return String(editor?.innerText ?? editor?.value ?? '').replace(/\u00a0/g, ' ').trim()
    }
    function saveComposerDraft(sessionId) {
      const draft = composerDraft()
      if (!draft) return
      try {
        sessionStorage.setItem(draftStoragePrefix + sessionId, JSON.stringify({ draft, savedAt: Date.now() }))
      } catch { /* sessionStorage 不可用时仍继续点选。 */ }
    }
    function restoreComposerDraft(inputActions, sessionId) {
      try {
        const key = draftStoragePrefix + sessionId
        const saved = JSON.parse(sessionStorage.getItem(key) || 'null')
        if (!saved?.draft || Date.now() - Number(saved.savedAt || 0) > 60_000) return ''
        inputActions?.setDraft?.(saved.draft)
        return key
      } catch {
        return ''
      }
    }
    function clearComposerDraft(key) {
      if (!key) return
      try { sessionStorage.removeItem(key) } catch { /* 忽略不可用的 sessionStorage。 */ }
    }
    function recoverSavedResponses(inputActions, sessionId) {
      let storage
      try { storage = sessionStorage } catch { return }
      for (let index = storage.length - 1; index >= 0; index -= 1) {
        const key = storage.key(index)
        if (!key?.startsWith('tianshu:dsh-context:response:')) continue
        try {
          const saved = JSON.parse(storage.getItem(key) || 'null')
          if (!saved || saved.sessionId && saved.sessionId !== sessionId || !saved.response?.quote?.text) continue
          const draftKey = restoreComposerDraft(inputActions, sessionId)
          if (inputActions?.insertQuote?.(saved.response.quote.text, saved.response.quote.summary)) {
            clearComposerDraft(draftKey)
            storage.removeItem(key)
          }
        } catch { /* 等待下一次 iframe 刷新继续恢复。 */ }
      }
    }
    function clearSavedResponse(requestId) {
      if (!requestId) return
      try { sessionStorage.removeItem('tianshu:dsh-context:response:' + requestId) } catch { /* 忽略不可用的 sessionStorage。 */ }
    }

    let activeHistoryEditor
    function closeHistoryEditor() {
      if (!activeHistoryEditor) return
      activeHistoryEditor.row.classList.remove('tianshu-dsh-history-editing')
      activeHistoryEditor.bubble.hidden = false
      activeHistoryEditor.editor.remove()
      activeHistoryEditor = null
    }

    function openHistoryEditor(inputActions, row, bubble, text) {
      closeHistoryEditor()
      const editor = document.createElement('div')
      editor.className = 'tianshu-dsh-history-editor'
      const textarea = document.createElement('textarea')
      textarea.value = text
      textarea.setAttribute('aria-label', '编辑历史问题')
      const controls = document.createElement('div')
      controls.className = 'tianshu-dsh-history-editor-actions'
      const cancel = document.createElement('button')
      cancel.type = 'button'
      cancel.textContent = '取消'
      cancel.addEventListener('click', closeHistoryEditor)
      const submit = document.createElement('button')
      submit.type = 'button'
      submit.className = 'primary'
      submit.textContent = '重新发送'
      submit.addEventListener('click', () => {
        const next = textarea.value.trim()
        if (!next) {
          inputActions?.notify?.('error', '问题不能为空。')
          textarea.focus()
          return
        }
        inputActions?.setDraft?.(next)
        inputActions?.persistDraft?.()
        closeHistoryEditor()
        inputActions?.submit?.()
      })
      controls.append(cancel, submit)
      editor.append(textarea, controls)
      bubble.hidden = true
      row.classList.add('tianshu-dsh-history-editing')
      row.querySelector('.Sixlwa_userStack')?.append(editor)
      activeHistoryEditor = { row, bubble, editor }
      textarea.focus()
      textarea.setSelectionRange(textarea.value.length, textarea.value.length)
    }

    function HistoryEditAction({ inputActions }) {
      return h('button', {
        type: 'button',
        className: 'tianshu-dsh-edit',
        'aria-label': '编辑并重发',
        title: '编辑并重发',
        onClick: (event) => {
          const row = event.currentTarget.closest('.Sixlwa_userRow')
          const bubble = row?.querySelector('[data-message-bubble]')
          const text = String(bubble?.innerText || bubble?.textContent || '').replace(/\u00a0/g, ' ').trim()
          if (row && bubble && text) openHistoryEditor(inputActions, row, bubble, text)
        },
      }, '✎')
    }

    function Icon({ name }) {
      const common = { viewBox: '0 0 20 20', fill: 'none', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true' }
      const paths = {
        target: [h('path', { key: 'box', 'stroke-dasharray': '2 2', d: 'M3 17V3h14v11' }), h('path', { key: 'cursor', d: 'M8 8l2 9 2.25-4.75L17 10zM12.5 12.5 18 18' })],
        link: [h('path', { key: 'link', d: 'M7.5 12.5 12.5 7.5M5.6 14.4a3 3 0 0 1 0-4.2l2-2a3 3 0 0 1 4.2 0M14.4 5.6a3 3 0 0 1 0 4.2l-2 2a3 3 0 0 1-4.2 0' })],
        page: [h('path', { key: 'page', d: 'M5 2.5h7l3 3V17.5H5z' }), h('path', { key: 'fold', d: 'M12 2.5v3h3M7.5 9h5M7.5 12h5' })],
        chevron: [h('path', { key: 'chevron', d: 'm5 7.5 5 5 5-5' })],
        close: [h('path', { key: 'x1', d: 'm5 5 10 10' }), h('path', { key: 'x2', d: 'm15 5-10 10' })],
      }
      return h('svg', { ...common, width: 16, height: 16 }, paths[name] || paths.page)
    }

    function SplitButton({ label, icon, title, disabled, onClick, onMenu, expanded }) {
      const buttonBase = {
        border: '0',
        color: 'var(--dsw-alias-label-primary, inherit)',
        background: 'var(--dsw-alias-interactive-bg, transparent)',
        cursor: disabled ? 'wait' : 'pointer',
        font: 'inherit',
        lineHeight: '20px',
      }
      return h('div', { style: { display: 'inline-flex', alignItems: 'stretch', borderRadius: '8px', overflow: 'hidden', background: 'var(--dsw-alias-interactive-bg, transparent)' } }, [
        h('button', {
          type: 'button', title, 'aria-label': label, disabled, onClick,
          style: { ...buttonBase, display: 'inline-flex', alignItems: 'center', gap: '6px', padding: '6px 9px 6px 10px', whiteSpace: 'nowrap' },
        }, [h(Icon, { name: icon }), label]),
        h('button', {
          type: 'button', title: '选择页面', 'aria-label': label + '页面列表', 'aria-haspopup': 'dialog', 'aria-expanded': expanded, disabled, onClick: onMenu,
          style: { ...buttonBase, display: 'inline-flex', alignItems: 'center', justifyContent: 'center', width: '28px', padding: '6px 6px', borderLeft: '1px solid var(--dsw-alias-border-l1, #ddd)' },
        }, h(Icon, { name: 'chevron' })),
      ])
    }

    function pageSections(pages) {
      const opened = pages.filter((page) => page.section === 'open' || page.section === '已打开的页签' || page.current || page.source)
      const openedKeys = new Set(opened.map((page) => page.fullPath))
      const common = pages.filter((page) => !openedKeys.has(page.fullPath))
      return [
        { title: '已打开的页签', items: opened },
        { title: '常用页面', items: common },
      ].filter((section) => section.items.length)
    }

    function PageDialog({ mode, pages, onPick, onClose }) {
      const picking = mode === 'pick'
      useEffect(() => {
        const closeOnEscape = (event) => {
          if (event.key === 'Escape') onClose()
        }
        document.addEventListener('keydown', closeOnEscape)
        return () => document.removeEventListener('keydown', closeOnEscape)
      }, [onClose])
      const dialog = h('div', { role: 'dialog', 'aria-modal': 'true', 'aria-label': picking ? '选择天枢页面' : '引用页面', onClick: onClose, style: { position: 'fixed', inset: 0, width: '100vw', height: '100dvh', minHeight: '100vh', zIndex: 1000, display: 'flex', alignItems: 'center', justifyContent: 'center', boxSizing: 'border-box', padding: '24px', overflow: 'auto', background: 'rgb(15 23 42 / 28%)' } }, [
        h('div', { onClick: (event) => event.stopPropagation(), style: { width: 'min(720px, calc(100vw - 48px))', maxHeight: 'calc(100dvh - 48px)', overflow: 'auto', boxSizing: 'border-box', padding: '20px', border: '1px solid var(--dsw-alias-border-l1, #ddd)', borderRadius: '14px', color: 'var(--dsw-alias-label-primary, inherit)', background: 'var(--dsw-alias-bg-layer-1, #fff)', boxShadow: '0 20px 60px rgb(0 0 0 / 22%)' } }, [
          h('div', { style: { display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', paddingBottom: '14px', borderBottom: '1px solid var(--dsw-alias-border-l1, #ddd)' } }, [
            h('strong', { style: { fontSize: '18px' } }, picking ? '选择天枢页面' : '引用页面'),
            h('button', { type: 'button', 'aria-label': '关闭', onClick: onClose, style: { border: 0, padding: '4px', color: 'var(--dsw-alias-brand-primary, #3b5ccc)', background: 'transparent', cursor: 'pointer' } }, h(Icon, { name: 'close' })),
          ]),
          h('p', { style: { margin: '16px 0 18px', color: 'var(--dsw-alias-label-secondary, #5d6b85)', lineHeight: 1.6 } }, picking ? '选择页面后点击要引用的元素，按 Esc 取消。要引用节点或连线，请先在天枢打开对应设计器。' : '点击标签引用页面，无需跳转。普通页面只引用名称，规则和模型详情会附上已授权的对象信息。'),
          ...pageSections(pages).map((section) => h('section', { key: section.title, style: { marginTop: '16px' } }, [
            h('h4', { style: { margin: '0 0 10px', color: 'var(--dsw-alias-label-secondary, #5d6b85)', fontSize: '14px', fontWeight: 600 } }, section.title),
            h('div', { role: 'group', 'aria-label': section.title, style: { display: 'grid', gridTemplateColumns: 'repeat(3, minmax(0, 1fr))', gap: '8px' } }, section.items.map((page) => h('button', { key: page.fullPath, type: 'button', 'aria-label': page.title, 'aria-selected': page.referenced ? 'true' : 'false', 'aria-pressed': page.referenced ? 'true' : 'false', title: page.title, onClick: () => onPick(page), style: { display: 'flex', minWidth: 0, alignItems: 'center', gap: '8px', padding: '10px 11px', border: '1px solid var(--dsw-alias-border-l1, #d9e1f0)', borderRadius: '9px', color: 'var(--dsw-alias-label-primary, inherit)', background: page.referenced ? 'var(--dsw-alias-interactive-bg-selected, #dce6ff)' : 'transparent', cursor: 'pointer', font: 'inherit', textAlign: 'left' } }, [h(Icon, { name: page.icon || 'page' }), h('span', { style: { minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' } }, page.title)]))),
          ])),
          !pageSections(pages).length ? h('p', { role: 'status', style: { color: 'var(--dsw-alias-label-secondary, #5d6b85)' } }, '暂无可用的天枢页面。') : null,
          h('div', { style: { display: 'flex', justifyContent: 'flex-end', marginTop: '20px' } }, h('button', { type: 'button', onClick: onClose, style: { border: '1px solid var(--dsw-alias-brand-primary, #3b5ccc)', borderRadius: '7px', padding: '7px 14px', color: 'var(--dsw-alias-brand-primary, #3b5ccc)', background: 'transparent', cursor: 'pointer', font: 'inherit' } }, '关闭')),
        ]),
      ])
      return ReactDOM?.createPortal ? ReactDOM.createPortal(dialog, document.body || document.documentElement) : dialog
    }

    function TianshuContextControls({ sessionId, inputActions }) {
      const [busy, setBusy] = useState('')
      const [dialog, setDialog] = useState(null)
      const [referencedPage, setReferencedPage] = useState(null)
      useEffect(() => {
        recoverSavedResponses(inputActions, sessionId)
        const timers = [80, 240, 600].map((delay) => setTimeout(() => recoverSavedResponses(inputActions, sessionId), delay))
        return () => timers.forEach(clearTimeout)
      }, [inputActions, sessionId])

      function consumeQuote(result) {
        if (!result.quote?.text) return
        const draftKey = restoreComposerDraft(inputActions, sessionId)
        if (inputActions.insertQuote(result.quote.text, result.quote.summary)) {
          clearComposerDraft(draftKey)
          clearSavedResponse(result.requestId)
        }
        else notice(inputActions, '当前对话正在发送，不能加入新的页面引用。', 'error')
      }

      async function beginPick(page, fromList = false) {
        if (busy && !fromList) return
        saveComposerDraft(sessionId)
        setDialog(null)
        setBusy('pick')
        const result = await requestHost('begin-pick', sessionId, page?.fullPath ? { fullPath: page.fullPath } : {})
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法进入天枢页面点选模式', 'error')
        consumeQuote(result)
      }

      async function openPageDialog(mode) {
        if (busy) return
        setBusy('pages')
        const result = await requestHost('list-pages', sessionId)
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法读取天枢页面列表', 'error')
        const pages = (Array.isArray(result.pages) ? result.pages : []).map((page) => ({ ...page, referenced: page.referenced || referencedPage?.fullPath === page.fullPath }))
        setDialog({ mode, pages })
      }

      async function pick() {
        if (busy) return
        setBusy('pages')
        const result = await requestHost('list-pages', sessionId)
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法读取天枢页面列表', 'error')
        const pages = Array.isArray(result.pages) ? result.pages : []
        const current = pages.find((page) => page.current || page.source)
        if (current) return beginPick(current, true)
        setDialog({ mode: 'pick', pages })
      }

      async function choosePage(page) {
        if (dialog?.mode === 'pick') return beginPick(page)
        setDialog(null)
        setBusy('page')
        const result = await requestHost('reference-page', sessionId, { fullPath: page.fullPath })
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法引用天枢页面', 'error')
        setReferencedPage(page)
        consumeQuote(result)
      }

      return h('div', { style: { position: 'relative', display: 'flex', alignItems: 'center', gap: '4px' } }, [
        h(SplitButton, { label: '点选元素', icon: 'target', title: '进入天枢页面点选或框选，并引用实际业务数据', disabled: Boolean(busy), expanded: dialog?.mode === 'pick', onClick: pick, onMenu: () => openPageDialog('pick') }),
        h(SplitButton, { label: referencedPage ? '已引用 · ' + referencedPage.title : '引用页面', icon: 'link', title: '选择当前或已打开的天枢业务页面', disabled: Boolean(busy), expanded: dialog?.mode === 'reference', onClick: () => openPageDialog('reference'), onMenu: () => openPageDialog('reference') }),
        dialog ? h(PageDialog, { mode: dialog.mode, pages: dialog.pages, onPick: choosePage, onClose: () => setDialog(null) }) : null,
      ])
    }

    function contextCommandOptions(result) {
      const pages = Array.isArray(result?.pages) ? result.pages : []
      return pages.map((page) => ({
        id: page.fullPath,
        label: page.title,
        detail: page.current || page.source ? '当前页面' : undefined,
        group: {
          name: page.section === 'open' || page.section === '已打开的页签' || page.current || page.source ? 'open' : 'common',
          label: page.section === 'open' || page.section === '已打开的页签' || page.current || page.source ? '已打开的页签' : '常用页面',
        },
        active: Boolean(page.current || page.source),
      }))
    }

    function registerContextCommand(scope, command, name, label, description, purpose) {
      return command.register({
        name,
        label: () => label,
        description: () => description,
        available: (session) => Boolean(session?.sessionId),
        ui: {
          kind: 'popupSelect',
          searchLabels: () => ({
            placeholder: '搜索天枢页面',
            empty: '暂无可用的天枢页面',
            noResults: '没有匹配的天枢页面',
          }),
          options: async (session) => {
            const result = await requestHost('list-pages', session.sessionId)
            if (!result.ok) throw Error(result.error || '无法读取天枢页面列表')
            return contextCommandOptions(result)
          },
          onSelect: async (option, session) => {
            const type = purpose === 'pick' ? 'begin-pick' : 'reference-page'
            if (purpose === 'pick') saveComposerDraft(session.sessionId)
            const result = await requestHost(type, session.sessionId, { fullPath: option.id })
            if (!result.ok) throw Error(result.error || (purpose === 'pick' ? '无法进入天枢页面点选模式' : '无法引用天枢页面'))
            if (purpose !== 'reference' || !result.quote?.text) return
            const sessionContext = scope.sessions.scope(session.sessionId)
            const input = sessionContext ? scope.conversation.input.for(sessionContext) : null
            if (!input?.insertQuote?.(result.quote.text, result.quote.summary)) throw Error('当前对话正在发送，不能加入新的页面引用。')
          },
        },
      })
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
        ctx.slots.inject('conversation.chat.user-actions', () => ctx.slots.register({
          name: 'conversation.chat.user-actions',
          id: 'dsh-tianshu-history-edit',
          order: 30,
        }, HistoryEditAction))
        ctx.inject(['commandUi', 'sessions', 'conversation'], (scope) => {
          const command = scope.get('commandUi')
          if (!command || !scope.sessions || !scope.conversation) return
          scope.effect(() => registerContextCommand(
            scope,
            command,
            'tianshu-pick',
            '点选元素',
            '选择天枢页面后进入点选或框选模式',
            'pick',
          ), 'dsh-tianshu-context: /tianshu-pick')
          scope.effect(() => registerContextCommand(
            scope,
            command,
            'tianshu-page',
            '引用页面',
            '选择天枢页面并将页面摘要加入当前消息',
            'reference',
          ), 'dsh-tianshu-context: /tianshu-page')
        })
      },
    }
  },
})
