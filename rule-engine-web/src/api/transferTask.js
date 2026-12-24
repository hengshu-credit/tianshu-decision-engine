import { reactive } from 'vue'
import { ElMessage } from 'element-plus'
import request from './request'
import { metadataResponse } from '@/utils/metadataResponse'
import { newApiId } from '@/utils/apiExecution'
import { platformResponseMessage } from '@/utils/platformResponse'

const base = '/rule/transfer'
const MiB = 1024 * 1024
const packageName = 'tianshu-resource-transfer.zip'
const maxBlobSize = 8 * MiB
const uploadConcurrency = 3
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
const temporary = error => ['ERR_NETWORK', 'ECONNABORTED', 'ETIMEDOUT'].includes(error.code)
  || [408, 429, 502, 503, 504].includes(error.response?.status)
let uploads = new WeakMap()
window.addEventListener('tianshu:identity-change', () => { uploads = new WeakMap() })

export function startActivity(title, preview = false, previous = null) {
  const entries = previous ? previous.entries.slice() : []
  return reactive({ title, preview, status: 'running', percent: 0, entries, controller: new AbortController(),
    startedAt: Date.now(), endedAt: null, phase: '准备', traffic: null, downloadId: null })
}

export function recordAction(activity, percent, message, time = Date.now(), stage = null) {
  activity.controller.signal.throwIfAborted()
  activity.percent = Math.max(activity.percent, Math.min(100, Math.floor(percent)))
  const last = activity.entries.at(-1)
  if (stage && last?.stage === stage) Object.assign(last, { time, message })
  else activity.entries.push(stage ? { time, message, stage } : { time, message })
}

export function endActivity(activity, status, message) {
  if (!activity || activity.controller.signal.aborted) return
  recordAction(activity, status === 'failed' ? activity.percent : 100, message)
  activity.status = status
  activity.endedAt = Date.now()
}

export function transferSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes >= 1024 * MiB) return (bytes / (1024 * MiB)).toFixed(1) + ' GiB'
  return bytes < MiB ? (bytes / 1024).toFixed(1) + ' KiB' : (bytes / MiB).toFixed(1) + ' MiB'
}

function trackBytes(activity, phase, initial = 0) {
  const since = performance.now()
  activity.phase = phase
  return (done, total) => {
    const elapsed = performance.now() - since
    activity.traffic = { done, total, speed: elapsed >= 500 ? (done - initial) * 1000 / elapsed : 0 }
  }
}

async function retryRequest(send, activity, attempts, message) {
  let retries = 0
  for (;;) {
    activity.controller.signal.throwIfAborted()
    try { return await send() } catch (error) {
      if (!temporary(error) || activity.controller.signal.aborted || ++retries >= attempts) throw error
      if (retries === 1) recordAction(activity, activity.percent, message)
      await wait(Math.min(500 * 2 ** Math.min(4, retries - 1), 5000))
    }
  }
}

async function stageFile(file, activity, config) {
  if (!Number.isSafeInteger(file.size) || file.size <= 0) throw new Error('配置包为空或大小无效')
  const session = uploads
  let upload = session.get(file)
  if (!upload || Date.now() - upload.touched >= 23 * 3600000) {
    recordAction(activity, 0, '准备上传配置包 · ' + file.name)
    const { data } = await request({ ...config, url: base + '/uploads', method: 'post', params: { size: file.size, name: file.name } })
    activity.controller.signal.throwIfAborted()
    if (!Number.isSafeInteger(data.partSize) || data.partSize <= 0) throw new Error('服务端返回的分块大小无效')
    upload = { ...data, completed: new Set(), bytes: 0, touched: Date.now() }
    session.set(file, upload)
  }
  const count = Math.ceil(file.size / upload.partSize)
  if (upload.completed.size === count) {
    recordAction(activity, 20, '复用已上传的配置包 · ' + file.name)
    return upload.uploadId
  }
  const track = trackBytes(activity, '上传文件', upload.bytes)
  track(upload.bytes, file.size)
  recordAction(activity, 20 * upload.bytes / file.size, (upload.bytes ? '继续上传 · ' : '上传配置包 · ') + file.name)
  // 完成顺序不保证连续。只记录服务端确认的块，出错后等在途请求结束再允许续传。
  let next = 0
  let failure
  async function sendParts() {
    while (!failure && next < count) {
      const i = next++
      if (upload.completed.has(i)) continue
      const chunk = file.slice(i * upload.partSize, (i + 1) * upload.partSize)
      try {
        await retryRequest(() => request({ ...config, url: base + '/uploads/' + upload.uploadId + '/' + i,
          method: 'put', data: chunk, headers: { 'Content-Type': 'application/octet-stream' }, timeout: 120000 }),
        activity, 4, '上传连接中断，正在重传当前分块')
        activity.controller.signal.throwIfAborted()
        upload.completed.add(i)
        upload.bytes += chunk.size
        upload.touched = Date.now()
        track(upload.bytes, file.size)
        recordAction(activity, 20 * upload.bytes / file.size,
          `已上传 ${upload.completed.size}/${count} 个分块 · ${file.name}`, Date.now(), 'upload')
      } catch (error) {
        failure ||= temporary(error)
          ? new Error(`第 ${i + 1}/${count} 个分块上传中断，可继续上传`, { cause: error }) : error
      }
    }
  }
  await Promise.all(Array.from({ length: Math.min(count, uploadConcurrency) }, sendParts))
  if (failure) throw failure
  return upload.uploadId
}

