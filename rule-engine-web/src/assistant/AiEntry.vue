<template>
  <button
    ref="trigger"
    class="ts-ai-launch"
    type="button"
    title="天枢 AI 助手 · Ctrl + J"
    aria-label="AI 助手"
    @click="toggle"
  >
    <TianshuAiLogo /> AI 助手
  </button>
  <Teleport
    v-if="allowed() && shell && workspace"
    :to="stacked ? workspace : shell"
    defer
  >
    <aside
      v-show="s.drawer && route.name !== 'AiWorkbench'"
      :class="{ 'is-stacked': stacked }"
      :style="paneStyle"
      :inert="s.picking"
      class="ts-ai-side"
      aria-label="天枢 AI 助手"
    >
      <div
        class="ts-splitter"
        tabindex="0"
        role="separator"
        aria-label="调整助手宽度"
        :aria-orientation="stacked ? 'horizontal' : 'vertical'"
        :aria-valuenow="size"
        :aria-valuemin="minimum"
        :aria-valuemax="maximum"
        @pointerdown.prevent="startResize"
        @lostpointercapture="finishResize"
        @dblclick="setSize(stacked ? 370 : 460)"
        @keydown="resizeKey"
      ></div>
      <AiPanel v-if="panelMounted" @close="s.drawer = false" />
    </aside>
  </Teleport>
  <Teleport to="body">
    <div v-if="s.picking" role="status" class="ts-ai-hint" data-ai-picker-toolbar>
      <app-icon name="Aim" />单击元素或按住左键框选
      <button type="button" @click="picker.cancel()">取消点选 <kbd>Esc</kbd></button>
    </div>
  </Teleport>
</template>
<script setup>
import { computed, ref, nextTick, onMounted, onBeforeUnmount, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import TianshuAiLogo from '@/components/common/TianshuAiLogo.vue'
import { assistant, allowed, randomId } from './session'
import { usePageLocation } from './pageLocation'
import { savePreferences } from './sessions'
import { installPicker } from './picker'
import './picker.css'
import AiPanel from './AiPanel.vue'
const route = useRoute(),
  router = useRouter()
const s = assistant()
usePageLocation(s, route, router)
const trigger = ref(),
  shell = ref(),
  workspace = ref()
const available = ref(1200),
  roomHeight = ref(800),
  panelHeight = ref(370),
  panelMounted = ref(false)
const stacked = computed(() => available.value < 740)
const minimum = computed(() => (stacked.value ? Math.min(280, Math.floor(roomHeight.value * 0.5)) : 320))
const maximum = computed(() =>
  stacked.value ? Math.max(minimum.value, roomHeight.value - 180) : Math.min(1080, available.value - 400),
)
const clamp = (value) => Math.min(maximum.value, Math.max(minimum.value, Math.round(value)))
const size = computed(() => clamp(stacked.value ? panelHeight.value : s.settings.panelWidth))
const paneStyle = computed(() => ({ flexBasis: size.value + 'px' }))
let dimensions, drag
function measure() {
  if (!workspace.value) return
  const side = shell.value.querySelector('.layout-sidebar')
  available.value =
    shell.value.clientWidth - (side && getComputedStyle(side).position !== 'absolute' ? side.offsetWidth : 0)
  roomHeight.value = workspace.value.clientHeight
}
function setSize(value) {
  if (stacked.value) panelHeight.value = clamp(value)
  else s.settings.panelWidth = clamp(value)
  if (!drag) savePreferences(s)
}
function startResize(e) {
  if (e.button !== 0 || e.isPrimary === false || drag) return
  e.currentTarget.setPointerCapture?.(e.pointerId)
  drag = { id: e.pointerId, start: stacked.value ? e.clientY : e.clientX, size: size.value, target: e.currentTarget }
  window.addEventListener('pointermove', resize, { passive: false })
  window.addEventListener('pointerup', finishResize)
  window.addEventListener('pointercancel', finishResize)
  window.addEventListener('blur', finishResize)
}
function resize(e) {
  if (drag?.id !== e.pointerId) return
  e.preventDefault?.()
  setSize(drag.size + drag.start - (stacked.value ? e.clientY : e.clientX))
}
function finishResize(e) {
  const active = drag
  if (!active || (e?.pointerId != null && e.pointerId !== active.id)) return
  drag = null
  window.removeEventListener('pointermove', resize)
  window.removeEventListener('pointerup', finishResize)
  window.removeEventListener('pointercancel', finishResize)
  window.removeEventListener('blur', finishResize)
  if (active.target?.hasPointerCapture?.(active.id)) active.target.releasePointerCapture?.(active.id)
  savePreferences(s)
  window.dispatchEvent(new Event('resize'))
}
function resizeKey(e) {
  const delta = { ArrowLeft: 24, ArrowRight: -24, ArrowUp: 24, ArrowDown: -24 }[e.key]
  if (!delta) return
  e.preventDefault()
  setSize(size.value + delta)
}
watch(
  () => s.drawer,
  async (opened) => {
    if (opened) panelMounted.value = true
    await nextTick()
    window.dispatchEvent(new Event('resize'))
  },
)
let picker
let returnTo
let disposed = false
function toggle() {
  if (!allowed()) return
  if (route.name === 'AiWorkbench') {
    document.querySelector('.ts-ai-chat textarea')?.focus()
    return
  }
  s.drawer = !s.drawer
}
function key(e) {
  if (!allowed() || e.defaultPrevented || s.picking) return
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'j') {
    e.preventDefault()
    toggle()
  }
}
// 实际页面只在引擎中打开，点选时沿用路由守卫和未保存修改确认。
watch(
  () => s.pickTarget,
  async (target) => {
    if (!target || !picker || s.picking || !allowed() || s.controller) return
    s.pickTarget = ''
    returnTo = route.name === 'AiWorkbench' ? route.fullPath : ''
    try {
      if (route.fullPath !== target && (await router.push(target))) return
      await nextTick()
      if (disposed || !allowed() || route.fullPath !== target || route.name === 'AiWorkbench') {
        if (!disposed) ElMessage.warning('无法打开目标页面，请检查访问权限')
        return
      }
      if (stacked.value) s.drawer = false
      s.picking = true
      picker.begin(randomId())
    } catch {
      if (!disposed) ElMessage.warning('目标页面加载失败，请重新选择')
    }
  },
)

