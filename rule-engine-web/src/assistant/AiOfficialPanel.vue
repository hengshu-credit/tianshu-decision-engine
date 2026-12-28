<template>
  <section class="ts-official-ai" :class="{ 'is-full': full, 'has-state': error }" aria-label="DeepSeek Harness Web">
    <header v-if="!full" class="ts-official-ai-toolbar">
      <strong>DeepSeek Harness Web</strong>
      <div>
        <button v-if="nativeUrl" type="button" @click="openNative">新窗口打开</button>
        <button type="button" @click="emit('close')">关闭</button>
      </div>
    </header>
    <div v-if="error" class="ts-official-ai-state ts-official-ai-error" role="alert">
      <strong>官方 DeepSeek Harness Web 暂时不可用</strong>
      <small>{{ error }}</small>
      <div class="ts-official-ai-actions">
        <button type="button" @click="loadNative()">重试</button>
        <button type="button" @click="emit('unavailable')">进入临时旧版</button>
      </div>
    </div>
    <div v-else class="ts-official-ai-content" :aria-busy="!frameReady">
      <div v-if="!frameReady" class="ts-official-ai-state" role="status">
        <strong v-if="restarting">正在重启 DeepSeek Harness…</strong>
        <template v-else>
          <strong>正在连接官方 DeepSeek Harness Web…</strong>
          <small>首次打开需要准备工作区和插件，之后可继续使用已有会话。</small>
        </template>
      </div>
      <iframe
        v-if="nativeUrl && !loading"
        ref="frame"
        class="ts-official-ai-frame"
        :class="{ 'is-starting': !frameReady }"
        :src="nativeUrl"
        title="DeepSeek Harness Web"
        allow="clipboard-read; clipboard-write"
        referrerpolicy="no-referrer"
        @load="onFrameLoad"
      />
    </div>
  </section>
</template>

