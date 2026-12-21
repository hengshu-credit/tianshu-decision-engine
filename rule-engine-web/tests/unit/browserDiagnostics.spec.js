import { expect, it, vi } from 'vitest'
import { installBrowserDiagnostics } from '@/security/browserDiagnostics'

it('关联失败请求且不上传异常正文、查询串和凭据，卸载后停止采集', async () => {
  const target = new EventTarget()
  target.fetch = vi.fn().mockRejectedValue(new Error('离线'))
  const stop = installBrowserDiagnostics({ currentRoute: { value: { name: 'RuleTest', fullPath: '/test?token=secret' } } }, target)
  const id = '0123456789abcdef0123456789abcdef'
  const rejection = Object.assign(new Event('unhandledrejection'), {
    reason: { message: 'secret', response: { headers: { 'x-tianshu-request-id': id, authorization: 'secret' } } }
  })
  target.dispatchEvent(rejection)
  await Promise.resolve()
  expect(target.fetch).toHaveBeenCalledWith('/api/_tianshu/browser-error', {
    method: 'POST', credentials: 'omit', referrerPolicy: 'no-referrer', keepalive: true,
    headers: { 'X-Tianshu-Error': 'UNHANDLED_REJECTION', 'X-Tianshu-View': 'RuleTest', 'X-Tianshu-Related': id }
  })
  stop()
  target.dispatchEvent(rejection)
  expect(target.fetch).toHaveBeenCalledTimes(1)
})