async function finishPick(type, { ref, refs, navigation }) {
  s.picking = false
  if (disposed || !allowed() || navigation) return
  if (type === 'picked') {
    const seen = new Set(s.refs.map((r) => r.key))
    const additions = (refs || [ref]).filter((r) => r && !seen.has(r.key) && seen.add(r.key))
    if (!additions.length) ElMessage.info('所选元素已在引用中')
    else s.refs.push(...additions)
  }
  if (returnTo) {
    try {
      await router.push(returnTo)
    } catch {
      ElMessage.warning('已将引用保留在当前侧栏')
    }
  }
  if (disposed || !allowed()) return
  s.drawer = route.name !== 'AiWorkbench'
  await nextTick()
  document.querySelector('.ts-ai-chat .editor textarea')?.focus({ preventScroll: true })
}
onMounted(() => {
  shell.value = trigger.value?.closest('.layout-shell')
  workspace.value = trigger.value?.closest('.layout-workspace')
  if (shell.value && workspace.value) {
    dimensions = new ResizeObserver(measure)
    dimensions.observe(shell.value)
    dimensions.observe(workspace.value)
    measure()
  }
  window.addEventListener('keydown', key)
  picker = installPicker(router, finishPick)
})
onBeforeUnmount(() => {
  disposed = true
  finishResize()
  dimensions?.disconnect()
  window.removeEventListener('keydown', key)
  picker?.dispose()
})
</script>
<style scoped>
.ts-ai-launch {
  align-self: center;
  flex: none;
  display: inline-flex;
  align-items: center;
  color: var(--tianshu-text-secondary);
  background: transparent;
  border: 1px solid transparent;
  padding: 4px 10px;
  border-radius: 7px;
  gap: 4px;
  cursor: pointer;
  margin: 0 10px;
  font: inherit;
  white-space: nowrap;
}
.ts-ai-launch .tianshu-ai-logo {
  font-size: 24px;
}
.ts-ai-launch:hover {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-hover-bg);
  border-color: var(--tianshu-primary-soft-border, var(--tianshu-border));
}
.ts-ai-launch:focus-visible {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-hover-bg);
  border-color: var(--tianshu-primary-soft-border, var(--tianshu-border));
  outline: 2px solid var(--el-color-primary);
  outline-offset: 2px;
}
.ts-ai-side {
  position: relative;
  flex-grow: 0;
  flex-shrink: 0;
  box-sizing: border-box;
  min-width: 0;
  min-height: 0;
  background: var(--tianshu-bg-surface);
  border-left: 1px solid var(--tianshu-border);
}
.ts-splitter {
  position: absolute;
  top: 0;
  bottom: 0;
  left: -4px;
  width: 8px;
  cursor: col-resize;
  touch-action: none;
  z-index: 15;
}
.ts-splitter::before {
  content: '';
  position: absolute;
  width: 3px;
  height: 38px;
  border-radius: 4px;
  top: calc(50% - 19px);
  left: 2px;
  background: var(--tianshu-border-strong);
}
.ts-splitter:is(:hover, :focus-visible, :active)::before {
  background: var(--el-color-primary);
}
.ts-ai-side.is-stacked {
  border-left: 0;
  border-top: 1px solid var(--tianshu-border);
}
.is-stacked .ts-splitter {
  left: 0;
  right: 0;
  top: -5px;
  bottom: auto;
  width: auto;
  height: 10px;
  cursor: row-resize;
}
.is-stacked .ts-splitter::before {
  left: calc(50% - 19px);
  top: 3px;
  width: 38px;
  height: 3px;
}
.ts-ai-hint {
  position: fixed;
  top: 8px;
  left: 50%;
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 10px;
  width: max-content;
  max-width: calc(100vw - 20px);
  font-size: 14px;
  background: var(--tianshu-brand-background);
  color: var(--tianshu-brand-foreground);
  padding: 8px 16px;
  border-radius: 8px;
  z-index: 2147483645;
  box-shadow: var(--tianshu-shadow-medium);
}
.ts-ai-hint button {
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-primary-text);
  border: 0;
  padding: 5px 9px;
  border-radius: 6px;
  font: inherit;
}
@media (max-width: 580px) {
  .ts-ai-launch {
    font-size: 0;
    gap: 0;
    padding: 4px;
    margin: 0 4px;
  }
  .ts-ai-hint {
    font-size: 12px;
    padding: 6px;
    gap: 5px;
  }
}
</style>
