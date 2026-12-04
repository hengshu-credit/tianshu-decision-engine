import { apiProtocolFields } from './apiContext'
import declarations from './externalApiScriptFunctions.json'

// ExternalApiScriptService 注册的运行时方法。该执行器独立于项目函数及其业务版本。
const functions = Object.freeze(Object.entries(declarations).map(([funcCode, [funcName, returnType]]) => ({
  funcCode, funcName, returnType, builtin: true,
})))

// 与 ExternalApiInvokeService 构造各阶段脚本上下文的方式保持一致。
const shared = [
  { value: 'input', label: '调用入参', type: 'MAP' },
  { value: 'vars', label: '脚本变量', type: 'MAP' },
]
const state = { value: 'state', label: '本次调用共享状态', type: 'MAP' }
const response = [
  { value: 'body', label: '响应体', type: 'ANY' },
  { value: 'rawBody', label: '原始响应文本', type: 'STRING' },
  { value: 'httpStatus', label: 'HTTP 状态码', type: 'INTEGER' },
  { value: 'headers', label: '响应头', type: 'MAP' },
]

function editorProps(context) {
  return Object.freeze({
    language: 'ql', functions, references: apiProtocolFields([...shared, ...context]),
    enableIntelligence: false,
  })
}

export const externalApiScriptEditors = Object.freeze({
  request: editorProps([
    { value: 'body', label: '请求体', type: 'ANY' },
    { value: 'headers', label: '请求头', type: 'MAP' },
    { value: 'query', label: '请求查询参数', type: 'MAP' },
    { value: 'token', label: '鉴权令牌', type: 'STRING' },
    { value: 'endpoint', label: '请求地址', type: 'STRING' },
    { value: 'method', label: 'HTTP 方法', type: 'STRING' },
    { value: 'nowMillis', label: '当前毫秒时间戳', type: 'LONG' },
    { value: 'requestId', label: '请求标识', type: 'STRING' },
    state,
  ]),
  response: editorProps([...response, state]),
  tokenResponse: editorProps(response),
})
