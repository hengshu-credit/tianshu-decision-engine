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
      '--dsw-alias-bg-layer-3', '--dsw-alias-bg-module-platform', '--dsw-alias-label-tertiary',
      '--dsw-alias-border-l3', '--dsw-alias-border-l4', '--dsw-alias-label-disabled',
    ]

    let engineFace, faceKey
    function syncFont(font) {
      if (!font?.family || !font.source || typeof FontFace === 'undefined') return
      const next = JSON.stringify(font)
      if (next === faceKey) return
      faceKey = next
      const face = new FontFace(font.family, font.source, { weight: '100 900' })
      face.load().then(() => {
        if (next !== faceKey) return
        if (engineFace) document.fonts.delete(engineFace)
        document.fonts.add(face)
        engineFace = face
      }).catch(() => { if (faceKey === next) faceKey = '' })
    }

    function applyThemeSnapshot(snapshot) {
      const vars = snapshot?.vars
      if (!vars || typeof vars !== 'object') return
      for (const key of themeKeys) {
        const value = String(vars[key] || '').trim()
        if (value) {
          document.documentElement.style.setProperty(key, value)
          document.body.style.setProperty(key, value, 'important')
        }
      }
      syncFont(snapshot.font)
      const brand = String(vars['--dsw-alias-brand-primary'] || '').trim()
      const labelOnBrand = String(vars['--dsw-alias-label-on-brand'] || '').trim()
      if (brand) document.documentElement.style.setProperty('--tianshu-dsh-brand-primary', brand)
      if (labelOnBrand) document.documentElement.style.setProperty('--tianshu-dsh-label-on-brand', labelOnBrand)
      const dark = snapshot.colorScheme === 'dark'
      document.documentElement.classList.toggle('tianshu-dsh-dark', dark)
      document.body.toggleAttribute('data-ds-dark-theme', dark)
      document.documentElement.dataset.tianshuDshTheme = 'tianshu'
    }

    function installUiCustomization() {
      const style = document.createElement('style')
      style.id = 'tianshu-dsh-context-style'
      style.textContent = `
        html.tianshu-dsh-context body {
          --dsh-font-family-text: var(--dsw-alias-font-family);
          --dsw-font-family: var(--dsw-alias-font-family);
          --dsw-font-family-brand: var(--dsw-alias-font-family);
          color: var(--dsw-alias-label-primary);
          background-color: var(--dsw-alias-bg-base);
        }
        .tianshu-context-controls button:hover { background: var(--dsw-alias-interactive-bg-hover) !important; }
        .tianshu-context-controls .ts-caption { max-width: 9em; overflow: hidden; text-overflow: ellipsis; }
        @media (max-width: 760px) {
          .tianshu-context-controls .ts-caption { display: none; }
          .tianshu-context-controls button { padding-inline: 5px !important; }
        }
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
        html.tianshu-dsh-context button.tianshu-dsh-send,
        html.tianshu-dsh-context button.tianshu-dsh-send:disabled {
          width: 32px !important;
          min-width: 32px !important;
          height: 32px !important;
          min-height: 32px !important;
          padding: 0 !important;
          border: 0 !important;
          border-radius: 50% !important;
          display: inline-flex !important;
          align-items: center !important;
          justify-content: center !important;
          font-size: 0 !important;
          line-height: 0 !important;
          color: var(--tianshu-dsh-label-on-brand, var(--dsw-alias-label-on-brand, #fff)) !important;
          background: var(--tianshu-dsh-brand-primary, var(--dsw-alias-brand-primary, #873ff2)) !important;
          background-color: var(--tianshu-dsh-brand-primary, var(--dsw-alias-brand-primary, #873ff2)) !important;
          box-shadow: none !important;
        }
        html.tianshu-dsh-context button.tianshu-dsh-send:disabled {
          opacity: .88 !important;
        }
        html.tianshu-dsh-context .tianshu-dsh-send > svg {
          display: none !important;
        }
        html.tianshu-dsh-context .tianshu-dsh-send::before {
          content: '';
          display: block;
          width: 23px;
          height: 24px;
          filter: drop-shadow(0 0 1.2px currentColor);
          background: currentColor;
          -webkit-mask: url("data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%226%2014%2089%2072%22%3E%3Cpath%20fill%3D%22black%22%20d%3D%22M94%2C16.34987a35.96441%2C35.96441%2C0%2C0%2C1-1.17345%2C4.75562c-2.362%2C6.03586-4.89411%2C12.005-7.269%2C18.03595-2.95019%2C7.49181-5.74065%2C15.04686-8.72441%2C22.525-2.57943%2C6.46473-5.37927%2C12.84172-7.93592%2C19.31507-0.25144.63664%2C0.518%2C1.67646%2C0.87467%2C2.70564-1.06212.56089-2.014-.04554-3.325-0.76657-1.99875-1.09928-4.4886-1.27782-6.55617-2.28579-3.75516-1.83071-7.462-1.35022-11.314-.57944-5.48882%2C1.09829-11.01889%2C1.9905-16.97629%2C3.04986a36.13741%2C36.13741%2C0%2C0%2C1%2C.14963-5.2716c0.62678-3.6179.86549-7.18842-.38633-10.7a2.073%2C2.073%2C0%2C0%2C0-1.37066-1.09532c-4.57413-.81062-9.15712-1.58111-13.75458-2.2451-1.66253-.24011-3.3717-0.15237-5.059-0.22847a4.26607%2C4.26607%2C0%2C0%2C1-1.60107-.17137C8.35083%2C62.79766%2C7.18835%2C62.06774%2C6%2C61.3911a16.26113%2C16.26113%2C0%2C0%2C1%2C2.66685-2.17156c5.85177-3.01209%2C11.75661-5.921%2C17.63662-8.8784%2C11.34155-5.7044%2C22.7031-11.36973%2C34.00868-17.1446%2C7.55816-3.86068%2C15.024-7.90178%2C22.55115-11.82371%2C3.46869-1.80736%2C6.98535-3.5227%2C10.48026-5.27975ZM43.7608%2C71.65867l23.33483%2C9.99458c7.73864-19.713%2C15.38615-39.19388%2C23.03364-58.67475C72.83981%2C37.24124%2C58.18863%2C53.96477%2C43.7608%2C71.65867ZM86.09451%2C22.5685l-0.26573-.2934c-2.19.856-4.414%2C1.63519-6.56172%2C2.58672-2.91464%2C1.29131-5.84891%2C2.57355-8.63327%2C4.11525-3.85134%2C2.13248-7.48905%2C4.65569-11.36662%2C6.73484-5.54833%2C2.97507-11.21474%2C5.73246-16.85992%2C8.52371-7.28951%2C3.60426-14.616%2C7.13352-21.91033%2C10.72819C16.83%2C56.77088%2C13.19918%2C58.65108%2C9.552%2C60.4982l0.11564%2C0.55952a14.6907%2C14.6907%2C0%2C0%2C0%2C2.2728.52586c2.83108%2C0.20977%2C5.68661.19165%2C8.49833%2C0.53909%2C4.90376%2C0.60594%2C9.78%2C1.43307%2C14.67427%2C2.12079a2.15121%2C2.15121%2C0%2C0%2C0%2C1.28916-.38642%2C62.19946%2C62.19946%2C0%2C0%2C0%2C5.58934-3.64087c9.80875-7.72011%2C19.7092-15.335%2C29.27477-23.34821C76.51719%2C32.46928%2C81.17133%2C27.3583%2C86.09451%2C22.5685ZM35.438%2C77.60289c0.78633-.47448%2C1.05985-0.64088%2C1.33465-0.80509%2C3.31156-1.97912%2C4.85207-5.58271%2C7.47777-8.15569%2C2.94006-2.88106%2C1.59727-6.46883%2C2.27788-9.80576-1.75467%2C1.06441-3.199%2C2.37872-4.79462%2C3.47239A4.73058%2C4.73058%2C0%2C0%2C0%2C39.48551%2C66.848a61.7357%2C61.7357%2C0%2C0%2C1-.36034%2C6.48606l-0.71-.0127q-0.0421-4.065-.08418-8.12995l-0.74158-.04331C35.07765%2C68.83169%2C35.9811%2C73.104%2C35.438%2C77.60289Zm1.65883%2C2.162%2C0.32926%2C0.58464%2C13.47866-2.231%2C0.17875-.91946-7.91372-3.93387C41.05293%2C75.53087%2C39.07489%2C77.64788%2C37.09684%2C79.7649ZM47.63166%2C63.74326c3.03243-2.02956%2C4.58534-4.45464%2C3.17987-8.04958C47.13028%2C57.3011%2C47.65418%2C60.53284%2C47.63166%2C63.74326ZM52.452%2C58.708c2.4335-2.08218%2C4.13851-4.26464%2C4.19558-7.46676C52.57212%2C53.7927%2C52.48%2C53.95161%2C52.452%2C58.708ZM34.97965%2C67.30345l-1.08673-.01836q0.06805%2C4.243.13608%2C8.486L34.57173%2C75.772ZM58.34989%2C52.2446l2.59179-3.77812C58.10739%2C48.87677%2C58.44463%2C50.6879%2C58.34989%2C52.2446Z%22%2F%3E%3Cpath%20fill%3D%22black%22%20d%3D%22M44.54337%2C61.13142q-0.21871%2C3.42743-.43744%2C6.85484l-0.77013-.0242%2C0.12187-6.86489Z%22%2F%3E%3C%2Fsvg%3E") center / contain no-repeat;
          mask: url("data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%226%2014%2089%2072%22%3E%3Cpath%20fill%3D%22black%22%20d%3D%22M94%2C16.34987a35.96441%2C35.96441%2C0%2C0%2C1-1.17345%2C4.75562c-2.362%2C6.03586-4.89411%2C12.005-7.269%2C18.03595-2.95019%2C7.49181-5.74065%2C15.04686-8.72441%2C22.525-2.57943%2C6.46473-5.37927%2C12.84172-7.93592%2C19.31507-0.25144.63664%2C0.518%2C1.67646%2C0.87467%2C2.70564-1.06212.56089-2.014-.04554-3.325-0.76657-1.99875-1.09928-4.4886-1.27782-6.55617-2.28579-3.75516-1.83071-7.462-1.35022-11.314-.57944-5.48882%2C1.09829-11.01889%2C1.9905-16.97629%2C3.04986a36.13741%2C36.13741%2C0%2C0%2C1%2C.14963-5.2716c0.62678-3.6179.86549-7.18842-.38633-10.7a2.073%2C2.073%2C0%2C0%2C0-1.37066-1.09532c-4.57413-.81062-9.15712-1.58111-13.75458-2.2451-1.66253-.24011-3.3717-0.15237-5.059-0.22847a4.26607%2C4.26607%2C0%2C0%2C1-1.60107-.17137C8.35083%2C62.79766%2C7.18835%2C62.06774%2C6%2C61.3911a16.26113%2C16.26113%2C0%2C0%2C1%2C2.66685-2.17156c5.85177-3.01209%2C11.75661-5.921%2C17.63662-8.8784%2C11.34155-5.7044%2C22.7031-11.36973%2C34.00868-17.1446%2C7.55816-3.86068%2C15.024-7.90178%2C22.55115-11.82371%2C3.46869-1.80736%2C6.98535-3.5227%2C10.48026-5.27975ZM43.7608%2C71.65867l23.33483%2C9.99458c7.73864-19.713%2C15.38615-39.19388%2C23.03364-58.67475C72.83981%2C37.24124%2C58.18863%2C53.96477%2C43.7608%2C71.65867ZM86.09451%2C22.5685l-0.26573-.2934c-2.19.856-4.414%2C1.63519-6.56172%2C2.58672-2.91464%2C1.29131-5.84891%2C2.57355-8.63327%2C4.11525-3.85134%2C2.13248-7.48905%2C4.65569-11.36662%2C6.73484-5.54833%2C2.97507-11.21474%2C5.73246-16.85992%2C8.52371-7.28951%2C3.60426-14.616%2C7.13352-21.91033%2C10.72819C16.83%2C56.77088%2C13.19918%2C58.65108%2C9.552%2C60.4982l0.11564%2C0.55952a14.6907%2C14.6907%2C0%2C0%2C0%2C2.2728.52586c2.83108%2C0.20977%2C5.68661.19165%2C8.49833%2C0.53909%2C4.90376%2C0.60594%2C9.78%2C1.43307%2C14.67427%2C2.12079a2.15121%2C2.15121%2C0%2C0%2C0%2C1.28916-.38642%2C62.19946%2C62.19946%2C0%2C0%2C0%2C5.58934-3.64087c9.80875-7.72011%2C19.7092-15.335%2C29.27477-23.34821C76.51719%2C32.46928%2C81.17133%2C27.3583%2C86.09451%2C22.5685ZM35.438%2C77.60289c0.78633-.47448%2C1.05985-0.64088%2C1.33465-0.80509%2C3.31156-1.97912%2C4.85207-5.58271%2C7.47777-8.15569%2C2.94006-2.88106%2C1.59727-6.46883%2C2.27788-9.80576-1.75467%2C1.06441-3.199%2C2.37872-4.79462%2C3.47239A4.73058%2C4.73058%2C0%2C0%2C0%2C39.48551%2C66.848a61.7357%2C61.7357%2C0%2C0%2C1-.36034%2C6.48606l-0.71-.0127q-0.0421-4.065-.08418-8.12995l-0.74158-.04331C35.07765%2C68.83169%2C35.9811%2C73.104%2C35.438%2C77.60289Zm1.65883%2C2.162%2C0.32926%2C0.58464%2C13.47866-2.231%2C0.17875-.91946-7.91372-3.93387C41.05293%2C75.53087%2C39.07489%2C77.64788%2C37.09684%2C79.7649ZM47.63166%2C63.74326c3.03243-2.02956%2C4.58534-4.45464%2C3.17987-8.04958C47.13028%2C57.3011%2C47.65418%2C60.53284%2C47.63166%2C63.74326ZM52.452%2C58.708c2.4335-2.08218%2C4.13851-4.26464%2C4.19558-7.46676C52.57212%2C53.7927%2C52.48%2C53.95161%2C52.452%2C58.708ZM34.97965%2C67.30345l-1.08673-.01836q0.06805%2C4.243.13608%2C8.486L34.57173%2C75.772ZM58.34989%2C52.2446l2.59179-3.77812C58.10739%2C48.87677%2C58.44463%2C50.6879%2C58.34989%2C52.2446Z%22%2F%3E%3Cpath%20fill%3D%22black%22%20d%3D%22M44.54337%2C61.13142q-0.21871%2C3.42743-.43744%2C6.85484l-0.77013-.0242%2C0.12187-6.86489Z%22%2F%3E%3C%2Fsvg%3E") center / contain no-repeat;
        }
        html.tianshu-dsh-context .tianshu-dsh-send:disabled::before,
        html.tianshu-dsh-context .tianshu-dsh-send[aria-busy='true']::before {
          opacity: 1;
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
      const markSendButtons = () => {
        document.querySelectorAll('[data-composer-card] button,[data-composer-card] [role="button"]').forEach((element) => {
          const label = [element.getAttribute('aria-label'), element.getAttribute('title'), element.textContent]
            .filter(Boolean).join(' ').replace(/\s+/g, ' ').trim()
          const sending = element.hasAttribute('data-sending') || /停止生成|发送中|sending|stop/i.test(label)
          element.classList.toggle('tianshu-dsh-send', !sending && /^(发送|发送消息|提交|send(?: message)?|submit)(?:\s|$)/i.test(label))
        })
      }
      const refreshUi = markSendButtons
      refreshUi()
      new MutationObserver(refreshUi).observe(document.body, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['aria-label', 'title', 'data-sending', 'disabled'],
      })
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
        }, type === 'begin-pick' ? 300_000 : 30_000)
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
      if (!callback) {
        if (message.quote?.text && message.sessionId && !received.has(message.requestId)) {
          returned.set(message.requestId, message)
          window.dispatchEvent(new Event('tianshu:consume-quote'))
        }
        return
      }
      pending.delete(message.requestId)
      callback(message)
    })

    function notice(inputActions, text, level = 'info') {
      inputActions?.notify?.(level, text)
    }

    const returned = new Map()
    const received = new Set()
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
        if (composerDraft()) return key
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
      for (const [id, saved] of returned) {
        if (saved.sessionId !== sessionId || received.has(id)) continue
        const draftKey = restoreComposerDraft(inputActions, sessionId)
        if (inputActions?.insertQuote?.(saved.quote.text, saved.quote.summary)) {
          inputActions.persistDraft?.()
          clearComposerDraft(draftKey)
          clearSavedResponse(id)
        }
      }
    }
    function clearSavedResponse(requestId) {
      if (!requestId) return
      received.add(requestId)
      returned.delete(requestId)
      window.parent.postMessage({ channel, type: 'consumed', requestId }, '*')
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
      ;(row.querySelector('[class*="_userStack"]') || bubble.parentElement).append(editor)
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
          const row = event.currentTarget.closest('[class*="_userRow"]')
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
        }, [h(Icon, { name: icon }), h('span', { className: 'ts-caption' }, label)]),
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
        h('div', { onClick: (event) => event.stopPropagation(), style: { resize: 'both', width: 'min(720px, calc(100vw - 48px))', maxWidth: 'calc(100vw - 48px)', minWidth: 'min(280px, calc(100vw - 48px))', minHeight: 'min(240px, calc(100dvh - 48px))', maxHeight: 'calc(100dvh - 48px)', overflow: 'auto', boxSizing: 'border-box', padding: '20px', border: '1px solid var(--dsw-alias-border-l1, #ddd)', borderRadius: '14px', color: 'var(--dsw-alias-label-primary, inherit)', background: 'var(--dsw-alias-bg-layer-1, #fff)', boxShadow: '0 20px 60px rgb(0 0 0 / 22%)' } }, [
          h('div', { style: { display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', paddingBottom: '14px', borderBottom: '1px solid var(--dsw-alias-border-l1, #ddd)' } }, [
            h('strong', { style: { fontSize: '18px' } }, picking ? '选择天枢页面' : '引用页面'),
            h('button', { type: 'button', 'aria-label': '关闭', onClick: onClose, style: { border: 0, padding: '4px', color: 'var(--dsw-alias-brand-primary, #3b5ccc)', background: 'transparent', cursor: 'pointer' } }, h(Icon, { name: 'close' })),
          ]),
          h('p', { style: { margin: '16px 0 18px', color: 'var(--dsw-alias-label-secondary, #5d6b85)', lineHeight: 1.6 } }, picking ? '选择页面后点击要引用的元素，按 Esc 取消。要引用节点或连线，请先在天枢打开对应设计器。' : '选择页面后将可见内容和 HTML 摘要加入输入框。其他页面会先打开，再返回对话。'),
          ...pageSections(pages).map((section) => h('section', { key: section.title, style: { marginTop: '16px' } }, [
            h('h4', { style: { margin: '0 0 10px', color: 'var(--dsw-alias-label-secondary, #5d6b85)', fontSize: '14px', fontWeight: 600 } }, section.title),
            h('div', { role: 'group', 'aria-label': section.title, style: { display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(min(184px, 100%), 1fr))', gap: '8px' } }, section.items.map((page) => h('button', { key: page.fullPath, type: 'button', 'aria-label': page.title, 'aria-selected': page.referenced ? 'true' : 'false', 'aria-pressed': page.referenced ? 'true' : 'false', title: page.title, onClick: () => onPick(page), style: { display: 'flex', minWidth: 0, alignItems: 'center', gap: '8px', padding: '10px 11px', border: '1px solid var(--dsw-alias-border-l1, #d9e1f0)', borderRadius: '9px', color: 'var(--dsw-alias-label-primary, inherit)', background: page.referenced ? 'var(--dsw-alias-interactive-bg-selected, #dce6ff)' : 'transparent', cursor: 'pointer', font: 'inherit', textAlign: 'left' } }, [h(Icon, { name: page.icon || 'page' }), h('span', { style: { minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' } }, page.title)]))),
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
        const consume = () => recoverSavedResponses(inputActions, sessionId)
        window.addEventListener('tianshu:consume-quote', consume)
        window.parent.postMessage({ channel, type: 'ready', sessionId }, '*')
        return () => window.removeEventListener('tianshu:consume-quote', consume)
      }, [inputActions, sessionId])

      function consumeQuote(result) {
        if (!result.quote?.text || received.has(result.requestId)) return
        const draftKey = restoreComposerDraft(inputActions, sessionId)
        if (inputActions.insertQuote(result.quote.text, result.quote.summary)) {
          inputActions.persistDraft?.()
          clearComposerDraft(draftKey)
          clearSavedResponse(result.requestId)
        }
        else notice(inputActions, '当前对话正在发送，不能加入新的页面引用。', 'error')
      }

      async function beginPick(page, fromList = false) {
        if (busy && !fromList) return
        inputActions.persistDraft?.()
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
        inputActions.persistDraft?.()
        saveComposerDraft(sessionId)
        setBusy('page')
        const result = await requestHost('reference-page', sessionId, { fullPath: page.fullPath })
        setBusy('')
        if (!result.ok) return notice(inputActions, result.error || '无法引用天枢页面', 'error')
        setReferencedPage(page)
        consumeQuote(result)
      }

      return h('div', { className: 'tianshu-context-controls', style: { position: 'relative', display: 'flex', alignItems: 'center', gap: '4px' } }, [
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
            if (!result.quote?.text || received.has(result.requestId)) return
            const sessionContext = scope.sessions.scope(session.sessionId)
            const input = sessionContext ? scope.conversation.input.for(sessionContext) : null
            if (!input?.insertQuote?.(result.quote.text, result.quote.summary)) throw Error('当前对话正在发送，不能加入新的页面引用。')
            clearSavedResponse(result.requestId)
          },
        },
      })
    }

    return {
      inject: ['slots'],
      apply(ctx) {
        installUiCustomization()
        if (window.parent === window) return
        window.parent.postMessage({ channel, type: 'ready' }, '*')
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
