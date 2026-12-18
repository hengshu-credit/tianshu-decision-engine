<template>
  <div class="shell" :class="{ full, mobile: u.mobile }">
    <main class="workspace">
      <header class="top spread">
        <div v-if="u.picking" class="row pick-hint" role="status">
          <AppIcon name="Aim" />单击元素或按住左键框选
          <button class="btn" @click="u.finishPick()">取消 <kbd>Esc</kbd></button>
        </div>
        <div v-else class="row tabs">
          <button class="catalog-logo" title="返回场景清单" @click="u.catalog = true">
            <span class="mark"><SparkIcon /></span><strong>天枢 AI 助手</strong>
          </button>
          <button :class="{ on: u.catalog }" @click="u.catalog = true">场景清单</button>
          <button :class="{ on: !u.catalog && full }" @click="u.workspace">AI 工作台</button>
          <button :class="{ on: !u.catalog && !full }" @click="resumeEngine">天枢页面</button>
        </div>
        <div v-if="!u.picking" class="row">
          <span class="offline"><i />离线样例 · 未连接业务服务</span>
          <button v-if="u.catalog" class="ai-toggle" @click="u.dialog = '配置助手'">
            <AppIcon name="Setting" />配置助手
          </button>
          <button
            v-if="!u.catalog && !full"
            class="ai-toggle"
            :class="{ on: u.side }"
            title="切换 AI 助手 · Ctrl + J"
            @click="u.toggle"
          >
            <SparkIcon />AI 助手
          </button>
          <button v-if="!u.catalog" title="还原演示" @click="u.dialog = '还原演示'">
            <AppIcon name="RefreshLeft" />
          </button>
        </div>
      </header>
      <ScenarioCatalog v-show="u.catalog" />
      <div id="preview-workbench-head" v-show="!u.catalog && full"></div>
      <div v-show="!u.catalog" class="body">
        <div v-if="full && !u.mobile" class="sessions">
          <button class="btn primary wide" @click="u.newChat"><AppIcon name="Plus" />新建会话</button>
          <h4>会话记录</h4>
          <button v-for="s in u.sessions" :key="s.id" :class="{ chosen: u.sid === s.id }" @click="u.switchTo(s)">
            <AppIcon name="ChatDotSquare" />{{ s.title }}
          </button>
        </div>

        <section v-if="u.engineMounted" v-show="!full" class="native">
          <div class="native-title spread">
            <strong>{{ u.engineName || '正在定位天枢页面…' }}</strong>
            <span>仅供本地查看与编辑，保存、执行及发布需连接服务端</span>
          </div>
          <div class="native-scroll">
            <iframe ref="frame" title="天枢原生业务页面" :srcdoc="engineHtml" />
          </div>
        </section>
        <div v-if="u.side && !full && !u.picking" class="resize" @pointerdown.prevent="resizePane"></div>
        <AssistantPane v-if="u.side && !u.catalog" :style="full ? {} : { width: chatWidth + 'px' }" />
        <aside v-if="full && !u.mobile && u.current.messages.length" class="results">
          <section class="pad">
            <h2>天枢操作入口</h2>
            <p>首贷准入策略 · 规则 #{{ sample.definitionId }} · 示例草稿 7</p>
            <button
              class="native-link"
              v-for="(name, action) in u.destinations"
              :key="action"
              @click="u.openEngine(action)"
            >
              <span
                ><strong>{{ name }}</strong
                ><small>{{ descriptions[action] }}</small></span
              ><AppIcon name="ArrowRight" />
            </button>
          </section>
        </aside>
      </div>
    </main>
    <PreviewDialogs v-if="u.dialog" />
    <div v-if="u.toast" class="toast" role="status">{{ u.toast }}</div>
  </div>
