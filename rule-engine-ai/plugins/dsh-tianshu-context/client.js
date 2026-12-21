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
      '--dsw-alias-label-primary', '--dsw-alias-label-secondary', '--dsw-alias-label-caption',
      '--dsw-alias-border-l1', '--dsw-alias-border-l2',
      '--dsw-alias-interactive-bg', '--dsw-alias-interactive-bg-hover',
      '--dsw-alias-interactive-bg-selected', '--dsw-alias-label-on-brand',
      '--dsw-alias-font-family', '--dsw-alias-font-variation',
      '--dsw-alias-bg-layer-3', '--dsw-alias-bg-module-platform', '--dsw-alias-label-tertiary',
      '--dsw-alias-border-l3', '--dsw-alias-border-l4', '--dsw-alias-label-disabled',
      '--tianshu-scrollbar-size', '--tianshu-scrollbar-thumb', '--tianshu-scrollbar-thumb-vertical',
      '--tianshu-scrollbar-thumb-solid', '--tianshu-scrollbar-track',
      '--tianshu-scrollbar-hover-shadow', '--tianshu-scrollbar-active-shadow',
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

    let hostTheme
    function applyThemeSnapshot() {
      const snapshot = hostTheme
      if (!snapshot?.vars) return
      // 仅嵌入时将 system 解析为天枢明暗。偏好读取、选择和持久化仍由原生设置负责。
      const preference = runtime?.get('theme')?.getTheme().preference
      const fixed = preference === 'dark' || preference === 'light'
      const useAlternate = fixed && preference !== snapshot.colorScheme && snapshot.alternate != null
      const vars = useAlternate ? snapshot.alternate : snapshot.vars
      if (typeof vars !== 'object') return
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
      const dark = (useAlternate ? preference : snapshot.colorScheme) === 'dark'
      document.documentElement.style.colorScheme = dark ? 'dark' : 'light'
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
          /* 设置项沿用 Harness 的三档选择和键盘行为，明暗与强调色由天枢提供。 */
          --dsw-alias-appearance-selected-fill: color-mix(in srgb, var(--dsw-alias-brand-primary) 12%, var(--dsw-alias-bg-layer-1));
          --dsw-alias-appearance-selected-border: color-mix(in srgb, var(--dsw-alias-brand-primary) 76%, var(--dsw-alias-label-primary));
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
        html.tianshu-dsh-context.tianshu-dsh-dark body {
          --dsw-specific-bubble: color-mix(in srgb, var(--dsw-alias-brand-primary) 16%, var(--dsw-alias-bg-layer-1));
          --dsw-specific-bubble-highlight: color-mix(in srgb, var(--dsw-alias-brand-primary) 26%, var(--dsw-alias-bg-layer-1));
          --dsw-specific-sidebar-fill: var(--dsw-alias-bg-layer-1);
          --dsw-specific-input-major: var(--dsw-alias-bg-layer-1);
          --dsw-specific-selector: var(--dsw-alias-bg-layer-2);
          --dsw-specific-menu: var(--dsw-alias-bg-layer-1);
          --dsw-menu-surface-fill: var(--dsw-alias-bg-layer-1);
          --dsw-alias-button-elevated-fill: var(--dsw-alias-bg-layer-2);
          --dsw-alias-button-floating-hover: var(--dsw-alias-interactive-bg-hover);
          --dsw-alias-interactive-bg-hover-solid: var(--dsw-alias-interactive-bg-hover);
          --dsw-specific-sidebar-nav-item-active: var(--dsw-alias-interactive-bg-selected);
          --dsw-specific-sidebar-nav-item-active-accent: var(--dsw-alias-interactive-bg-selected);
        }
        html.tianshu-dsh-context.tianshu-dsh-dark [data-message-bubble] {
          box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--dsw-alias-brand-primary) 28%, var(--dsw-alias-border-l1));
        }
        html.tianshu-dsh-context button[class*="_themeCube"][aria-pressed] {
          position: relative;
          border: 1px solid var(--dsw-alias-border-l2);
          border-radius: 12px;
          color: var(--dsw-alias-label-primary);
        }
        html.tianshu-dsh-context button[class*="_themeCube"][aria-pressed="true"] {
          background: var(--dsw-alias-appearance-selected-fill);
          border-color: var(--dsw-alias-appearance-selected-border);
          font-weight: 600;
        }
        html.tianshu-dsh-context button[class*="_themeCube"][aria-pressed="true"]::after {
          content: '';
          position: absolute;
          inset-block-start: 10px;
          inset-inline-end: 13px;
          width: 6px;
          height: 11px;
          transform: rotate(45deg);
          border: solid currentColor;
          border-width: 0 2px 2px 0;
        }
        html.tianshu-dsh-context button[class*="_themeCube"][aria-pressed]:focus-visible {
          outline: 2px solid var(--dsw-alias-appearance-selected-border);
          outline-offset: 2px;
        }
        /* Harness 的滚动条变量只接受纯色。保留组件自己的隐藏、留白和定位规则。 */
        html[data-tianshu-dsh-theme] body {
          --dsh-scrollbar-width: var(--tianshu-scrollbar-size, 5px);
          --dsw-alias-scrollbar-bg-l1: var(--tianshu-scrollbar-thumb-solid, var(--dsw-alias-brand-primary));
          --dsw-alias-scrollbar-bg-l2: var(--dsw-alias-scrollbar-bg-l1);
          --dsw-alias-scrollbar-hover-l1: var(--dsw-alias-scrollbar-bg-l1);
          --dsw-alias-scrollbar-hover-l2: var(--dsw-alias-scrollbar-bg-l1);
        }
        @supports not selector(::-webkit-scrollbar) {
          html[data-tianshu-dsh-theme] * {
            scrollbar-color: var(--dsh-scrollbar-thumb) var(--tianshu-scrollbar-track, transparent);
          }
        }
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-track,
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-corner {
          background: var(--tianshu-scrollbar-track, transparent);
        }
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-thumb {
          background: var(--tianshu-scrollbar-thumb-vertical, var(--dsh-scrollbar-thumb)) content-box;
          border-radius: 0;
        }
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-thumb:horizontal {
          background: var(--tianshu-scrollbar-thumb, var(--dsh-scrollbar-thumb)) content-box;
        }
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-thumb:hover {
          box-shadow: var(--tianshu-scrollbar-hover-shadow);
        }
        html[data-tianshu-dsh-theme] ::-webkit-scrollbar-thumb:active {
          box-shadow: var(--tianshu-scrollbar-active-shadow);
        }
        /* DockKit 用 Markdown 标签色绘制选中页签，限制在页签栏内，保留正文的代码标记颜色。 */
        html.tianshu-dsh-context.tianshu-dsh-dark [data-dockkit-strip] {
          --dsw-alias-markdown-tag: var(--dsw-alias-interactive-bg-selected);
        }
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
        html.tianshu-dsh-context body [data-ts-quote] {
          display: inline-flex; max-width: min(100%, 270px); vertical-align: middle;
          margin: 2px 3px 2px 0; white-space: nowrap; user-select: none; cursor: pointer;
        }
        [data-ts-quote] [data-quote-preview], .ts-context-tag {
          display: inline-flex !important; align-items: center !important; gap: 6px;
          padding: 3px 8px; border-radius: 7px; line-height: 20px !important; font-size: 13px !important;
          color: var(--dsw-alias-brand-primary); border: 1px solid color-mix(in srgb, var(--dsw-alias-brand-primary) 30%, transparent);
          background: color-mix(in srgb, var(--dsw-alias-brand-primary) 9%, var(--dsw-alias-bg-layer-1));
          max-width: 100% !important; box-sizing: border-box; overflow: hidden;
        }
        .ts-context-tag { vertical-align: middle; max-width: min(100%, 310px) !important; }
        [data-ts-quote] [data-quote-preview] button { order: 2; opacity: 1; }
        [data-ts-quote] [data-quote-preview] button svg { display: none; }
        [data-ts-quote] [data-quote-preview] button::after { content: '×'; font-size: 16px; }
        [data-ts-quote] [data-quote-preview-text][role=button] { cursor: pointer; }
        [data-ts-quote] [data-quote-preview-text] > span:not(:last-child) { display: none; }
        [data-ts-quote] [data-quote-preview-text] > span:last-child { color: inherit; }
        [data-ts-quote][data-ts-selected] [data-quote-preview] {
          color: var(--dsw-alias-label-on-brand) !important; background: var(--dsw-alias-brand-primary);
        }
        .ts-selection-actions { display: inline-flex; gap: 6px; align-items: center; font-size: 13px; }
        .ts-selection-actions button, .ts-source-preview button, .ts-context-tag button {
          color: inherit; border: 0; font: inherit; background: transparent; padding: 0; cursor: pointer;
        }
        .ts-context-tag button { white-space: nowrap; text-overflow: ellipsis; overflow: hidden; }
        .ts-selection-actions button { padding: 5px 9px; border-radius: 7px; }
        .ts-selection-actions button:first-child { color: var(--dsw-alias-label-on-brand); background: var(--dsw-alias-brand-primary); }
        body:has([data-ts-selected]) [class*="_portal"]:has([data-quote-popover]),
        body:has(.ts-source-selection) [class*="_portal"]:has([data-quote-popover]) { display: none !important; }
        .ts-source-selection { position: fixed; pointer-events: none; z-index: 99999;
          border: 1px solid var(--dsw-alias-brand-primary); background: color-mix(in srgb, var(--dsw-alias-brand-primary) 12%, transparent); }
        .ts-source-preview {
          box-sizing: border-box; margin: auto; padding: 0; width: min(840px, 94vw); height: min(650px, 85dvh);
          max-width: 96vw; max-height: 94dvh; min-width: min(280px, 94vw); min-height: min(230px, 85dvh);
          border-radius: 16px; border: 1px solid var(--dsw-alias-border-l2); resize: both; overflow: hidden;
          background: var(--dsw-alias-bg-layer-1); color: var(--dsw-alias-label-primary);
        }
        .ts-source-preview[open] { display: flex; flex-direction: column; }
        .ts-source-preview::backdrop { background: rgb(18 27 42 / 38%); }
        .ts-source-preview header, .ts-source-preview footer, .ts-source-preview nav {
          display: flex; gap: 8px; align-items: center; justify-content: space-between; flex-wrap: wrap; padding: 14px 18px;
        }
        .ts-source-preview header { border-bottom: 1px solid var(--dsw-alias-border-l1); }
        .ts-source-preview header strong { flex: 1; font-size: 16px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        .ts-source-preview button { border-radius: 7px; padding: 5px 9px; }
        .ts-source-preview button:hover { background: var(--dsw-alias-interactive-bg-hover); }
        .ts-source-preview header button { font-size: 20px; }
        .ts-source-preview nav { justify-content: flex-start; padding: 12px; font-size: 13px; }
        .ts-source-preview button[aria-pressed=true] { background: var(--dsw-alias-brand-primary); color: var(--dsw-alias-label-on-brand); }
        html.tianshu-dsh-context body .ts-source-preview pre {
          flex: 1; min-height: 0; margin: 0; padding: 16px 20px; overflow: auto;
          background: var(--dsw-alias-bg-base); font: 13px/1.65 var(--ds-font-family-code, monospace) !important;
          white-space: pre-wrap; overflow-wrap: anywhere; user-select: text;
        }
        .ts-source-preview img { width: 100%; min-height: 0; object-fit: contain; }
        .ts-source-preview iframe {
          flex: 1; width: 100%; min-height: 0; border: 0; background: var(--dsw-alias-bg-base);
        }
        .ts-source-preview .ts-preview-state {
          flex: 1; min-height: 0; overflow: auto; margin: 0; padding: 24px; text-align: center;
          align-content: center; background: var(--dsw-alias-bg-base); color: var(--dsw-alias-label-secondary);
        }
        .ts-source-preview footer span { flex: 1; min-width: min(100%, 9em); }
        .ts-source-preview footer a { color: var(--dsw-alias-brand-primary); padding: 5px 9px; }
        [data-ts-file-preview] { cursor: pointer; }
        [data-ts-file-preview]:is(:hover, :focus-visible) {
          outline: 2px solid var(--dsw-alias-brand-primary); outline-offset: -2px;
        }
        .ts-reply-files { display: flex; flex-wrap: wrap; gap: 8px; margin-block: 8px; }
        .ts-reply-files button {
          display: inline-flex; align-items: center; gap: 8px; max-width: 100%; padding: 8px 12px;
          border: 1px solid var(--dsw-alias-border-l1); border-radius: 10px; cursor: pointer;
          color: var(--dsw-alias-label-primary); background: var(--dsw-alias-bg-layer-1); font: inherit;
        }
        .ts-reply-files svg { flex: none; color: var(--dsw-alias-brand-primary); }
        .ts-reply-files span { overflow-wrap: anywhere; text-align: left; }
        .ts-reply-files button:is(:hover, :focus-visible) {
          border-color: var(--dsw-alias-brand-primary); background: var(--dsw-alias-interactive-bg-hover);
        }
        [data-ts-output] { cursor: pointer; color: var(--dsw-alias-brand-primary); text-decoration: underline; text-underline-offset: 3px; }
        @media (max-width: 480px), (max-height: 420px) {
          .ts-source-preview header, .ts-source-preview footer, .ts-source-preview nav { padding: 8px 12px; gap: 4px; }
        }
        .ts-source-preview footer { font-size: 13px; color: var(--dsw-alias-label-secondary); border-top: 1px solid var(--dsw-alias-border-l1); }
        .ts-source-preview footer button { color: var(--dsw-alias-brand-primary); }
        .tianshu-dsh-history-editing > :not(.tianshu-dsh-history-editor) { display: none !important; }
        .tianshu-dsh-history-editor {
          width: 100%; max-width: var(--dsh-composer-card-max-width, 100%);
          padding: 12px; box-sizing: border-box; border: 1px solid var(--dsw-alias-brand-primary);
          border-radius: 20px; background: var(--dsw-alias-bg-layer-1); color: var(--dsw-alias-label-primary);
          box-shadow: 0 2px 10px rgb(0 0 0 / 4%); text-align: left;
        }
        .tianshu-dsh-history-editor textarea {
          display: block; width: 100%; min-height: 56px; box-sizing: border-box; padding: 6px 4px;
          resize: none; overflow: auto; border: 0; outline: none; box-shadow: none;
          color: inherit; background: transparent; font: inherit; line-height: 1.6;
        }
        .tianshu-dsh-history-editor [role=alert] { color: var(--dsw-alias-state-error, #bd3838); font-size: 13px; padding: 4px; }
        .tianshu-dsh-history-editor-actions, .ts-history-versions, .ts-edit-files {
          display: flex; align-items: center; gap: 8px;
        }
        .tianshu-dsh-history-editor-actions { justify-content: flex-end; margin-top: 8px; }
        .tianshu-dsh-history-editor button, .ts-history-versions button {
          display: inline-flex; align-items: center; justify-content: center; color: inherit;
          border: 0; background: transparent; font: inherit; padding: 0; cursor: pointer;
        }
        .tianshu-dsh-history-editor-actions button {
          padding: 0 16px; min-height: 32px; border-radius: 18px; border: 1px solid var(--dsw-alias-border-l2);
        }
        .tianshu-dsh-history-editor-actions .ts-edit-upload { width: 32px; border: 0; padding: 0; }
        .tianshu-dsh-history-editor-actions button:hover, .ts-history-versions button:hover {
          background: var(--dsw-alias-interactive-bg-hover);
        }
        .tianshu-dsh-history-editor-actions button.primary {
          border-color: var(--dsw-alias-brand-primary); color: var(--dsw-alias-label-on-brand);
          background: var(--dsw-alias-brand-primary);
        }
        .ts-history-versions { font-size: 12px; color: var(--dsw-alias-label-secondary); white-space: nowrap; gap: 4px; }
        .ts-history-versions button { font-size: 18px; width: 24px; height: 24px; border-radius: 50%; }
        .tianshu-dsh-history-editor button:disabled, .ts-history-versions button:disabled { opacity: .45; cursor: default; }
        .ts-edit-files { flex-wrap: wrap; padding: 4px 4px 8px; gap: 12px; }
        .ts-edit-file {
          position: relative; display: flex; align-items: center; max-width: min(220px, 100%); height: 64px;
          border-radius: 12px; border: 1px solid var(--dsw-alias-border-l1); background: var(--dsw-alias-bg-layer-2);
        }
        .ts-edit-file > button[data-ts-file-preview] { min-width: 0; padding: 8px 12px; border-radius: 12px; display: block; text-align: left; }
        .ts-edit-file strong { display: block; white-space: nowrap; text-overflow: ellipsis; overflow: hidden; font-size: 14px; }
        .ts-edit-file small { color: var(--dsw-alias-label-secondary); font-size: 12px; }
        .ts-edit-file img { width: 64px; height: 64px; object-fit: cover; border-radius: 11px; }
        .ts-edit-file button.ts-tile-close { position: absolute; top: -6px; right: -6px; border-radius: 50%; width: 20px; height: 20px;
          background: var(--dsw-alias-label-primary); color: var(--dsw-alias-bg-layer-1); font-size: 15px; }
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
      const refreshUi = () => {
        markSendButtons()
        // 账号菜单通过 portal 挂在 body 下。隐藏整行并禁用按钮，让方向键也跳过反馈项。
        if (!document.querySelector('button[data-signed-out][aria-expanded="true"]')) return
        const feedback = document.querySelector('[role="menu"] [data-icon="dsw-icon-paper-plane-outline-regular"]')
          ?.closest('button[role="menuitem"]')
        if (feedback && !feedback.disabled) {
          feedback.disabled = true
          feedback.parentElement.hidden = true
        }
      }
      refreshUi()
      new MutationObserver(refreshUi).observe(document.body, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['aria-label', 'aria-expanded', 'title', 'data-sending', 'disabled'],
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
        hostTheme = message.theme
        applyThemeSnapshot()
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
    function insertContexts(input, result) {
      const items = result.quotes?.length ? result.quotes : [result.quote]
      for (const item of items) {
        if (!item?.text || !input?.insertQuote?.(item.text, item.summary)) return false
      }
      return true
    }

    function recoverSavedResponses(inputActions, sessionId) {
      for (const [id, saved] of returned) {
        if (saved.sessionId !== sessionId || received.has(id)) continue
        const draftKey = restoreComposerDraft(inputActions, sessionId)
        if (insertContexts(inputActions, saved)) {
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

    // DSH 将原子引用序列化为 Markdown blockquote。仅解析天枢生成的区块，
    // 其余用户引用交给内置的 message-quotes 处理。
    function contextPattern() {
      return /^> 天枢业务上下文[^\n]*\n> \x60{3}json\n(?:> [^\n]*\n)+?> \x60{3}(?=\s|$)/gm
    }

    function decodeContext(text) {
      if (!text) return null
      const clean = text.replace(/^> ?/gm, '')
      const start = clean.indexOf('\n\x60\x60\x60json\n')
      if (start < 0 || !clean.startsWith('天枢业务上下文')) return null
      try {
        const data = JSON.parse(clean.slice(start + 9, clean.lastIndexOf('\n\x60\x60\x60')))
        if (data.application !== 'tianshu' || !data.page || !Array.isArray(data.selection)) return null
        const selected = data.selection[0]
        return { data, label: selected?.label || data.page.title, title: data.page.title }
      } catch { return null }
    }

    function previewDialog(title) {
      const dialog = document.createElement('dialog')
      dialog.className = 'ts-source-preview'
      dialog.setAttribute('aria-label', title)
      const header = document.createElement('header')
      const caption = document.createElement('strong')
      caption.textContent = title
      const close = document.createElement('button')
      close.type = 'button'
      close.textContent = '×'
      close.setAttribute('aria-label', '关闭预览')
      close.onclick = () => dialog.close()
      header.append(caption, close)
      dialog.append(header)
      dialog.addEventListener('close', () => dialog.remove(), { once: true })
      dialog.addEventListener('click', event => {
        if (event.target !== dialog) return
        const rect = dialog.getBoundingClientRect()
        if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom)
          dialog.close()
      })
      document.body.append(dialog)
      return dialog
    }

    function previewImage(url, name) {
      const dialog = previewDialog(name)
      const image = document.createElement('img')
      image.src = url
      image.alt = name
      dialog.append(image)
      dialog.showModal()
    }

    // 历史引用也可能是手写文本。先在惰性模板中去掉导航、主动内容和资源属性，
    // 再交给无脚本、无同源权限的独立文档。不能把引用拼进 Harness 的 DOM。
    function webPreview(html, css, fit) {
      const template = document.createElement('template')
      template.innerHTML = html
      // HTML 附件可带有内嵌样式表，和引用的 CSS 一样只能在沙箱内生效。
      const embedded = Array.from(template.content.querySelectorAll('style'), node => node.textContent).join('\n')
      const attributes = /^(?:id|class|style|role|lang|dir|type|placeholder|disabled|checked|selected|readonly|colspan|rowspan|alt|aria-[\w-]+|viewBox|width|height|x[12]?|y[12]?|cx|cy|r|rx|ry|points|fill|stroke|stroke-width|stroke-linecap|stroke-linejoin|transform|d|preserveAspectRatio)$/i
      for (const node of template.content.querySelectorAll('*')) {
        if (/^(?:script|style|link|meta|base|iframe|frame|object|embed|portal|template|noscript|audio|video|source|track|use|image|foreignObject|animate.*|set|discard|math)$/i.test(node.localName)) {
          node.remove()
          continue
        }
        for (const attr of Array.from(node.attributes)) {
          if (!attributes.test(attr.name)) node.removeAttributeNode(attr)
        }
      }
      // referenceCode 的第一条规则描述根节点，不能把选中 div 的尺寸套到每个子 div。
      const root = /^\/\* 选中节点的计算样式 \*\/\s*[\w-]+\s*\{/
      const selected = root.test(css) && template.content.firstElementChild
      const styles = css.replace(root, '[data-ts-root] {') + '\n' + embedded
      const width = selected && Number(css.split('}', 1)[0].match(/\n\s*width:\s*([\d.]+)px;/)?.[1])
      const canFit = width > 0 && CSS.supports('zoom', 'calc(1px / 1px)')
      const layout = selected ? 'body{display:grid;justify-items:safe center;align-items:safe center;min-height:100vh}' +
        '[data-ts-root]{position:relative!important;inset:auto!important;margin:0!important}' : ''
      if (selected) {
        selected.setAttribute('data-ts-root', '')
        // 独立的单元格和行直接放进 body 会被 HTML 解析器丢弃。
        if (/^(?:th|td|tr|thead|tbody|tfoot)$/.test(selected.localName)) {
          const table = template.content.ownerDocument.createElement('table')
          selected.replaceWith(table)
          const parent = /^(?:th|td)$/.test(selected.localName) ? table.insertRow() : table
          parent.append(selected)
        }
      }
      const colors = getComputedStyle(document.body)
      const frame = document.createElement('iframe')
      frame.title = '网页预览'
      frame.setAttribute('sandbox', '')
      frame.referrerPolicy = 'no-referrer'
      const head = '<!doctype html><html><head><meta charset="utf-8">' +
        '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; base-uri \'none\'; form-action \'none\'">' +
        '<style>body{margin:0;padding:20px;box-sizing:border-box;color:' + colors.color + ';background:' + colors.backgroundColor +
        ';font:14px/1.5 system-ui,sans-serif}\n' + styles.replace(/<\/style/gi, '<\\/style') +
        '\n' + layout + '*{animation:none!important;transition:none!important}'
      const tail = '</style></head><body inert>' + template.innerHTML + '</body></html>'
      // 在子文档中按视口缩放，调整弹窗大小时保留滚动位置和已隔离的 DOM。
      fit.hidden = !canFit
      function render(fitted) {
        fit.textContent = fitted ? '原始大小' : '适应宽度'
        fit.onclick = () => render(!fitted)
        const zoom = fitted ? 'body{zoom:min(1,calc((100vw - 16px) / ' + (width + 40) + 'px))}' : ''
        frame.srcdoc = head + zoom + tail
      }
      render(canFit)
      return frame
    }

    function showSections(dialog, sections, truncated, actions = []) {
      const toolbar = document.createElement('nav')
      let body = document.createElement('pre')
      const fit = document.createElement('button')
      fit.type = 'button'
      const footer = document.createElement('footer')
      const stat = document.createElement('span')
      const copy = document.createElement('button')
      copy.type = 'button'
      copy.textContent = '复制内容'
      copy.onclick = async () => {
        try { await navigator.clipboard.writeText(body.textContent); copy.textContent = '已复制' }
        catch { copy.textContent = '请选中文字复制' }
      }
      footer.append(stat, fit, copy, ...actions)
      for (const [key, content, css] of sections) {
        if (!content) continue
        const tab = document.createElement('button')
        tab.type = 'button'
        tab.textContent = key
        tab.onclick = () => {
          for (const button of toolbar.children) button.setAttribute('aria-pressed', String(button === tab))
          const preview = css !== undefined
          fit.hidden = true
          fit.onclick = null
          const next = preview ? webPreview(content, css, fit) : document.createElement('pre')
          if (!preview) next.textContent = content
          body.replaceWith(next)
          body = next
          stat.textContent = (truncated ? '部分内容已截断 · ' : '') +
            (preview ? '静态预览 · 不运行脚本' : content.length.toLocaleString() + ' 字符')
          copy.hidden = preview
          copy.textContent = '复制内容'
        }
        toolbar.append(tab)
      }
      if (toolbar.childElementCount > 1) dialog.append(toolbar)
      dialog.append(body, footer)
      toolbar.firstElementChild.click()
    }

    function previewContext(quote) {
      const { data, label, title } = quote
      const blocks = data.selection.length ? data.selection : [data.page.actualData || {}]
      const collect = key => [...new Set(blocks.map(item => item?.[key]).filter(Boolean))].join('\n\n')
      const html = collect('html'), css = collect('css')
      const dialog = previewDialog(label === title ? title : title + ' · ' + label)
      showSections(dialog, [
        ['网页预览', html, css], ['HTML', html], ['CSS', css], ['JavaScript', collect('javascript')],
        ['完整上下文', JSON.stringify(data, null, 2)],
      ], data.truncated)
      dialog.showModal()
    }

    function ContextTag({ quote, remove }) {
      return h('span', { className: 'ts-context-tag' },
        h('button', { type: 'button', title: quote.title, onClick: () => previewContext(quote) }, quote.label),
        remove && h('button', { type: 'button', 'aria-label': '移除引用 ' + quote.label, onClick: remove }, '×'))
    }

    function registerMessageTags(ctx) {
      ctx.inject(['uiConversation'], scope => {
        scope.effect(() => scope.uiConversation.userText.register({
          id: 'tianshu-context', order: -20,
          match(text, from) {
            const pattern = contextPattern()
            pattern.lastIndex = from
            const match = pattern.exec(text)
            if (!match) return
            const quote = decodeContext(match[0])
            if (quote) return { id: 'tianshu-context', start: match.index, end: pattern.lastIndex, data: { text: match[0] } }
          },
        }), 'tianshu: message context')
      })
      ctx.slots.inject('conversation.user.text.node', () => ctx.slots.register({
        name: 'conversation.user.text.node', key: 'tianshu-context', priority: 100,
      }, ({ node }) => h(ContextTag, { quote: decodeContext(node.data.text) })))
    }

    function withoutQuotes(draft, selected) {
      const spans = draft.quotes.filter((_, index) => selected.has(index)).map(quote => ({
        ...quote, length: quote.length + Number(draft.text[quote.offset + quote.length] === ' '),
      }))
      const shift = item => ({ ...item, offset: item.offset - spans.reduce((n, span) =>
        span.offset < item.offset ? n + span.length : n, 0) })
      let text = draft.text
      for (const span of spans.reverse()) text = text.slice(0, span.offset) + text.slice(span.offset + span.length)
      return { ...draft, text, references: draft.references.map(shift),
        quotes: draft.quotes.filter((_, index) => !selected.has(index)).map(shift) }
    }

    // 标签仍是 Harness 的原子引用。删除时按语义草稿的偏移更新，不能把其余引用降级成纯文本。
    function useQuoteSelection(anchor, sessionId) {
      const [selection, setSelection] = useState(null)
      useEffect(() => {
        setSelection(null)
        const card = anchor.current?.closest('[data-composer-card]')
        const binding = runtime.get('sessions').binding(sessionId)
        if (!card || !binding) return
        const input = runtime.get('conversation').input.for(binding.ctx)
        const controller = new AbortController()
        const { signal } = controller
        const quotes = new Map()
        let selected = new Set(), drag, suppress = false
        const box = document.createElement('div')
        box.className = 'ts-source-selection'
        function clearDrag() { drag = undefined; box.remove() }
        function select(indices) {
          selected = indices
          for (const [element, q] of quotes) element.toggleAttribute('data-ts-selected', selected.has(q.index))
          setSelection(indices.size ? { count: indices.size, remove, clear: () => select(new Set()) } : null)
        }
        function remove() {
          const draft = input.draftSnapshot
          if (!draft?.quotes || !selected.size || input.state.getSnapshot().phase !== 'plain') return
          const next = withoutQuotes(draft, selected)
          select(new Set())
          input.setDraft(next)
          input.actions?.persistDraft?.()
          input.focus()
        }
        let snapshot
        function sync() {
          const draft = input.draftSnapshot
          if (draft !== snapshot) { snapshot = draft; select(new Set()) }
          quotes.clear()
          card.querySelectorAll('[data-composer-quote]').forEach((node, index) => {
            const item = draft?.quotes?.[index]
            if (!item?.text?.startsWith('天枢业务上下文')) return
            const label = item.summary?.body || item.summary?.title || '页面引用'
            node.dataset.tsQuote = ''
            node.setAttribute('title', '点击预览 · 拖动框选多个引用')
            const text = node.querySelector('[data-quote-preview-text]')
            text?.setAttribute('aria-label', '预览引用 ' + label)
            text?.setAttribute('role', 'button')
            text?.setAttribute('tabindex', '0')
            node.querySelector('button')?.setAttribute('aria-label', '移除引用 ' + label)
            quotes.set(node, { index, item })
          })
        }
        const observer = new MutationObserver(sync)
        observer.observe(card, { childList: true, subtree: true })
        const unsubscribe = input.state.subscribe(() => queueMicrotask(sync))
        sync()
        const listen = (node, event, handler) => node.addEventListener(event, handler, { capture: true, signal })
        const stop = event => { event.preventDefault(); event.stopPropagation() }
        listen(card, 'pointerdown', event => {
          if (event.button !== 0 || !quotes.size || event.target.closest('button')) return
          const tag = event.target.closest('[data-ts-quote]')
          if (!tag && !event.target.closest('[contenteditable=true]')) return
          suppress = false
          drag = { id: event.pointerId, x: event.clientX, y: event.clientY, tag, base: event.ctrlKey || event.metaKey ? selected : new Set() }
          if (tag) stop(event)
          else if (selected.size) select(new Set())
        })
        listen(window, 'pointermove', event => {
          if (!drag || drag.id !== event.pointerId || Math.hypot(event.clientX - drag.x, event.clientY - drag.y) < 5) return
          const left = Math.min(drag.x, event.clientX), right = Math.max(drag.x, event.clientX)
          const top = Math.min(drag.y, event.clientY), bottom = Math.max(drag.y, event.clientY)
          const hits = new Set(drag.base)
          for (const [node, q] of quotes) {
            const rect = node.getBoundingClientRect()
            if (rect.bottom >= top && rect.top <= bottom && rect.right >= left && rect.left <= right) hits.add(q.index)
          }
          if (!drag.tag && !box.isConnected && !hits.size) return
          stop(event)
          suppress = true
          if (!box.isConnected) document.body.append(box)
          Object.assign(box.style, { left: left + 'px', top: top + 'px', width: (right - left) + 'px', height: (bottom - top) + 'px' })
          select(hits)
        })
        listen(window, 'pointerup', event => {
          if (!drag || drag.id !== event.pointerId) return
          if (box.isConnected) { stop(event); window.getSelection()?.removeAllRanges() }
          clearDrag()
          setTimeout(() => { suppress = false }, 0)
        })
        listen(window, 'pointercancel', () => { clearDrag(); select(new Set()) })
        listen(window, 'blur', clearDrag)
        listen(card, 'click', event => {
          if (suppress) { stop(event); return }
          const q = quotes.get(event.target.closest('[data-ts-quote]'))
          if (!q || event.target.closest('button')) return
          stop(event)
          if (event.ctrlKey || event.metaKey) {
            const next = new Set(selected)
            if (!next.delete(q.index)) next.add(q.index)
            select(next)
          } else {
            const quote = decodeContext(q.item.text)
            if (quote) {
              select(new Set())
              previewContext(quote)
            }
          }
        })
        listen(window, 'keydown', event => {
          if (event.key === 'Escape' && (drag || selected.size)) { stop(event); clearDrag(); select(new Set()) }
          else if (selected.size && ['Delete', 'Backspace'].includes(event.key) && !event.target.closest('dialog,textarea,input')) {
            stop(event); remove()
          } else if (event.key === 'Enter' && event.target.closest('[data-ts-quote] [data-quote-preview-text]')) {
            stop(event); event.target.click()
          }
        })
        return () => { clearDrag(); controller.abort(); observer.disconnect(); unsubscribe() }
      }, [sessionId])
      return selection
    }

    // 只记录版本导航的 DSH 会话与消息主键。问题、附件和后续对话由各自的原生分支保存。
    let runtime
    const branchPrefix = 'tianshu:dsh:versions:'
    const links = new Map()
    function versionsFor(sessionId, messageId) {
      const key = branchPrefix + sessionId + ':' + messageId
      let rows = links.get(key)
      if (!rows) {
        try { rows = JSON.parse(localStorage.getItem(key) || '[]') } catch { return [] }
      }
      const sessions = runtime.get('sessions').list.getSnapshot()
      return Array.isArray(rows) ? rows.filter(row => row?.messageId && sessions.byId[row.sessionId]) : []
    }

    function rememberBranch(sessionId, messageId, childId, childMessage) {
      const existing = versionsFor(sessionId, messageId)
      const rows = [...(existing.length ? existing : [{ sessionId, messageId }]), { sessionId: childId, messageId: childMessage }]
      for (const row of rows) {
        const key = branchPrefix + row.sessionId + ':' + row.messageId
        links.set(key, rows)
        try { localStorage.setItem(key, JSON.stringify(rows)) } catch { /* 当前标签页仍能切换 */ }
      }
      window.dispatchEvent(new Event('tianshu:versions'))
    }

    function eventsOf(binding) {
      return binding.eventSource.getSnapshot().entries.filter(row => row.type === 'event').map(row => row.event)
    }

    function isUser(event) {
      return event.type === 'user/message' && event.data.source?.kind === 'user'
    }

    // atSeq 是包含边界的事件序号。不能把原问题的入队事件带进分支，否则会重复执行。
    function historyQuestion(events, messageId) {
      const index = events.findIndex(event => isUser(event) && event.data.id === messageId)
      if (index < 0) throw Error('当前消息还没有加载完成，请重新打开。')
      const before = events.slice(0, index)
      const previous = before.findLast(event => event.type === 'turn/end')
      const opening = before.findLast(event => event.type === 'turn/start')
      const enqueue = before.find(event => event.type === 'agent/inbox/spliced' &&
        event.data.inserted?.some(message => message.id === messageId))
      const first = Math.min(enqueue?.seq ?? Infinity, opening?.seq ?? Infinity)
      const atSeq = previous?.seq ?? (Number.isFinite(first) ? first - 1 : -1)
      if (atSeq < 0 || atSeq >= events[index].seq) throw Error('无法定位原问题之前的会话记录，未提交修改。')
      const parts = events[index].data.content
      const content = parts.filter(part => part.type === 'text').map(part => part.text).join('')
      const attachments = parts.filter(part => (part.type === 'image' || part.type === 'file') && part.attachment)
      return { atSeq, content, attachments }
    }

    async function readQuestion(binding, messageId) {
      const events = eventsOf(binding)
      const question = events.find(event => isUser(event) && event.data.id === messageId)
      if (question && binding.eventSource.getSnapshot().hasMore &&
        !events.some(event => event.type === 'turn/end' && event.seq < question.seq)) {
        await binding.session.loadThrough(0)
      }
      return historyQuestion(eventsOf(binding), messageId)
    }

    function attachmentLocation(ref) {
      const digest = /^sha256:([a-f0-9]{64})$/.exec(ref.attachmentId)?.[1]
      if (!digest) throw Error('附件标识无效')
      const ext = ref.name.match(/\.([a-z0-9]{1,16})$/i)?.[1] || 'bin'
      return { path: '/ai/attachments/' + digest + '.' + ext, digest }
    }

    async function originalFile(binding, part, signal) {
      const ref = part.attachment
      const image = part.type === 'image'
      let result
      if (image) result = await binding.session.readAttachment(ref)
      else {
        const { path, digest } = attachmentLocation(ref)
        result = await runtime.get('remote').workspaceFiles.readBytes(binding.sessionId, path, {}, signal)
        if (result.ok && (result.value.data.byteLength !== ref.bytes || result.value.version !== digest))
          throw Error('原文件已变更，请重新选择')
      }
      if (!result.ok) throw Error('原附件不可读，请检查 SFTP 权限或重新上传')
      const file = new File([result.value.data], ref.name || '图片', { type: image ? ref.mediaType : 'application/octet-stream' })
      return file
    }

    async function previewFile(binding, item) {
      const dialog = previewDialog(item.name)
      const state = document.createElement('p')
      state.className = 'ts-preview-state'
      state.setAttribute('role', 'status')
      state.textContent = '正在读取附件…'
      dialog.append(state)
      const controller = new AbortController()
      let objectUrl
      dialog.addEventListener('close', () => {
        controller.abort()
        if (objectUrl) URL.revokeObjectURL(objectUrl)
      }, { once: true })
      dialog.showModal()
      try {
        const file = item.file || await originalFile(binding, item.part, controller.signal)
        const limit = 128 * 1024
        const bytes = new Uint8Array(await file.slice(0, limit).arrayBuffer())
        if (!dialog.open) return
        const truncated = file.size > limit
        const download = document.createElement('a')
        download.download = file.name
        download.textContent = '下载文件'
        download.href = objectUrl = URL.createObjectURL(file.slice(0, file.size, 'application/octet-stream'))
        const actions = [download]
        const documentFile = /\.(?:pdf|docx?|xlsx?|pptx?)$/i.test(file.name)
        const uploads = runtime.get('conversation').fileUploads
        const upload = uploads.getSnapshot()[item.id]
        let ref = item.part?.attachment || upload?.file
        if (documentFile && upload?.status === 'uploading') {
          state.textContent = '上传完成后将在右侧打开…'
          await waitForUploads(uploads, [item.id], AbortSignal.any([controller.signal, AbortSignal.timeout(120000)]))
          if (!dialog.open) return
          ref = uploads.getSnapshot()[item.id]?.file
        }
        const sidebar = runtime.get('sidebarRight')
        let open
        if (sidebar && ref && !item.image && !/\.html?$/i.test(file.name)) {
          open = document.createElement('button')
          open.type = 'button'
          open.textContent = '在侧栏打开'
          open.onclick = async () => {
            open.disabled = true
            try {
              // 侧栏只接收当前会话已校验的附件地址，不把聊天文字或文件名当路径。
              if (item.file) await originalFile(binding, { type: 'file', attachment: ref }, controller.signal)
              if (!dialog.open) return
              if (runtime.get('sessions').binding(binding.sessionId) !== binding) throw Error('会话已切换')
              sidebar.openResource('dsh-resource://file/session/' + encodeURIComponent(binding.sessionId) + '/' + attachmentLocation(ref).path)
              dialog.close()
            } catch {
              open.textContent = '无法打开，请重试'
              open.disabled = false
            }
          }
          actions.unshift(open)
        }
        let text = ''
        try {
          const encoding = bytes[0] === 255 && bytes[1] === 254 ? 'utf-16le'
            : bytes[0] === 254 && bytes[1] === 255 ? 'utf-16be' : 'utf-8'
          text = new TextDecoder(encoding, { fatal: true }).decode(bytes, { stream: truncated })
        } catch { /* 非文本附件交给原生文档预览。 */ }
        if (documentFile || !text || /[\x00-\x08\x0b\x0e-\x1f]/.test(text)) {
          const footer = document.createElement('footer')
          footer.append(...actions)
          dialog.append(footer)
          state.textContent = !file.size ? '文件为空' : !documentFile ? '此文件无法直接显示，可下载后查看。'
            : open ? '正在右侧打开文档…' : '文档上传完成后可在右侧查看。'
          if (file.size && documentFile) open?.click()
          return
        }
        state.remove()
        const html = /\.html?$/i.test(file.name)
        showSections(dialog, html ? [['网页预览', text, ''], ['HTML', text]] : [['文本', text]], truncated, actions)
      } catch (failure) {
        state.textContent = failure.message || '无法读取此附件'
      }
    }

    // DSH 的普通文件卡片没有预览插槽。仅增强卡片正文，保留原生图片、重试、移除与上传。
    function useFileCards(anchor, sessionId, messageId) {
      useEffect(() => {
        const history = messageId !== undefined
        const root = anchor.current?.closest(history ? '[class*="_userRow"]' : '[data-composer-card]')
        const binding = runtime.get('sessions').binding(sessionId)
        if (!root || !binding) return
        const selector = history ? '[data-message-attachments] > span[title]'
          : '[role=group] > div > div[title]:has(> button[aria-label])'
        function sync() {
          for (const card of root.querySelectorAll(selector)) {
            // 上传错误时正文是 Harness 的重试按钮，文件顺序仍须计入该项。
            const trigger = history ? card : card.querySelector(':scope > span[aria-label]')
            if (!trigger || trigger.hasAttribute('data-ts-file-preview')) continue
            trigger.dataset.tsFilePreview = ''
            trigger.setAttribute('role', 'button')
            trigger.setAttribute('aria-label', '预览 ' + card.title)
            trigger.tabIndex = 0
          }
        }
        function activate(event) {
          if (event.type === 'keydown' && !['Enter', ' '].includes(event.key)) return
          const card = event.target.closest(selector)
          if (!card || event.target.closest('button') || (!history && !card.querySelector('[data-ts-file-preview]'))) return
          const index = Array.from(root.querySelectorAll(selector)).indexOf(card)
          let item
          if (history) {
            const row = eventsOf(binding).find(event => isUser(event) && event.data.id === messageId)
            const part = row?.data.content.filter(part => part.type === 'file' && part.attachment)[index]
            if (part) item = fileEntry(null, part)
          } else {
            const conversation = runtime.get('conversation')
            const ids = conversation.input.for(binding.ctx).state.getSnapshot().attachmentIds
            item = conversation.resolveDraftAttachments(ids).filter(entry => entry.kind === 'file')[index]
          }
          if (!item || (item.file?.name || item.name) !== card.title) return
          event.preventDefault()
          event.stopPropagation()
          void previewFile(binding, { ...item, name: card.title })
        }
        sync()
        const observer = history ? null : new MutationObserver(sync)
        observer?.observe(root, { subtree: true, childList: true })
        root.addEventListener('click', activate, true)
        root.addEventListener('keydown', activate, true)
        return () => {
          observer?.disconnect()
          root.removeEventListener('click', activate, true)
          root.removeEventListener('keydown', activate, true)
        }
      }, [sessionId, messageId])
    }

    // 只使用本轮成功写入或明确交付的文件，路径不从回复文字推断。
    function replyFiles(deliverables) {
      const files = new Map()
      for (const { path } of deliverables?.produced || []) files.set(path, false)
      for (const { path } of deliverables?.presented || []) files.set(path, true)
      const items = []
      const names = new Map()
      for (const [path, presented] of files) {
        if (typeof path !== 'string' || !path.startsWith('/ai/') || /[\\\x00-\x1f]/.test(path)) continue
        const parts = path.slice(4).split('/')
        if (parts.some(part => !part || part === '.' || part === '..')) continue
        const name = parts.at(-1)
        names.set(name, (names.get(name) || 0) + 1)
        items.push({ path, name, presented })
      }
      return items.map(item => ({ ...item, label: names.get(item.name) > 1 ? item.path : item.name }))
    }

    function ReplyFiles({ turn, openFile }) {
      const anchor = React.useRef(null)
      const data = turn.data.get('deliverables')
      const files = React.useMemo(() => replyFiles(data), [data])
      const number = turn.turn
      React.useLayoutEffect(() => {
        const flow = anchor.current?.closest('[data-chat-flow]')
        if (!flow || !Number.isInteger(number)) return
        const paths = new Map(files.flatMap(file => [[file.path, file.path], [file.label, file.path]]))
        // 原生 Markdown 链接和代码引用保留原交互。仅为独立的纯文件名补充操作，
        // 不改写正文、代码块或 React 的文本节点。
        const selector = '[data-chat-flow-kind="assistant-step"][data-chat-turn="' + number + '"] [data-text-interaction-source]'
        const nodes = []
        const controller = new AbortController()
        for (const block of flow.querySelectorAll(selector)) {
          if (block.closest('[data-streaming], [data-turn-process-member], [data-turn-process-inline]')) continue
          for (const node of block.querySelectorAll('strong, em, code, p, li, td')) {
            if (node.childElementCount || node.closest('button, a, pre, [role=button]') || node.matches('[role], [tabindex]')) continue
            const path = paths.get(node.textContent.trim())
            if (!path) continue
            node.dataset.tsOutput = ''
            node.setAttribute('role', 'button')
            node.tabIndex = 0
            const activate = event => {
              if (event.type === 'keydown' && !['Enter', ' '].includes(event.key)) return
              event.preventDefault()
              event.stopPropagation()
              openFile(path)
            }
            node.addEventListener('click', activate, { signal: controller.signal })
            node.addEventListener('keydown', activate, { signal: controller.signal })
            nodes.push(node)
          }
        }
        return () => {
          controller.abort()
          for (const node of nodes) {
            node.removeAttribute('data-ts-output')
            node.removeAttribute('role')
            node.removeAttribute('tabindex')
          }
        }
      }, [number, files, openFile])
      if (!files.length) return null
      // present 已由官方插件生成卡片。只为没有交付卡片的写入结果提供文件名按钮。
      const pending = files.filter(file => !file.presented)
      return h(React.Fragment, null, h('span', { hidden: true, ref: anchor }),
        pending.length > 0 && h('div', { className: 'ts-reply-files', role: 'group', 'aria-label': '本轮文件' },
          ...pending.map(({ path, label }) => h('button', {
            key: path, type: 'button', title: '在右侧打开 ' + path, onClick: () => openFile(path),
          }, h(Icon, { name: 'page' }), h('span', null, label)))))
    }

    function waitForUploads(store, ids, signal) {
      if (!ids.length) return Promise.resolve()
      return new Promise((resolve, reject) => {
        const finish = error => {
          unsubscribe()
          signal.removeEventListener('abort', cancel)
          if (error) reject(error)
          else resolve()
        }
        const cancel = () => finish(Error('附件上传已取消或超时'))
        const check = () => {
          const all = store.getSnapshot()
          const states = ids.map(id => all[id])
          const error = states.find(item => item?.status === 'error')
          if (error) finish(Error(error.message || '附件上传失败'))
          else if (states.every(item => item?.status === 'ready')) finish()
        }
        const unsubscribe = store.subscribe(check)
        signal.addEventListener('abort', cancel, { once: true })
        if (signal.aborted) cancel()
        else check()
      })
    }

    async function sendEditedQuestion(binding, messageId, edit, signal) {
      const sessions = runtime.get('sessions')
      const workspace = runtime.get('uiWorkspace')
      const conversation = runtime.get('conversation')
      if (sessions.binding(binding.sessionId) !== binding) throw Error('会话已切换，请重新打开编辑框')
      const files = await Promise.all(edit.files.map(item => item.file || originalFile(binding, item.part, signal)))
      signal.throwIfAborted()
      const { atSeq } = await readQuestion(binding, messageId)
      const childId = await workspace.forkSession(binding.sessionId, undefined, { atSeq })
      await sessions.using(childId, { source: 'draft', facets: { conversation: true } }, async reference => {
        const child = reference.binding
        const drafts = conversation.createDrafts(childId, files, true)
        const ids = drafts.map(draft => draft.id)
        let accepted = false
        try {
          await waitForUploads(conversation.fileUploads, ids, signal)
          signal.throwIfAborted()
          const outcome = await conversation.sendSession(child.session, edit.content, ids, 'queue', signal)
          if (outcome.kind !== 'success') throw Error('发送失败，请检查文件和网络后重试。')
          accepted = true
          const firstUser = () => eventsOf(child).find(event => event.seq > atSeq && isUser(event))
          if (!firstUser()) await new Promise(resolve => {
            const done = () => { clearTimeout(timer); unsubscribe(); resolve() }
            const unsubscribe = child.eventSource.subscribe(() => { if (firstUser()) done() })
            const timer = setTimeout(done, 8000)
            if (firstUser()) done()
          })
          const first = firstUser()
          if (first) rememberBranch(binding.sessionId, messageId, childId, first.data.id)
          workspace.openSession(childId)
        } finally {
          if (!accepted) conversation.releaseDraftAttachments(drafts)
        }
      })
    }

    function historyParts(content) {
      const quotes = []
      const text = content.replace(contextPattern(), block => {
        const quote = decodeContext(block)
        if (!quote) return block
        quotes.push({ ...quote, block })
        return ''
      })
      return { text: quotes.length ? text.trim() : text, quotes }
    }

    function fileEntry(file, part) {
      return { id: crypto.randomUUID(), file, part, name: file?.name || part.attachment.name || '图片',
        size: file?.size ?? part.attachment.bytes, image: file ? file.type.startsWith('image/') : part.type === 'image' }
    }

    function AttachmentTile({ binding, item, remove, locked }) {
      const [src, setSrc] = useState('')
      useEffect(() => {
        if (!item.image) return
        const controller = new AbortController()
        let url
        Promise.resolve(item.file || originalFile(binding, item.part, controller.signal)).then(file => {
          if (!controller.signal.aborted) {
            url = URL.createObjectURL(file)
            setSrc(url)
          }
        }).catch(() => { /* 无权限时保留文件名，发送前再次核实。 */ })
        return () => { controller.abort(); if (url) URL.revokeObjectURL(url) }
      }, [binding, item])
      return h('div', { className: 'ts-edit-file', title: item.name },
        src ? h('button', { type: 'button', onClick: () => previewImage(src, item.name), 'aria-label': '预览 ' + item.name },
          h('img', { src, alt: item.name })) : h('button', { type: 'button', 'data-ts-file-preview': '',
            'aria-label': '预览 ' + item.name, onClick: () => previewFile(binding, item) },
          h('strong', null, item.name), h('small', null,
          (item.name.split('.').at(-1) || '文件').toUpperCase() + ' · ' + (item.size < 1024 ? item.size + ' B' : Math.ceil(item.size / 1024) + ' KB'))),
        h('button', { type: 'button', className: 'ts-tile-close', 'aria-label': '移除附件 ' + item.name,
          disabled: locked, onClick: remove }, '×'))
    }

    function InlineEditor({ binding, messageId, initial, close }) {
      const [text, setText] = useState(initial.text)
      const [files, setFiles] = useState(initial.files)
      const [quotes, setQuotes] = useState(initial.quotes)
      const [sending, setSending] = useState(false)
      const [error, setError] = useState('')
      const picker = React.useRef(null)
      const input = React.useRef(null)
      const pending = React.useRef(null)
      React.useLayoutEffect(() => {
        const field = input.current
        field.style.height = 'auto'
        field.style.height = Math.min(field.scrollHeight, 320) + 'px'
      }, [text])
      useEffect(() => {
        input.current.focus()
        input.current.setSelectionRange(text.length, text.length)
        return () => pending.current?.abort()
      }, [])
      function add(items) {
        const added = Array.from(items, file => fileEntry(file))
        if (!sending) setFiles(old => [...old, ...added])
      }
      async function submit() {
        if (pending.current || (!text.trim() && !files.length && !quotes.length)) return
        setError('')
        setSending(true)
        pending.current = new AbortController()
        const signal = AbortSignal.any([pending.current.signal, AbortSignal.timeout(120000)])
        try {
          const content = [text, ...quotes.map(quote => quote.block)].filter(Boolean).join('\n\n')
          await sendEditedQuestion(binding, messageId, { content, files }, signal)
          close()
        } catch (failure) {
          setError(failure.message || '重新发送失败')
          setSending(false)
        } finally { pending.current = null }
      }
      return h('div', { className: 'tianshu-dsh-history-editor', role: 'group', 'aria-label': '编辑历史问题',
        onDragOver: event => event.preventDefault(),
        onDrop: event => { event.preventDefault(); event.stopPropagation(); add(event.dataTransfer.files) },
        onKeyDown: event => {
          event.stopPropagation()
          if (event.key === 'Escape' && !sending) close()
          if (event.target === input.current && event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) { event.preventDefault(); void submit() }
        } },
      files.length > 0 && h('div', { className: 'ts-edit-files' }, ...files.map(item => h(AttachmentTile, {
        key: item.id, binding, item, locked: sending, remove: () => setFiles(items => items.filter(f => f !== item)),
      }))),
      quotes.length > 0 && h('div', { className: 'ts-edit-files' }, ...quotes.map((quote, index) =>
        h(ContextTag, { key: index, quote, remove: () => setQuotes(items => items.filter(q => q !== quote)) }))),
      h('textarea', { ref: input, rows: 2, value: text, disabled: sending, 'aria-label': '编辑历史问题',
        placeholder: '编辑问题，Shift + Enter 换行', onChange: event => setText(event.target.value),
        onPaste: event => { if (event.clipboardData.files.length) { event.preventDefault(); event.stopPropagation(); add(event.clipboardData.files) } },
      }),
      error && h('div', { role: 'alert' }, error),
      h('div', { className: 'tianshu-dsh-history-editor-actions' },
        h('input', { type: 'file', multiple: true, hidden: true, ref: picker, onChange: event => {
          add(event.target.files)
          event.target.value = ''
        } }),
        h('button', { type: 'button', title: '上传附件', 'aria-label': '上传附件', className: 'ts-edit-upload',
          onClick: () => picker.current.click(), disabled: sending }, h(Icon, { name: 'paperclip' })),
        h('button', { type: 'button', onClick: close, disabled: sending }, '取消'),
        h('button', { type: 'button', className: 'primary', onClick: submit, disabled: sending || !(text.trim() || files.length || quotes.length) },
          sending ? '发送中…' : '发送')))
    }

    let activeHistoryEditor
    function HistoryEditAction({ sessionId, messageId }) {
      const [editing, setEditing] = useState(null)
      const [error, setError] = useState('')
      const [, refresh] = React.useReducer(i => i + 1, 0)
      const button = React.useRef(null)
      useFileCards(button, sessionId, messageId)
      const close = React.useCallback(() => {
        if (activeHistoryEditor === close) activeHistoryEditor = null
        setEditing(null)
      }, [])
      useEffect(() => {
        window.addEventListener('tianshu:versions', refresh)
        return () => {
          window.removeEventListener('tianshu:versions', refresh)
          if (activeHistoryEditor === close) activeHistoryEditor = null
        }
      }, [close])
      React.useLayoutEffect(() => {
        if (!editing) return
        const row = editing.row
        row.classList.add('tianshu-dsh-history-editing')
        return () => row.classList.remove('tianshu-dsh-history-editing')
      }, [editing])
      async function edit() {
        const row = button.current.closest('[class*="_userRow"]')
        const binding = runtime.get('sessions').binding(sessionId)
        setError('')
        try {
          if (!row || !binding || !ReactDOM?.createPortal) throw Error('无法定位原问题')
          const question = await readQuestion(binding, messageId)
          if (!row.isConnected) return
          activeHistoryEditor?.()
          activeHistoryEditor = close
          setEditing({ row, binding, ...historyParts(question.content), files: question.attachments.map(part => fileEntry(null, part)) })
        } catch (failure) { setError(failure.message) }
      }
      const versions = versionsFor(sessionId, messageId)
      const index = versions.findIndex(row => row.sessionId === sessionId && row.messageId === messageId)
      const step = delta => runtime.get('uiWorkspace').openSession(versions[index + delta].sessionId)
      return h(React.Fragment, null,
        h('button', { type: 'button', ref: button, className: 'tianshu-dsh-edit', 'aria-label': '编辑并重发', title: '编辑并重发', onClick: edit },
          h(Icon, { name: 'edit' })),
        error && h('span', { role: 'alert' }, error),
        index >= 0 && versions.length > 1 && h('span', { className: 'ts-history-versions', 'aria-label': '问题版本' },
          h('button', { type: 'button', 'aria-label': '上一版问题', disabled: index === 0, onClick: () => step(-1) }, '‹'),
          h('span', null, (index + 1) + ' / ' + versions.length),
          h('button', { type: 'button', 'aria-label': '下一版问题', disabled: index === versions.length - 1, onClick: () => step(1) }, '›')),
        editing && ReactDOM.createPortal(h(InlineEditor, { binding: editing.binding, messageId, initial: editing, close }), editing.row))
    }

    function Icon({ name }) {
      const common = { viewBox: '0 0 20 20', fill: 'none', stroke: 'currentColor', 'stroke-width': '1.6', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true' }
      const paths = {
        paperclip: [h('path', { key: 'clip', d: 'M7 10V5a3 3 0 0 1 6 0v8a5 5 0 0 1-10 0V6m7 0v7a1.5 1.5 0 0 1-3 0v-3' })],
        edit: [h('path', { key: 'edit', d: 'm4 12 9.5-9.5a1.4 1.4 0 0 1 2 0l2 2a1.4 1.4 0 0 1 0 2L8 16l-5 1zM12 4l4 4' })],
        target: [h('path', { key: 'box', 'stroke-dasharray': '2 2', d: 'M3 17V3h14v11' }), h('path', { key: 'cursor', d: 'M8 8l2 9 2.25-4.75L17 10zM12.5 12.5 18 18' })],
        page: [h('path', { key: 'page', d: 'M4 2h8l4 4v12H4z' }), h('path', { key: 'fold', d: 'M12 2v4h4M7 10h6M7 13.5h4' })],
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
          h('p', { style: { margin: '16px 0 18px', color: 'var(--dsw-alias-label-secondary, #5d6b85)', lineHeight: 1.6 } }, picking ? '选择页面后点击要引用的元素，按 Esc 取消。要引用节点或连线，请先在天枢打开对应设计器。' : '引用包含页面的 HTML、匹配样式和 JavaScript。点击标签可预览，拖动框选可批量删除。'),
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
      const anchor = React.useRef(null)
      const selection = useQuoteSelection(anchor, sessionId)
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
        if (insertContexts(inputActions, result)) {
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
        const pages = Array.isArray(result.pages) ? result.pages : []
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
        consumeQuote(result)
      }

      return h('div', { ref: anchor, className: 'tianshu-context-controls', style: { position: 'relative', display: 'flex', alignItems: 'center', gap: '4px' } }, [
        selection && h('span', { className: 'ts-selection-actions' },
          h('button', { type: 'button', onClick: selection.remove }, '删除选中 (' + selection.count + ')'),
          h('button', { type: 'button', onClick: selection.clear }, '取消选择')),
        !selection && h(SplitButton, { label: '点选元素', icon: 'target', title: '点选或框选元素，引用 HTML、样式与 JavaScript', disabled: Boolean(busy), expanded: dialog?.mode === 'pick', onClick: pick, onMenu: () => openPageDialog('pick') }),
        !selection && h(SplitButton, { label: '引用页面', icon: 'page', title: '选择当前或已打开的天枢业务页面', disabled: Boolean(busy), expanded: dialog?.mode === 'reference', onClick: () => openPageDialog('reference'), onMenu: () => openPageDialog('reference') }),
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
            if (!insertContexts(input, result)) throw Error('当前对话正在发送，不能加入新的页面引用。')
            clearSavedResponse(result.requestId)
          },
        },
      })
    }

    return {
      inject: ['slots', 'sessions', 'conversation', 'uiWorkspace', 'remote', 'remote.workspaceFiles'],
      apply(ctx) {
        runtime = ctx
        registerMessageTags(ctx)
        installUiCustomization()
        if (window.parent !== window) {
          // 等原生 ThemePresenter 应用字号和基础色板后，再同步天枢的语义色。
          ctx.on('theme/change', () => queueMicrotask(applyThemeSnapshot))
          window.parent.postMessage({ channel, type: 'ready' }, '*')
        }
        ctx.slots.inject('conversation.input.left', () => ctx.slots.register({
          name: 'conversation.input.left',
          id: 'dsh-tianshu-context',
          order: 30,
        }, function ComposerTools(props) {
          const anchor = React.useRef(null)
          useFileCards(anchor, props.sessionId)
          return h(React.Fragment, null, h('span', { ref: anchor, hidden: true }),
            window.parent !== window && h(TianshuContextControls, props))
        }))
        ctx.slots.inject('conversation.chat.turnTail', () => ctx.slots.register({
          name: 'conversation.chat.turnTail', id: 'dsh-tianshu-reply-files', order: 30,
        }, ReplyFiles))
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
            '选择天枢页面并将代码加入当前消息',
            'reference',
          ), 'dsh-tianshu-context: /tianshu-page')
        })
      },
    }
  },
})