<script setup>
import { onActivated, onBeforeUnmount, onDeactivated, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { assistant } from './session'
import { clearQuote, pendingQuotes } from './nativeContext'
import { engineFontFace } from '@/system/engineFont'
import { aiNativePluginMarket, restartAiNativePluginMarket } from '@/api/assistant'
import { getCurrentUser } from '@/security/permissionState'

const props = defineProps({ full: Boolean, fallbackOnError: Boolean })
const emit = defineEmits(['close', 'unavailable'])
const nativeUrl = ref('')
const frame = ref()
const frameReady = ref(false)
let startupObserver, startupTimeout
let actions
let nativeChannel, restartEvents, reconnectTimeout
let confirmingRestart = false
const restarting = ref(false)
const loading = ref(false)
const error = ref('')
const themeVariableMap = {
  '--dsw-alias-brand-primary': '--el-color-primary',
  '--dsw-alias-state-business-primary': '--el-color-primary',
  '--dsw-alias-button-info-fill': '--el-color-primary',
  '--dsw-alias-button-info-hover': '--el-color-primary-dark-1',
  '--dsw-alias-bg-base': '--tianshu-bg-page',
  '--dsw-alias-bg-layer-1': '--tianshu-bg-surface',
  '--dsw-alias-bg-layer-2': '--tianshu-bg-muted',
  '--dsw-alias-bg-layer-3': '--tianshu-bg-surface',
  '--dsw-alias-bg-module-platform': '--tianshu-bg-page',
  '--dsw-alias-label-tertiary': '--tianshu-text-secondary',
  '--dsw-alias-label-caption': '--tianshu-input-hint',
  '--dsw-alias-label-disabled': '--tianshu-text-disabled',
  '--dsw-alias-border-l3': '--tianshu-border',
  '--dsw-alias-border-l4': '--tianshu-border-subtle',
  '--dsw-alias-label-primary': '--tianshu-text-primary',
  '--dsw-alias-label-secondary': '--tianshu-text-secondary',
  '--dsw-alias-border-l1': '--tianshu-border-subtle',
  '--dsw-alias-border-l2': '--tianshu-border',
  '--dsw-alias-interactive-bg': '--tianshu-bg-soft',
  '--dsw-alias-interactive-bg-hover': '--tianshu-primary-soft-hover-bg',
  '--dsw-alias-interactive-bg-selected': '--tianshu-bg-active',
  '--dsw-alias-label-on-brand': '--tianshu-brand-foreground',
  '--tianshu-primary-text': '--tianshu-primary-text',
  '--tianshu-bg-elevated': '--tianshu-bg-elevated',
  '--tianshu-mask': '--tianshu-mask',
  '--tianshu-shadow-medium': '--tianshu-shadow-medium',
  '--tianshu-button-primary-bg': '--tianshu-button-primary-bg',
  '--tianshu-button-primary-text': '--tianshu-button-primary-text',
  '--dsw-alias-font-family': '--tianshu-font-family',
  '--dsw-alias-font-variation': '--tianshu-font-variation',
  ...Object.fromEntries(['size', 'thumb', 'thumb-vertical', 'thumb-solid', 'track', 'hover-shadow', 'active-shadow']
    .map(name => ['--tianshu-scrollbar-' + name, '--tianshu-scrollbar-' + name])),
}

function nativeOrigin() {
  try {
    return new URL(nativeUrl.value, window.location.href).origin
  } catch {
    return window.location.origin
  }
}

function stopWaitingForFrame() {
  startupObserver?.disconnect()
  startupObserver = undefined
  clearTimeout(startupTimeout)
  startupTimeout = undefined
}

function showFrame() {
  stopWaitingForFrame()
  restarting.value = false
  frameReady.value = true
}

function resetFrame() {
  stopWaitingForFrame()
  frameReady.value = false
}

function onFrameLoad() {
  syncThemeToNative()
  if (frameReady.value) return
  stopWaitingForFrame()
  const doc = frame.value?.contentDocument
  // 登录、授权失败等页面不加载上下文插件，需要直接允许交互。
  if (doc && !doc.documentElement.hasAttribute('data-ds-theme-source') && !doc.querySelector('[data-dsh-boot]')) {
    return showFrame()
  }
  // ready 仅表示插件开始接收消息。正常加载时等主题写入且启动页退出，慢启动不受定时器限制。
  const check = () => {
    const boot = doc?.querySelector('[data-dsh-boot]')
    if (!boot && doc?.documentElement.dataset.tianshuDshTheme) return showFrame()
    // 插件缺失、启动失败或跨域且未收到会话消息时，仍能查看原生页面和错误提示。
    if (!boot?.querySelector('[data-dsh-boot-spinner]') && startupTimeout === undefined) {
      startupTimeout = setTimeout(showFrame, 4000)
    }
  }
  if (doc) {
    startupObserver = new MutationObserver(check)
    startupObserver.observe(doc.documentElement, { attributes: true, attributeFilter: ['data-tianshu-dsh-theme'] })
    startupObserver.observe(doc.getElementById('root') || doc.body, { childList: true, subtree: true })
  }
  check()
}

function onContextMessage(event) {
  const message = event.data
  if (!message || message.channel !== 'tianshu-dsh-context') return
  if (!event.source || event.source !== frame.value?.contentWindow || event.origin !== nativeOrigin()) return
  if (message.type === 'engine-catalog' && typeof message.requestId === 'string') {
    void sendEngineCatalog(event.source, event.origin, message.requestId)
    return
  }
  if (message.type === 'consumed') return clearQuote(message.requestId, assistant().key)
  if (message.type === 'restart-harness') return void confirmRestart()
  if (message.type === 'ready') {
    syncThemeToNative()
    // 跨域实例无法检查 DOM，带会话的 ready 来自已挂载的输入区。
    if (message.sessionId && event.origin !== window.location.origin) showFrame()
    return
  }
  window.dispatchEvent(new CustomEvent('tianshu:dsh-context-message', {
    detail: {
      ...message,
      owner: assistant().key,
      panel: props.full,
      respond(response) {
        frame.value?.contentWindow?.postMessage({
          channel: 'tianshu-dsh-context',
          requestId: message.requestId,
          ...response,
        }, event.origin)
      },
    },
  }))
}

// iframe 只能请求弹窗。账户由服务端登录态确定，进程通道取自工作台上次连接的回执。
async function confirmRestart() {
  if (confirmingRestart || loading.value || !nativeChannel) return
  const owner = assistant().key
  const channel = nativeChannel
  const signal = actions.signal
  confirmingRestart = true
  try {
    await ElMessageBox.confirm(
      '仅影响当前账户。运行中的会话任务将在重启后自动继续，已暂停的任务保持暂停。终端连接会断开，已保存的会话和插件配置会保留。',
      '重启 DeepSeek Harness？',
      { confirmButtonText: '确认重启', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  } finally {
    confirmingRestart = false
  }
  if (!signal.aborted && owner === assistant().key && channel === nativeChannel) await loadNative(channel)
}

// 只向发起请求的当前工作台返回可见工具元数据。服务地址、凭据、执行参数均不由 iframe 指定。
async function sendEngineCatalog(target, origin, requestId) {
  const owner = assistant().key
  const signal = actions?.signal
  const reply = { channel: 'tianshu-dsh-context', requestId, ok: false }
  try {
    const { engineService, mcpRequest } = await import('./mcp')
    const tools = await mcpRequest(engineService, '', signal)
    const user = getCurrentUser()
    if (user) reply.scope = {
      projects: user.projectAccessMode === 'SELECTED' ? user.projectIds.length : 'ALL',
      global: !user.globalAccessible ? 'NONE' : user.globalEditable ? 'EDIT' : 'READ',
    }
    reply.tools = tools.map(({ name, description, inputSchema, _meta }) => ({
      name, description, mode: _meta?.['tianshu/mode'], permission: _meta?.['tianshu/permission'],
      parameters: Object.entries(inputSchema?.properties || {}).map(([key, spec]) => ({
        key, type: spec.type, description: spec.description, required: inputSchema.required?.includes(key),
      })),
    }))
    reply.ok = true
  } catch {
    reply.error = '无法读取当前账户的工具，请检查登录状态和权限。'
  }
  if (!signal?.aborted && owner === assistant().key && target === frame.value?.contentWindow && origin === nativeOrigin()) {
    target.postMessage(reply, origin)
  }
}

function readThemeVars(element) {
  const computed = getComputedStyle(element)
  return Object.fromEntries(
    Object.entries(themeVariableMap)
      .map(([target, source]) => [target, computed.getPropertyValue(source).trim()])
      .filter(([, value]) => value),
  )
}

function readThemeSnapshot() {
  const root = document.documentElement
  const colorScheme = root.dataset.theme === 'dark' ? 'dark' : 'light'
  const vars = readThemeVars(root)
  // 复用主题样式表生成另一套表面与文字色，不改动控制台偏好，也不触发全局主题切换。
  const probe = document.createElement('span')
  probe.hidden = true
  probe.dataset.themePalette = ''
  probe.dataset.theme = colorScheme === 'dark' ? 'light' : 'dark'
  document.body.append(probe)
  try {
    const alternate = readThemeVars(probe)
    // 品牌前景色由天枢根据当前主色计算，不使用样式表里的初始值。
    alternate['--dsw-alias-label-on-brand'] = vars['--dsw-alias-label-on-brand']
    return { font: engineFontFace(), colorScheme, vars, alternate }
  } finally {
    probe.remove()
  }
}

function syncThemeToNative() {
  const target = frame.value?.contentWindow
  if (!target || !nativeUrl.value) return
  target.postMessage({
    channel: 'tianshu-dsh-context',
    type: 'theme-sync',
    theme: readThemeSnapshot(),
  }, nativeOrigin())
  flushPendingContextResponses(target)
  for (const delay of [80, 240, 600]) setTimeout(() => flushPendingContextResponses(), delay)
}

function flushPendingContextResponses(target = frame.value?.contentWindow) {
  if (!target) return
  for (const saved of pendingQuotes(assistant().key, props.full)) {
    target.postMessage({
      channel: 'tianshu-dsh-context', requestId: saved.requestId, sessionId: saved.sessionId, ...saved.response,
    }, nativeOrigin())
  }
}

function flushPendingContextResponsesOnReturn() {
  flushPendingContextResponses()
}

function disconnectNative() {
  clearTimeout(reconnectTimeout)
  resetFrame()
  actions?.abort()
  nativeUrl.value = ''
}

// 同一浏览器内仍在使用旧进程的面板先断开，避免原生 WebSocket 在重启期间反复重连。
function onRestartEvent({ data }) {
  if (!nativeChannel || data?.channel !== nativeChannel) return
  if (data.phase === 'reconnect') return void loadNative()
  if (data.phase !== 'restarting') return
  disconnectNative()
  restarting.value = true
  // 发起重启的窗口可能已被关闭。普通连接请求会等待服务端完成正在进行的重启。
  reconnectTimeout = setTimeout(() => loadNative(), 15000)
}

async function loadNative(restartChannel = '') {
  disconnectNative()
  actions = new AbortController()
  const { signal } = actions
  const owner = assistant().key
  nativeChannel = ''
  restarting.value = Boolean(restartChannel)
  loading.value = true
  error.value = ''
  try {
    if (restartChannel) restartEvents?.postMessage({ channel: restartChannel, phase: 'restarting' })
    const { data } = restartChannel
      ? await restartAiNativePluginMarket(restartChannel, signal)
      : await aiNativePluginMarket(signal)
    if (signal.aborted || owner !== assistant().key) return
    if (!data?.url) throw Error('服务端没有返回官方 Harness Web 地址')
    if (data.channel) {
      const { receiveNativeActions } = await import('./nativeActions')
      if (signal.aborted || owner !== assistant().key) return
      void receiveNativeActions(data.channel, signal)
    }
    nativeChannel = data.channel
    nativeUrl.value = data.url
    if (restartChannel) {
      if (data.failed > 0) ElMessage.warning(`已重启，有 ${data.failed} 个任务未能确认恢复状态，请在原会话中核对。`)
      else if (data.resumed > 0) ElMessage.success(`已重启，${data.resumed} 个任务已自动继续。`)
    }
  } catch (failure) {
    if (signal.aborted || owner !== assistant().key) return
    error.value = ['ECONNABORTED', 'ETIMEDOUT'].includes(failure?.code)
      ? '等待 DeepSeek Harness 响应超时，请重试连接。重试不会再次发起重启。'
      : failure?.message || (restartChannel ? 'DeepSeek Harness 重启失败，请重试连接' : '官方 Harness Web 启动失败')
    if (props.fallbackOnError) emit('unavailable')
  } finally {
    if (!signal.aborted) {
      loading.value = false
      if (restartChannel) restartEvents?.postMessage({ channel: restartChannel, phase: 'reconnect' })
    }
  }
}

function openNative() {
  if (!nativeUrl.value) return
  // 新窗口也需要天枢负责主题、页面引用和操作回执。实例地址和令牌只交给 iframe。
  window.open('/#/ai?standalone=1', '_blank', 'noopener,noreferrer')
}

// 面板的销毁只代表页面视图关闭。原生 Harness 进程由服务端按账户复用并在空闲超时后清理，
// 这里不能把关闭面板误当成停止服务，否则下一次打开会重新启动 DSH Web。
onMounted(() => {
  window.addEventListener('message', onContextMessage)
  window.addEventListener('tianshu-theme-change', syncThemeToNative)
  window.addEventListener('tianshu-font-change', syncThemeToNative)
  window.addEventListener('tianshu:dsh-context-flush', flushPendingContextResponsesOnReturn)
  // 只通知仍使用旧进程的侧栏和独立窗口重新连接，不广播新地址或登录令牌。
  if (typeof BroadcastChannel !== 'undefined') {
    restartEvents = new BroadcastChannel('tianshu:dsh-native-restarted')
    restartEvents.onmessage = onRestartEvent
  }
  loadNative()
})
onActivated(() => syncThemeToNative())
onDeactivated(resetFrame)
onBeforeUnmount(() => {
  disconnectNative()
  window.removeEventListener('message', onContextMessage)
  window.removeEventListener('tianshu-theme-change', syncThemeToNative)
  window.removeEventListener('tianshu-font-change', syncThemeToNative)
  window.removeEventListener('tianshu:dsh-context-flush', flushPendingContextResponsesOnReturn)
  restartEvents?.close()
})
</script>

<style scoped>
.ts-official-ai { display: flex; flex-direction: column; width: 100%; height: 100%; min-height: 0; background: var(--tianshu-bg-surface); }
.ts-official-ai.has-state { height: auto; min-height: 320px; }
.ts-official-ai-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex: none; padding: 10px 14px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-official-ai-toolbar > div, .ts-official-ai-actions { display: flex; gap: 8px; }
.ts-official-ai-toolbar button, .ts-official-ai-actions button { border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; padding: 6px 10px; color: inherit; background: var(--tianshu-bg-surface); cursor: pointer; }
.ts-official-ai-content { position: relative; flex: 1; min-height: 0; background: var(--tianshu-bg-page); }
.ts-official-ai-content .ts-official-ai-state { position: absolute; inset: 0; min-height: 0; }
.ts-official-ai-frame { display: block; width: 100%; height: 100%; border: 0; background: var(--tianshu-bg-page); }
.ts-official-ai-frame.is-starting { visibility: hidden; }
.ts-official-ai-state { display: flex; flex: none; min-height: 260px; flex-direction: column; align-items: center; justify-content: center; gap: 9px; padding: 24px; text-align: center; }
.ts-official-ai-state small { max-width: 560px; color: var(--tianshu-text-secondary); line-height: 1.6; }
.ts-official-ai-error { color: var(--tianshu-danger-text); }
.ts-official-ai-actions { margin-top: 6px; }
.is-full { min-height: 0; }
</style>
