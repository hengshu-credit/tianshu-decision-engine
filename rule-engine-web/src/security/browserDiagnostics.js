// 只发固定错误类型和路由名称。异常消息、脚本地址、查询参数和用户输入都留在浏览器。
export function installBrowserDiagnostics(router, target = window) {
  function report(kind, error) {
    try {
      const headers = { 'X-Tianshu-Error': kind }
      const page = router.currentRoute.value.name
      if (typeof page === 'string' && /^[a-zA-Z][a-zA-Z0-9_-]{0,63}$/.test(page)) {
        headers['X-Tianshu-View'] = page
      }
      const id = error?.response?.headers?.['x-tianshu-request-id']
      if (/^[a-f0-9]{32}$/.test(id)) headers['X-Tianshu-Related'] = id
      target.fetch('/api/_tianshu/browser-error', {
        method: 'POST', headers, keepalive: true, credentials: 'omit', referrerPolicy: 'no-referrer'
      }).catch(() => {})
    } catch { /* 诊断不可用时保留原页面异常和浏览器行为。 */ }
  }
  const onError = event => report(event.target === target ? 'SCRIPT_ERROR' : 'RESOURCE_ERROR', event.error)
  const onRejection = event => report('UNHANDLED_REJECTION', event.reason)
  target.addEventListener('error', onError, true)
  target.addEventListener('unhandledrejection', onRejection)
  return () => {
    target.removeEventListener('error', onError, true)
    target.removeEventListener('unhandledrejection', onRejection)
  }
}