</template>
<script setup>
import { computed, ref, onMounted, onUnmounted, provide, watch, nextTick } from 'vue'
import ScenarioCatalog from './ScenarioCatalog.vue'
import AssistantPane from './AssistantPane.vue'
import PreviewDialogs from './PreviewDialogs.vue'
import { createDemo } from './demo.js'
import { sample } from './engine/context.mjs'
const u = createDemo()
provide('demo', u)
const engineHtml = window.__enginePage
const frame = ref()
const titles = {
  DecisionFlow: '决策流设计器 · 首贷准入策略',
  RuleDetail: '规则详情 · 首贷准入策略',
  ModelDetail: '模型详情 · 反欺诈评分模型',
  ExecutionLog: '执行日志',
  VariableList: '变量管理',
}
const descriptions = {
  condition: '决策流 → 低分拒绝 → 条件表达式',
  designer: '查看和编辑原有规则画布',
  test: '当前修订 → 测试执行',
  lifecycle: '规则详情 → 生命周期',
  model: '反欺诈评分模型 · #' + sample.modelId,
  variable: '反欺诈评分 · #' + sample.variableId,
  log: 'Trace ID · ' + sample.traceId,
}
function resumeEngine() {
  if (!u.engineMounted) return u.openEngine('condition')
  u.catalog = false
  u.page = '/engine'
  u.side = false
}
function pickerCommand(type, id) {
  frame.value?.contentWindow?.postMessage({ channel: 'tianshu:assistant-preview', type, id }, '*')
}
u.pickElement = async () => {
  if (u.picking || u.busy || u.engineBusy) return
  const from = u.page
  u.picking = { id: crypto.randomUUID(), from, sid: u.sid }
  if (!u.engineMounted) {
    u.openEngine('condition')
    return
  }
  u.page = '/engine'
  u.side = from === '/engine' && !u.mobile
  await nextTick()
  if (u.picking) pickerCommand('pick', u.picking.id)
}
u.finishPick = async (selected) => {
  const mode = u.picking
  if (!mode) return
  u.picking = null
  pickerCommand('cancel-pick', mode.id)
  if (mode.sid !== u.sid) return
  u.page = mode.from
  u.side = true
  if (selected) {
    const list = Array.isArray(selected) ? selected : [selected]
    const seen = new Set(u.current.elements.map(r=>r.key))
    const added = list.filter(item=>!seen.has(item.key))
    if(!added.length) u.notify('该元素已在引用列表中')
    for (const item of added) u.current.elements.push({...item, source:u.engineName})
  }
  await nextTick()
  document.querySelector('.inputBox textarea')?.focus({ preventScroll: true })
}
let timeout
function sendTarget() {
  if (!u.engineReady || !u.engineBusy) return
  frame.value.contentWindow.postMessage({ channel: 'tianshu:assistant-preview', action: u.engine.action }, '*')
}
watch(
  () => u.engine,
  async () => {
    clearTimeout(timeout)
    timeout = setTimeout(() => {
      if (!u.engineReady) {
        u.engineBusy = false
        u.finishPick()
        u.notify('天枢原页面加载失败，请重新打开原型')
      }
    }, 15000)
    await nextTick()
    sendTarget()
  },
)
function receive(event) {
  if (
    !frame.value ||
    event.source !== frame.value.contentWindow ||
    event.data?.channel !== 'tianshu:engine-preview'
  )
    return
  const { type, name, message } = event.data
  if (type === 'picked' || type === 'pick-cancel') {
    if (u.picking?.id === event.data.id) u.finishPick(type === 'picked' ? event.data.refs || event.data.ref : null)
    return
  }
  if (type === 'opened' && u.picking) pickerCommand('pick', u.picking.id)
  if (type === 'error' && u.picking) u.finishPick()
  if (u.picking && type === 'toggle') return
  if (type === 'toggle' && !u.catalog && !full.value && !u.dialog) u.toggle()
  if (type === 'ready') {
    u.engineReady = true
    sendTarget()
  }
  if (type === 'route') {
    u.engineRoute = name
    u.engineName = titles[name] || '天枢页面'
    for (const session of u.sessions) session.elements = []
  }
  if (type === 'error' || type === 'opened') u.engineBusy = false
  if (type === 'opened') {
    const container = frame.value.parentElement
    container.scrollLeft = Math.max(0, event.data.focusLeft - 20)
  }
  if (type === 'error') u.notify(message)
}
const full = computed(() => u.page === '/ai')
const chatWidth = computed(() => Math.min(u.chatWidth, Math.max(340, u.screen - 465)))
function resizePane(e) {
  const handle = e.currentTarget
  handle.setPointerCapture(e.pointerId)
  handle.onpointermove = (event) => {
    u.chatWidth = Math.min(670, Math.max(340, window.innerWidth - event.clientX))
  }
  handle.onlostpointercapture = () => {
    handle.onpointermove = null
  }
}
function onResize() {
  u.screen = window.innerWidth
}
function key(e) {
  if (u.picking) {
    if (e.key === 'Escape') {
      e.preventDefault()
      u.finishPick()
    }
    return
  }
  if (u.catalog || u.dialog) return
  if (e.key === 'Escape' && u.side) u.toggle()
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'j' && !u.dialog) {
    e.preventDefault()
    u.toggle()
  }
}
onMounted(() => {
  window.addEventListener('message', receive)
  window.addEventListener('resize', onResize)
  window.addEventListener('keydown', key)
})
onUnmounted(() => {
  clearTimeout(timeout)
  window.removeEventListener('message', receive)
  window.removeEventListener('resize', onResize)
  window.removeEventListener('keydown', key)
})
</script>
