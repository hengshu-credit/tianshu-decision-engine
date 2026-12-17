import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'
import { operationPagePath } from '@/security/operationActivity'
import { PLATFORM_CODES, PLATFORM_SUCCESS_CODE, platformResponseMessage, acceptsExecutionFailure, isPlatformResponse } from '@/utils/platformResponse'

const REQUEST_ERROR_DEDUPE_MS = 1500
const recentRequestErrors = new Map()

/** 调用页面捕获异常后据此决定是否还需提示，同一错误被全局去重时也会返回 true。 */
export function isRequestErrorNotified(error) {
  return Boolean(error && error.requestErrorNotified)
}

/**
 * 集中处理错误通知。inlineError 让局部面板自行显示错误，登录失效仍走全局处理。
 * 同一文案在短时间内只弹一次，先标记错误再去重，避免调用页面补弹。
 *
 * @param {string} message 已结合平台码和本次原因生成的提示
 * @param {Error} [error] 关联请求异常，记录 requestErrorNotified 供页面读取
 */
function showRequestError(message, error) {
  // 局部查询面板负责重试和错误反馈。会话失效跳转后仍需全局提示。
  if (error?.config?.inlineError && error.response?.status !== 401 &&
      ![PLATFORM_CODES.LOGIN_REQUIRED.code, PLATFORM_CODES.TOKEN_INVALID.code].includes(error.code)) return
  if (error) error.requestErrorNotified = true
  const text = message || '请求失败'
  const now = Date.now()
  for (const [recentText, shownAt] of recentRequestErrors) {
    if (now - shownAt >= REQUEST_ERROR_DEDUPE_MS) {
      recentRequestErrors.delete(recentText)
    }
  }
  if (recentRequestErrors.has(text)) return
  recentRequestErrors.set(text, now)
  if (error?.response?.data?.data?.errorCode === 'GOVERNANCE_NO_CHANGES') ElMessage.info(error.response.data.detail || text)
  else ElMessage.error(text)
}

// 控制台 API 统一从 /api 发起并携带会话。业务模块传相对路径，例如 /rule/definition/list。
const service = axios.create({
  baseURL: '/api',
  timeout: 15000,
  withCredentials: true
})

// 记录发起操作的页面。仅清理查询参数中的空值，保留请求体中有业务含义的 null。
service.interceptors.request.use(config => {
  const pagePath = operationPagePath(router.currentRoute.value)
  if (pagePath && pagePath !== '/login') config.headers['X-Console-Page'] = encodeURI(pagePath)
  // 过滤 params 中的 null/undefined，避免被 axios 序列化为字面量 "null" 导致后端 Long 类型转换失败
  if (config.params) {
    Object.keys(config.params).forEach(key => {
      if (config.params[key] === null || config.params[key] === undefined) {
        delete config.params[key]
      }
    })
  }
  return config
}, error => Promise.reject(error))

/**
 * 统一普通响应和 HTTP 异常两条路径。JSON 请求返回平台响应体，页面通过 response.data 读取业务值。
 * 下载成功保留 Axios 响应供读取文件头。显式设置 acceptExecutionFailure 的测试请求，
 * 只有符合平台约定的失败结果才会正常返回，页面仍需检查 success 并展示诊断。
 */
service.interceptors.response.use(
  response => {
    if (response.config && response.config.responseType === 'blob') {
      return response
    }
    const res = response.data || {}
    if (!isPlatformResponse(res, response.status)) {
      const error = Object.assign(new Error(PLATFORM_CODES.UPSTREAM_RESPONSE_INVALID.message), {
        code: PLATFORM_CODES.UPSTREAM_RESPONSE_INVALID.code, response, config: response.config,
      })
      showRequestError(error.message, error)
      return Promise.reject(error)
    }
    const reqUrl = (response.config && response.config.url) || ''
    if ([PLATFORM_CODES.LOGIN_REQUIRED.code, PLATFORM_CODES.TOKEN_INVALID.code].includes(res.code)) {
      import('@/security/permissionState').then(({ clearCurrentUser }) => clearCurrentUser())
      if (reqUrl.includes('/auth/console/login')) {
        const error = new Error(platformResponseMessage(res, '登录失败'))
        Object.assign(error, { code: res.code, response, config: response.config })
        showRequestError(error.message, error)
        return Promise.reject(error)
      }
      if (router.currentRoute.value.path !== '/login') {
        router.replace({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
      }
      const error = new Error(platformResponseMessage(res, '未登录'))
      Object.assign(error, { code: res.code, response, config: response.config })
      showRequestError(error.message, error)
      return Promise.reject(error)
    }
    if (acceptsExecutionFailure(response.config, res)) return res
    if (res.code !== PLATFORM_SUCCESS_CODE) {
      const error = new Error(platformResponseMessage(res))
      error.code = res.code
      error.response = response
      error.config = response.config
      showRequestError(error.message, error)
      return Promise.reject(error)
    }
    return res
  },
  async error => {
    const status = error.response && error.response.status
    const url = (error.config && error.config.url) || ''
    let data = error.response && error.response.data
    if (data instanceof Blob && /json/i.test(data.type)) {
      try {
        const text = await new Promise((resolve, reject) => {
          const reader = new FileReader()
          reader.onload = () => resolve(reader.result)
          reader.onerror = () => reject(reader.error)
          reader.readAsText(data)
        })
        data = JSON.parse(text)
        error.response.data = data
      } catch { /* 非 JSON 下载错误仍使用网络错误信息。 */ }
    }
    if (data != null && !isPlatformResponse(data, status)) {
      data = { ...PLATFORM_CODES.UPSTREAM_RESPONSE_INVALID }
    }
    if (acceptsExecutionFailure(error.config, data)) return data
    const msg = platformResponseMessage(data, error.message || '网络异常')
    error.message = msg
    if (data?.code) error.code = data.code
    if (status === 401 && !url.includes('/auth/console/login')) {
      import('@/security/permissionState').then(({ clearCurrentUser }) => clearCurrentUser())
      if (router.currentRoute.value.path !== '/login') {
        router.replace({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
      }
    }
    showRequestError(msg, error)
    return Promise.reject(error)
  }
)

export default service