export async function downloadTransfer(taskId, activity, size) {
  const signal = activity.controller.signal
  activity.downloadId = taskId
  activity.downloadSize = size
  recordAction(activity, activity.percent, '正在下载已生成的配置包')
  // 小包和旧服务端回执保留页面内进度。大包等调用方复核当前身份后交给浏览器。
  if (size > maxBlobSize) return { taskId, size }
  const start = activity.percent
  return retryRequest(() => {
    const track = trackBytes(activity, '下载文件')
    return request({ signal, inlineError: true, url: base + '/tasks/' + taskId + '/download',
      responseType: 'blob', timeout: 30 * 60000,
      onDownloadProgress({ loaded, total }) {
        if (activity.status !== 'running' || signal.aborted) return
        track(loaded, total)
        if (total) activity.percent = Math.max(activity.percent, Math.floor(start + (99 - start) * loaded / total))
      },
    })
  }, activity, 3, '正在重新下载同一份配置包')
}

// 同源附件由浏览器直接保存，权限和任务归属仍在下载请求中复核。
// 成功时不会加载文档，只有返回 JSON 等错误页时才在页面内提示。
export function nativeDownload(url, onError = message => ElMessage.error(message)) {
  const frame = document.createElement('iframe')
  frame.hidden = true
  frame.setAttribute('sandbox', 'allow-downloads allow-same-origin')
  frame.referrerPolicy = 'no-referrer'
  frame.src = '/api' + url
  const cleanup = () => {
    clearTimeout(timer)
    window.removeEventListener('tianshu:identity-change', cleanup)
    frame.remove()
  }
  const timer = setTimeout(cleanup, 30 * 60000)
  window.addEventListener('tianshu:identity-change', cleanup)
  frame.onload = () => {
    const doc = frame.contentDocument
    if (doc?.URL === 'about:blank') return
    let message = '配置包下载失败，请重新下载'
    try {
      message = platformResponseMessage(JSON.parse(doc.body.textContent), message)
    } catch { /* 网关错误等非平台响应使用通用提示。 */ }
    cleanup()
    onError(message)
  }
  document.body.appendChild(frame)
}

export function saveTransferDownload(response, { file = packageName, onError = message => ElMessage.error(message) } = {}) {
  if (response.taskId) {
    const url = base + '/tasks/' + encodeURIComponent(response.taskId) + '/download'
      + (file === packageName ? '' : '?versionFile=' + encodeURIComponent(file))
    nativeDownload(url, onError)
    return { file, size: response.size, message: '已提交浏览器下载，请在下载列表查看进度' }
  }
  if (!(response.data instanceof Blob) || !response.data.size) throw new Error('没有收到迁移文件')
  const url = URL.createObjectURL(response.data)
  const link = document.createElement('a')
  link.href = url
  link.download = file
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 30000)
  return { file, size: response.data.size }
}

const phases = {
  EXPORT: '生成配置包', INSPECT: '读取清单', SET_INSPECT: '读取合集清单',
  PREVIEW: '核对目标和依赖', SET_PREVIEW: '核对项目和依赖',
  PLAN_SUBMIT: '复核并送审', SET_PLAN_SUBMIT: '复核并送审',
}

// 同一 taskId 重试提交只会接回原任务。状态查询只按已读游标取得新增动作。
export async function executeTransferTask(payload, file, activity, serverEnd = 98) {
  const config = { signal: activity.controller.signal, inlineError: true }
  let uploadId
  if (file) uploadId = await stageFile(file, activity, config)
  activity.traffic = null
  activity.phase = '等待后台处理'
  const taskId = newApiId()
  recordAction(activity, activity.percent, '提交后台任务 · ' + activity.title)
  await retryRequest(() => request({ ...config, url: base + '/tasks', method: 'post', data: { ...payload, taskId, uploadId } }),
    activity, Infinity, '连接中断，正在确认同一后台任务的提交状态')
  let after = '0'
  const start = activity.percent
  for (;;) {
    const { data } = await retryRequest(() => request({ ...config, ...metadataResponse, url: base + '/tasks/' + taskId, params: { after } }),
      activity, Infinity, '暂时无法读取后台进度，正在重新连接')
    for (const entry of data.actions) {
      activity.phase = phases[payload.operation] || activity.title
      recordAction(activity, start + (serverEnd - start) * entry.progress / 100, entry.message, entry.time)
      after = entry.id
    }
    if (data.actions.length >= 256) continue
    if (data.status === 'FAILED') {
      const error=new Error(data.result?.message || '后台迁移失败')
      error.issues=data.result?.issues
      throw error
    }
    if (data.status === 'SUCCESS') {
      if (payload.operation !== 'EXPORT') return { data: data.result }
      if (data.result?.sftp) activity.sftp = data.result.sftp
      activity.percent = Math.max(98, activity.percent)
      return downloadTransfer(taskId, activity, data.result?.size)
    }
    await wait(after === '0' ? 250 : 750)
  }
}
