<template>
  <div ref="grip" class="canvas-width-handle" role="separator" tabindex="0" aria-orientation="vertical"
    aria-label="调整画布宽度" :aria-valuenow="canvasWidth" :aria-valuemin="minCanvas" :aria-valuemax="maxCanvas"
    title="左右拖动画布与详情的分界线，双击恢复默认宽度"
    @pointerdown.prevent.stop="start" @lostpointercapture="stop"
    @keydown.left.prevent="resize(canvasWidth - 32)" @keydown.right.prevent="resize(canvasWidth + 32)"
    @keydown.home.prevent="resize(minCanvas)" @keydown.end.prevent="resize(maxCanvas)"
    @keydown.enter.prevent="requested = null" @dblclick.prevent="requested = null" />
</template>
<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { clampDesignerPanelWidth } from '@/utils/designerPanelWidth'

const emit = defineEmits(['resize'])
const grip = ref(null)
const total = ref(0)
const requested = defineModel({ type: Number, default: null })
const motion = ref(null)
const divider = 12
const minCanvas = 320
const available = computed(() => Math.max(0, total.value - divider))
const maxCanvas = computed(() => Math.max(minCanvas, available.value - 320))
const panelWidth = computed(() => {
  const preferred = requested.value ?? Math.min(380, Math.round(total.value * 0.3))
  return Math.max(320, Math.min(available.value - minCanvas, clampDesignerPanelWidth(preferred, total.value)))
})
const canvasWidth = computed(() => Math.max(minCanvas, available.value - panelWidth.value))
function resize(width) {
  requested.value = available.value - Math.round(Math.min(maxCanvas.value, Math.max(minCanvas, width)))
}
function start(event) {
  if (event.button !== 0 || event.isPrimary === false || motion.value) return
  event.currentTarget.setPointerCapture?.(event.pointerId)
  motion.value = { id: event.pointerId, x: event.clientX, width: canvasWidth.value, target: event.currentTarget }
  window.addEventListener('pointermove', drag, { passive: false })
  window.addEventListener('pointerup', stop)
  window.addEventListener('pointercancel', stop)
  window.addEventListener('blur', stop)
}
function drag(event) {
  if (motion.value?.id !== event.pointerId) return
  event.preventDefault?.()
  resize(motion.value.width + event.clientX - motion.value.x)
}
function stop(event) {
  const active = motion.value
  if (!active || (event?.pointerId != null && event.pointerId !== active.id)) return
  motion.value = null
  window.removeEventListener('pointermove', drag)
  window.removeEventListener('pointerup', stop)
  window.removeEventListener('pointercancel', stop)
  window.removeEventListener('blur', stop)
  if (active.target?.hasPointerCapture?.(active.id)) active.target.releasePointerCapture?.(active.id)
}

let observer
onMounted(() => {
  const body = grip.value.parentElement
  total.value = body.clientWidth
  observer = new ResizeObserver(() => { total.value = body.clientWidth })
  observer.observe(body)
})
watch(panelWidth, value => emit('resize', value), { immediate: true })
onBeforeUnmount(() => { stop(); observer?.disconnect() })
</script>
<style scoped>
.canvas-width-handle {
  grid-area: 1 / 2; display: grid; place-items: center; cursor: col-resize;
  width: 12px; touch-action: none; user-select: none;
  background: var(--tianshu-bg-muted);
  border-inline: 1px solid var(--tianshu-border-subtle);
}
.canvas-width-handle::after {
  content: ''; width: 3px; height: 44px; background: var(--tianshu-text-tertiary); border-radius: 3px;
}
.canvas-width-handle:is(:hover, :active, :focus-visible) { background: var(--tianshu-info-bg); }
.canvas-width-handle:is(:hover, :active, :focus-visible)::after { background: var(--el-color-primary); }
@media (max-width: 860px) { .canvas-width-handle { display: none; } }
</style>
