// 仅在 Univer Viewer 自己的 frame 中适配原生 HTTP 和 WS 路径。
;(() => {
  const root = location.pathname.slice(0, location.pathname.lastIndexOf('/'))
  const file = new URLSearchParams(location.search).get('file')
  const prefix = '/uf/' + file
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
