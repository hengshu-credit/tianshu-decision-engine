// 仅在 Univer Viewer 自己的 frame 中适配原生 HTTP 和 WS 路径。
;(() => {
  const root = location.pathname.slice(0, location.pathname.lastIndexOf('/'))
  const file = '__TS_OFFICE_FILE_KEY__'
  const prefix = '/uf/' + file
  const themeStyleId = 'tianshu-office-theme'
  const toastStyleId = 'tianshu-office-toast'
  const closeButtonId = 'tianshu-office-close'
  const themePropertyMap = {
    '--univer-primary-50': '--el-color-primary-light-9',
    '--univer-primary-100': '--el-color-primary-light-8',
    '--univer-primary-200': '--el-color-primary-light-7',
    '--univer-primary-300': '--el-color-primary-light-5',
    '--univer-primary-400': '--el-color-primary-light-3',
    '--univer-primary-500': '--el-color-primary',
    '--univer-primary-600': '--el-color-primary-dark-1',
    '--univer-primary-700': '--el-color-primary-dark-2',
    '--univer-primary-800': '--el-color-primary-dark-2',
    '--univer-primary-900': '--el-color-primary-dark-2',
    '--univer-gray-0': '--tianshu-bg-surface',
    '--univer-gray-50': '--tianshu-bg-soft',
    '--univer-gray-100': '--tianshu-bg-muted',
    '--univer-gray-200': '--tianshu-border-subtle',
    '--univer-gray-300': '--tianshu-border',
    '--univer-gray-400': '--tianshu-text-tertiary',
    '--univer-gray-500': '--tianshu-text-secondary',
    '--univer-gray-600': '--tianshu-text-secondary',
    '--univer-gray-700': '--tianshu-text-primary',
    '--univer-gray-800': '--tianshu-text-primary',
    '--univer-gray-900': '--tianshu-text-primary',
    '--univer-gray-1000': '--tianshu-text-primary',
    '--univer-gray-950': '--tianshu-text-primary',
  }
  function parentRoot() {
    try {
      return window.parent === window ? null : window.parent.document.documentElement
    } catch {
      return null
    }
  }
  function readThemeValue(styles, name, fallback) {
    const value = styles?.getPropertyValue(name)?.trim()
    return value || fallback
  }
  function syncProductTheme() {
    const host = parentRoot()
    if (!host) return
    const root = document.documentElement
    const styles = getComputedStyle(host)
    const dark = host.dataset.theme === 'dark'
    root.classList.toggle('gateway-dark', dark)
    root.classList.toggle('univer-dark', dark)
    root.style.colorScheme = dark ? 'dark' : 'light'
    try {
      localStorage.setItem('univer-collab-client-appearance', dark ? 'dark' : 'light')
    } catch {}
    for (const [target, source] of Object.entries(themePropertyMap)) {
      const value = readThemeValue(styles, source, '')
      if (value) root.style.setProperty(target, value)
    }
    for (const [target, source] of Object.entries({
      '--univer-sidebar-background': '--tianshu-bg-elevated',
      '--univer-sidebar-foreground': '--tianshu-text-primary',
      '--univer-brand-foreground': '--tianshu-brand-foreground',
    })) {
      const value = readThemeValue(styles, source, '')
      if (value) root.style.setProperty(target, value)
    }
  }
  function installProductChromeStyle() {
    if (document.getElementById(themeStyleId)) return
    const style = document.createElement('style')
    style.id = themeStyleId
    style.textContent = `
      :root, body, #app {
        color: var(--univer-gray-700, #172033);
        background: var(--univer-gray-50, #f8fafc);
      }
      [data-u-comp*='sidebar'], [data-u-comp*='panel'], [data-u-comp*='toolbar'],
      [class*='sidebar'], [class*='panel'], [class*='toolbar'] {
        color: var(--univer-gray-700, #172033) !important;
        border-color: var(--univer-gray-200, #e2e8f0) !important;
      }
      [data-u-comp*='sidebar'], [data-u-comp*='panel'], [data-u-comp*='menu'],
      [data-u-comp*='dropdown'], [role='dialog'], [role='menu'], [role='listbox'] {
        background: var(--univer-gray-0, #fff) !important;
      }
      [data-u-comp*='toolbar'] { background: var(--univer-gray-50, #f8fafc) !important; }
      [data-u-comp*='sidebar'] *, [data-u-comp*='panel'] *, [data-u-comp*='toolbar'] *,
      [role='dialog'] *, [role='menu'] *, [role='listbox'] * {
        color: inherit;
      }
      button:disabled, [aria-disabled='true'] { color: var(--univer-gray-400, #94a3b8) !important; }
      .settings-row { display: none !important; }
      [data-u-comp='toaster'] > li {
        color: var(--univer-gray-700, #172033) !important;
        background: var(--univer-gray-0, #fff) !important;
        border: 1px solid var(--univer-gray-200, #e2e8f0) !important;
        box-shadow: 0 8px 24px rgb(15 23 42 / 14%) !important;
      }
      #${closeButtonId} {
        position: fixed;
        z-index: 2147483000;
        top: 12px;
        right: 12px;
        min-width: 64px;
        height: 32px;
        padding: 0 10px;
        border: 1px solid var(--univer-gray-300, #cbd5e1);
        border-radius: 8px;
        color: var(--univer-gray-700, #172033);
        background: var(--univer-gray-0, #fff);
        box-shadow: 0 2px 8px rgb(15 23 42 / 16%);
        cursor: pointer;
        font: 500 13px/1 inherit;
      }
      #${closeButtonId}:hover, #${closeButtonId}:focus-visible {
        color: var(--univer-primary-700, #4338ca);
        border-color: var(--univer-primary-500, #6366f1);
        background: var(--univer-primary-50, #eef2ff);
        outline: none;
      }
      .univer-dark #${closeButtonId}, .gateway-dark #${closeButtonId} {
        color: var(--univer-gray-700, #edf2ff);
        background: var(--univer-gray-100, #151d31);
        border-color: var(--univer-gray-300, #34415d);
      }
    `
    document.head.appendChild(style)
  }
  function installCloseButton() {
    if (document.getElementById(closeButtonId) || !document.body) return
    const button = document.createElement('button')
    button.id = closeButtonId
    button.type = 'button'
    button.textContent = '关闭面板'
    button.title = '关闭 Office 面板'
    button.setAttribute('aria-label', '关闭 Office 面板')
    button.addEventListener('click', () => {
      try {
        window.parent.postMessage({ source: 'tianshu-office-viewer', type: 'close' }, location.origin)
      } catch {}
    })
    document.body.appendChild(button)
  }
  function forwardToast(item) {
    if (!(item instanceof Element) || item.dataset.tianshuForwarded === 'true') return
    const message = (item.querySelector('[data-content]')?.textContent || item.textContent || '').trim()
    if (!message) return
    item.dataset.tianshuForwarded = 'true'
    try {
      window.parent.postMessage(
        {
          source: 'tianshu-office-viewer',
          type: 'message',
          level: item.getAttribute('data-type') || 'info',
          message,
        },
        location.origin,
      )
    } catch {}
  }
  function bridgeProductToasts() {
    const toaster = document.querySelector('[data-u-comp="toaster"]')
    if (!toaster) return
    toaster.querySelectorAll(':scope > li[data-styled="true"]').forEach(forwardToast)
    if (toaster.dataset.tianshuObserver === 'true') return
    toaster.dataset.tianshuObserver = 'true'
    new MutationObserver(() => {
      toaster.querySelectorAll(':scope > li[data-styled="true"]').forEach(forwardToast)
    }).observe(toaster, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['data-styled', 'data-type', 'data-visible'],
    })
  }
  function hideProductToast() {
    if (document.getElementById(toastStyleId)) return
    const style = document.createElement('style')
    style.id = toastStyleId
    style.textContent = '[data-u-comp="toaster"] > li[data-tianshu-forwarded="true"]{display:none!important}'
    document.head.appendChild(style)
  }
  function syncProductChrome() {
    syncProductTheme()
    installProductChromeStyle()
    installCloseButton()
    hideProductToast()
    bridgeProductToasts()
  }
  document.addEventListener('DOMContentLoaded', syncProductChrome, { once: true })
  window.addEventListener('load', syncProductChrome, { once: true })
  try {
    window.parent.addEventListener('tianshu-theme-change', syncProductChrome)
  } catch {}
  const themeTimer = window.setInterval(syncProductChrome, 500)
  window.setTimeout(() => window.clearInterval(themeTimer), 10000)
  function map(raw) {
    const url = new URL(raw, location.href)
    if (url.origin !== location.origin) throw Error('Office 仅允许同源请求')
    if (url.pathname === prefix || url.pathname.startsWith(prefix + '/')) {
      url.pathname = root + '/data' + url.pathname.slice(prefix.length)
    } else if (url.pathname.startsWith('/univer-viewer/assets/')) {
      url.pathname = root + url.pathname.slice('/univer-viewer'.length)
    } else if (!url.pathname.startsWith(root + '/')) throw Error('未知 Office 请求')
    return url.href
  }
  const fetch = window.fetch.bind(window)
  // Viewer 的按需语言包会用绝对路径创建 modulepreload 链接。
  const href = Object.getOwnPropertyDescriptor(HTMLLinkElement.prototype, 'href')
  Object.defineProperty(HTMLLinkElement.prototype, 'href', {
    ...href,
    set(value) {
      const url = new URL(value, location.href)
      href.set.call(
        this,
        url.origin === location.origin && url.pathname.startsWith('/univer-viewer/assets/')
          ? map(value)
          : value,
      )
    },
  })
  window.fetch = (input, init) => {
    if (input instanceof Request) return fetch(new Request(map(input.url), input), init)
    if (String(input).startsWith('blob:') || String(input).startsWith('data:')) return fetch(input, init)
    return fetch(map(input), init)
  }
  const open = XMLHttpRequest.prototype.open
  XMLHttpRequest.prototype.open = function (method, url, ...args) {
    return open.call(this, method, map(url), ...args)
  }
  window.WebSocket = class extends WebSocket {
    constructor(raw, protocols) {
      const url = new URL(raw)
      const target = url.pathname === '/univer-viewer/ws' ? url.searchParams.get('target') : url.pathname
      const channel =
        target === prefix + '/events'
          ? 'events'
          : target === prefix + '/universer-api/comb/connect'
            ? 'comb'
            : ''
      if (!channel) throw Error('未知 Office 通道')
      url.searchParams.delete('target')
      url.pathname = root + '/socket/' + channel
      url.host = location.host
      url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
      super(url, protocols)
    }
  }
})()
