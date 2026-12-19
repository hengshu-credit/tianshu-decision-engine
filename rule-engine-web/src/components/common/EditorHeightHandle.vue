<template>
  <div class="editor-height-handle" role="separator" tabindex="0" aria-orientation="horizontal"
    :aria-label="label" :aria-valuemin="min" :aria-valuemax="max" :aria-valuenow="modelValue"
    title="拖动或用上下方向键调整高度，双击恢复默认"
    @pointerdown.prevent="start" @lostpointercapture="finish"
    @keydown.up.prevent="setHeight(modelValue - 32)" @keydown.down.prevent="setHeight(modelValue + 32)"
    @keydown.home.prevent="setHeight(min)" @keydown.end.prevent="setHeight(max)" @dblclick="setHeight(initial)" />
</template>

<script setup>
import { onBeforeUnmount, ref } from 'vue'

const props = defineProps({
  modelValue: { type: Number, required: true },
  initial: { type: Number, required: true },
  min: { type: Number, required: true },
  max: { type: Number, default: 1000 },
  label: { type: String, required: true },
})
const emit = defineEmits(['update:modelValue'])
const drag = ref(null)
const edgeSize = 32
const maxAutoScrollStep = 20
const edgeResizeStep = 2
function setHeight(height) {
  emit('update:modelValue', Math.min(props.max, Math.max(props.min, Math.round(height))))
}
function findScrollTarget(element) {
  let node = element?.parentElement
  while (node && node !== document.body && node !== document.documentElement) {
    const style = getComputedStyle(node)
    if (/(auto|scroll|overlay)/.test(style.overflowY) && node.scrollHeight > node.clientHeight + 1) return node
    node = node.parentElement
  }
  return window
}
function scrollOffset(target) {
  return target === window ? window.scrollY || window.pageYOffset || 0 : target.scrollTop
}
function scrollTarget(target, delta) {
  if (target === window) {
    if (typeof window.scrollBy === 'function') window.scrollBy(0, delta)
    else window.scrollTo(0, scrollOffset(target) + delta)
  } else target.scrollTop += delta
}
function scrollBounds(target) {
  if (target === window) return { top: 0, bottom: window.innerHeight }
  const rect = target.getBoundingClientRect()
  return { top: Math.max(0, rect.top), bottom: Math.min(window.innerHeight, rect.bottom) }
}
function applyDragHeight(active, edgeDelta = 0) {
  const scrollDelta = scrollOffset(active.scrollTarget) - active.startScroll
  setHeight(active.height + active.clientY - active.top + scrollDelta + edgeDelta)
}
function autoScroll(timestamp) {
  const active = drag.value
  if (!active) return
  const bounds = scrollBounds(active.scrollTarget)
  const direction = active.clientY < bounds.top + edgeSize
    ? -1
    : active.clientY > bounds.bottom - edgeSize ? 1 : 0
  let edgeDelta = 0
  if (direction) {
    const distance = direction < 0
      ? bounds.top + edgeSize - active.clientY
      : active.clientY - bounds.bottom + edgeSize
    const step = Math.min(maxAutoScrollStep, Math.max(4, Math.ceil(distance / edgeSize * maxAutoScrollStep))) * direction
    const before = scrollOffset(active.scrollTarget)
    scrollTarget(active.scrollTarget, step)
    const moved = scrollOffset(active.scrollTarget) - before
    if (moved) active.edgeSince = null
    else {
      if (active.edgeSince == null) active.edgeSince = timestamp
      edgeDelta = direction * Math.max(0, Math.floor((timestamp - active.edgeSince) / 16)) * edgeResizeStep
    }
    applyDragHeight(active, edgeDelta)
  } else active.edgeSince = null
  active.raf = requestAnimationFrame(autoScroll)
}
function ensureAutoScroll() {
  if (drag.value && !drag.value.raf) drag.value.raf = requestAnimationFrame(autoScroll)
}
function start(event) {
  if (event.button !== 0 || event.isPrimary === false || drag.value) return
  event.currentTarget.setPointerCapture?.(event.pointerId)
  const scrollTarget = findScrollTarget(event.currentTarget)
  drag.value = {
    id: event.pointerId,
    top: event.clientY,
    clientY: event.clientY,
    height: props.modelValue,
    target: event.currentTarget,
    scrollTarget,
    startScroll: scrollOffset(scrollTarget),
    edgeSince: null,
    raf: 0,
  }
  window.addEventListener('pointermove', move, { passive: false })
  window.addEventListener('pointerup', finish)
  window.addEventListener('pointercancel', finish)
  window.addEventListener('blur', finish)
}
function move(event) {
  if (drag.value?.id !== event.pointerId) return
  event.preventDefault?.()
  drag.value.clientY = event.clientY
  applyDragHeight(drag.value)
  ensureAutoScroll()
}
function finish(event) {
  const active = drag.value
  if (!active || (event?.pointerId != null && event.pointerId !== active.id)) return
  drag.value = null
  if (active.raf) cancelAnimationFrame(active.raf)
  window.removeEventListener('pointermove', move)
  window.removeEventListener('pointerup', finish)
  window.removeEventListener('pointercancel', finish)
  window.removeEventListener('blur', finish)
  if (active.target?.hasPointerCapture?.(active.id)) active.target.releasePointerCapture?.(active.id)
}
onBeforeUnmount(finish)
</script>

<style scoped>
.editor-height-handle {
  display: grid;
  height: 16px;
  place-items: center;
  cursor: row-resize;
  touch-action: none;
  user-select: none;
  background: var(--tianshu-bg-muted);
}
.editor-height-handle::after {
  content: '';
  width: 40px;
  height: 3px;
  border-radius: 2px;
  background: var(--tianshu-text-tertiary);
}
.editor-height-handle:hover::after,
.editor-height-handle:focus-visible::after { background: var(--el-color-primary); }
</style>
