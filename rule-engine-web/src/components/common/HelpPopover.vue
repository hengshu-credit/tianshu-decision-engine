<template>
  <span ref="root" class="help-popover" @focusout="onFocusOut">
    <button
      ref="trigger" type="button" class="help-popover__trigger"
      :aria-label="actionLabel ? (open ? '收起' : '展开') + actionLabel : label"
      :aria-expanded="open" :aria-controls="panelId" aria-haspopup="dialog"
      @pointerenter="enter" @pointerleave="leave"
      @focus="onFocus" @click="toggle"
    >
      <slot name="icon">
        <svg aria-hidden="true" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5">
          <circle cx="10" cy="10" r="8" />
          <path d="M7.8 7.5a2.25 2.25 0 1 1 3.5 1.9c-.9.6-1.3 1-1.3 2" stroke-linecap="round" />
          <circle cx="10" cy="14" r=".95" fill="currentColor" stroke="none" />
        </svg>
      </slot>
      <slot name="trigger"><span>{{ label }}</span></slot>
    </button>
    <span
      :id="panelId" ref="panel" class="help-popover__panel" popover="manual"
      role="dialog" :aria-label="label" :hidden="!open" :style="{ width: width + 'px' }"
      @pointerenter="cancelTimer" @pointerleave="leave"
    >
      <slot :close="closeAndFocus" />
    </span>
  </span>
</template>

<script>
// 同一时间只显示一份帮助，避免快速移过相邻入口时浮层重叠。
let closeActive
</script>

<script setup>
import { nextTick, onBeforeUnmount, onDeactivated, ref, useId } from 'vue'
import { autoUpdate, computePosition, flip, hide, offset, shift, size } from '@floating-ui/dom'

const props = defineProps({
  label: { type: String, required: true },
  actionLabel: { type: String, default: '' },
  width: { type: Number, default: 340 },
  placement: { type: String, default: 'bottom-start' },
})
const emit = defineEmits(['close'])
const root = ref(null)
const trigger = ref(null)
const panel = ref(null)
const panelId = useId()
const open = ref(false)
let pinned = false
let timer
let stopPositioning
let restoringFocus = false
let keyboardOpen = false

function cancelTimer() { clearTimeout(timer) }
function enter(event) {
  if (event.pointerType === 'touch') return
  cancelTimer()
  if (!open.value) timer = setTimeout(show, 220)
}
function leave() {
  cancelTimer()
  if (!pinned && !keyboardOpen && !panel.value?.contains(document.activeElement)) timer = setTimeout(close, 200)
}
function onFocus() {
  if (!restoringFocus && trigger.value.matches(':focus-visible')) {
    keyboardOpen = true
    show()
  }
}
function onFocusOut(event) {
  if (!event.relatedTarget && panel.value?.matches(':hover')) return
  if (!event.currentTarget.contains(event.relatedTarget)) close()
}
function toggle() {
  if (pinned) return close()
  pinned = true
  show()
}
function outside(event) {
  if (!root.value?.contains(event.target)) close()
}
function escape(event) {
  if (event.key !== 'Escape' || event.isComposing) return
  event.stopPropagation()
  event.preventDefault()
  if (panel.value?.contains(document.activeElement)) closeAndFocus()
  else close()
}
function closeAndFocus() {
  restoringFocus = true
  trigger.value?.focus({ preventScroll: true })
  restoringFocus = false
  close()
}
function close() {
  cancelTimer()
  pinned = false
  keyboardOpen = false
  if (!open.value) return
  open.value = false
  if (closeActive === close) closeActive = undefined
  stopPositioning?.()
  stopPositioning = undefined
  window.removeEventListener('pointerdown', outside, true)
  window.removeEventListener('keydown', escape, true)
  panel.value?.hidePopover?.()
  emit('close')
}
async function show() {
  cancelTimer()
  if (open.value || !trigger.value?.isConnected) return
  closeActive?.()
  closeActive = close
  open.value = true
  await nextTick()
  if (!open.value) return
  const anchor = trigger.value
  const layer = panel.value
  // 原生顶层避开弹窗和表格的滚动裁剪，控件仍在原弹窗的键盘焦点范围内。
  layer.style.visibility = 'hidden'
  layer.style.maxHeight = ''
  layer.showPopover?.()
  layer.scrollTop = 0
  window.addEventListener('pointerdown', outside, true)
  window.addEventListener('keydown', escape, true)
  stopPositioning = autoUpdate(anchor, layer, async () => {
    if (!anchor.getClientRects().length) return close()
    // 两侧都放不下完整内容时改用上下方，给长说明留出可滚动的区域。
    const rect = anchor.getBoundingClientRect()
    const space = Math.max(rect.left, document.documentElement.clientWidth - rect.right)
    const gap = props.placement === 'right' && space >= layer.offsetWidth + 32 ? 20 : 6
    const placement = props.placement === 'right' && space < layer.offsetWidth + gap + 12 ? 'bottom-start' : props.placement
    const { x, y, middlewareData } = await computePosition(anchor, layer, {
      strategy: 'fixed', placement,
      middleware: [
        offset(gap),
        flip({ padding: 12, crossAxis: false }),
        shift({ padding: 12 }),
        size({ padding: 12, apply({ availableHeight }) {
          layer.style.maxHeight = Math.max(0, Math.floor(availableHeight)) + 'px'
        } }),
        hide(),
      ],
    })
    if (!open.value) return
    if (middlewareData.hide?.referenceHidden) return close()
    Object.assign(layer.style, { left: x + 'px', top: y + 'px', visibility: 'visible' })
  })
}
onDeactivated(close)
onBeforeUnmount(close)
</script>

<style scoped>
.help-popover { display: inline-flex; min-width: 0; max-width: 100%; vertical-align: middle; }
.help-popover__trigger {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  min-height: 28px;
  padding: 2px 4px;
  border: 0;
  border-radius: 4px;
  color: var(--tianshu-text-secondary);
  background: transparent;
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  line-height: 1.5;
  text-align: start;
  cursor: pointer;
}
.help-popover__trigger > svg { width: 16px; height: 16px; flex: none; }
.help-popover__trigger:is(:hover, [aria-expanded="true"]) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-hover-bg);
}
.help-popover__trigger:focus-visible { outline: 2px solid var(--tianshu-primary-text); outline-offset: 2px; }
.help-popover__panel {
  position: fixed;
  inset: auto;
  box-sizing: border-box;
  margin: 0;
  max-width: calc(100vw - 24px);
  max-height: calc(100dvh - 24px);
  overflow: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 10px;
  padding: 14px 16px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-elevated);
  box-shadow: var(--tianshu-shadow-medium);
  font: 400 13px/1.65 var(--tianshu-font-family);
  text-align: start;
  white-space: normal;
  overflow-wrap: anywhere;
  user-select: text;
}
.help-popover__panel[hidden] { display: none; }
@media (pointer: coarse) { .help-popover__trigger { min-height: 36px; } }
</style>
