// MCP 预注册公共客户端，授权码和 PKCE 验证串仅用于单次握手。
import { endpoint, checkedFetch, asJSON } from './http.js'

export const localOrigin = 'http://127.0.0.1:18761'
export function callbackURL(locationURL) {
  const page = new URL(locationURL)
  if (page.protocol === 'file:') return ''
  endpoint(page.origin)
  return new URL('oauth-callback.html', page).href
}
function metadataURL(input, kind) {
  const url = endpoint(input)
  url.pathname = '/.well-known/' + kind + (url.pathname === '/' ? '' : url.pathname.replace(/\/$/, ''))
  return url.href
}
async function metadata(urls, signal) {
  let error
  for (const url of new Set(urls)) {
    try {
      const response = await checkedFetch(url, { headers: { Accept: 'application/json' }, signal })
      return await asJSON(response)
    } catch (e) {
      error = e
      if (signal.aborted) break
    }
  }
  throw error
}
function safeEndpoint(raw, resource) {
  const url = endpoint(raw)
  if (resource.protocol === 'https:' && url.protocol !== 'https:')
    throw Error('HTTPS 服务必须使用 HTTPS 授权端点。')
  return url
}
export async function discoverOAuth(input, signal) {
  const resource = endpoint(input)
  const meta = await metadata(
    [metadataURL(input, 'oauth-protected-resource'), metadataURL(resource.origin, 'oauth-protected-resource')],
    signal,
  )
  if (!meta?.resource || endpoint(meta.resource).href !== resource.href)
    throw Error('资源元数据与所填 MCP 地址不一致。')
  if (!Array.isArray(meta.authorization_servers) || !meta.authorization_servers.length)
    throw Error('服务未声明授权服务器。')
  const issuer = meta.authorization_servers[0]
  const authority = safeEndpoint(issuer, resource)
  const doc = await metadata(
    [
      metadataURL(issuer, 'oauth-authorization-server'),
      metadataURL(issuer, 'openid-configuration'),
      authority.href.replace(/\/$/, '') + '/.well-known/openid-configuration',
    ],
    signal,
  )
  if (doc?.issuer !== issuer) throw Error('授权服务器签发方与资源声明不匹配。')
  if (!doc.code_challenge_methods_supported?.includes('S256')) throw Error('授权服务器未声明支持 PKCE S256。')
  if (doc.response_types_supported && !doc.response_types_supported.includes('code'))
    throw Error('授权服务器不支持授权码。')
  return {
    resource: resource.href,
    issuer,
    authorization: safeEndpoint(doc.authorization_endpoint, resource).href,
    token: safeEndpoint(doc.token_endpoint, resource).href,
    requireIssuer: doc.authorization_response_iss_parameter_supported === true,
    scopes: Array.isArray(meta.scopes_supported) ? meta.scopes_supported.filter((s) => typeof s === 'string') : [],
  }
}
function base64url(bytes) {
  return btoa(String.fromCharCode(...bytes))
    .replaceAll('+', '-')
    .replaceAll('/', '_')
    .replace(/=+$/, '')
}
export async function authorizationRequest(metadata, clientId, scope, redirect) {
  const state = base64url(crypto.getRandomValues(new Uint8Array(32)))
  const verifier = base64url(crypto.getRandomValues(new Uint8Array(32)))
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier))
  const url = new URL(metadata.authorization)
  const params = {
    client_id: clientId,
    response_type: 'code',
    redirect_uri: redirect,
    resource: metadata.resource,
    state,
    code_challenge: base64url(new Uint8Array(digest)),
    code_challenge_method: 'S256',
  }
  if (scope) params.scope = scope
  url.search = new URLSearchParams(params).toString()
  return { url: url.href, state, verifier, ...metadata, clientId, redirect }
}
export function verifyCallback(result, transaction) {
  if (!result || result.state !== transaction.state || result.invalid)
    throw Error('OAuth 回调校验失败，请重新授权。')
  if ((transaction.requireIssuer || result.iss != null) && result.iss !== transaction.issuer)
    throw Error('OAuth 回调签发方不匹配。')
  if (result.error) throw Error('授权被拒绝或取消。')
  if (typeof result.code !== 'string' || !result.code) throw Error('未收到有效的授权码。')
  return result.code
}
function waitForCode(popup, transaction, signal) {
  return new Promise((resolve, reject) => {
    const channel = new BroadcastChannel('tianshu-oauth-' + transaction.state)
    const timer = setInterval(() => {
      if (popup.closed) finish(Error('授权窗口已关闭。'))
    }, 500)
    const cancel = () => finish(Error('授权已取消或超时，请重新发起。'))
    function finish(error, code) {
      clearInterval(timer)
      channel.close()
      signal.removeEventListener('abort', cancel)
      if (error) reject(error)
      else resolve(code)
    }
    if (signal.aborted) return cancel()
    signal.addEventListener('abort', cancel, { once: true })
    channel.onmessage = (event) => {
      try {
        finish(null, verifyCallback(event.data, transaction))
      } catch (e) {
        finish(e)
      }
    }
    try {
      popup.location.replace(transaction.url)
    } catch {
      finish(Error('无法打开授权地址。'))
    }
  })
}
export async function oauthToken(metadata, form, redirect, signal) {
  if (!redirect) throw Error('请先通过本地 HTTP 预览进行授权。')
  if (!form.clientId.trim() || metadata?.resource !== endpoint(form.url).href)
    throw Error('请填写 Client ID 并先发现授权服务。')
  const popup = window.open('about:blank', '_blank', 'popup,width=580,height=760')
  if (!popup) throw Error('浏览器阻止了授权弹窗，请允许当前站点打开弹窗。')
  popup.opener = null
  const transaction = await authorizationRequest(metadata, form.clientId.trim(), form.scope.trim(), redirect)
  let code
  try {
    code = await waitForCode(popup, transaction, signal)
  } finally {
    popup.close()
  }
  const body = new URLSearchParams({
    grant_type: 'authorization_code',
    client_id: transaction.clientId,
    redirect_uri: transaction.redirect,
    code,
    code_verifier: transaction.verifier,
    resource: transaction.resource,
  })
  const result = await asJSON(
    await checkedFetch(transaction.token, {
      method: 'POST',
      body,
      signal,
      headers: { Accept: 'application/json' },
    }),
  )
  if (
    typeof result.access_token !== 'string' ||
    !result.access_token ||
    result.token_type?.toLowerCase() !== 'bearer'
  )
    throw Error('令牌响应无效或不支持 Bearer。')
  return result.access_token
}
