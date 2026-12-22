<template>
  <span
    v-if="visible"
    class="dialog-resize-handle"
    role="separator"
    tabindex="0"
    aria-label="拖拽调整弹窗大小"
    title="拖拽调整弹窗大小"
    @mousedown.prevent.stop="start"
    @touchstart.prevent.stop="startTouch"
    @keydown="onKeydown"
  />
</template>

<script>
export default {
  name: 'DialogResizeHandle',
  props: {
    visible: { type: Boolean, default: true },
    minWidth: { type: Number, default: 520 },
    minHeight: { type: Number, default: 360 },
  },
  data: () => ({
    resizing: false, startX: 0, startY: 0, startWidth: 0, startHeight: 0, initialHeight: 0,
    offsetX: 0, offsetY: 0, dialog: null, bodyCursor: '', bodyUserSelect: '',
  }),
  mounted() { this.captureOpeningSize() },
  watch: {
    visible(value) {
      if (value) this.captureOpeningSize()
      else this.stop()
    },
  },
  beforeUnmount() { this.stop() },
  methods: {
    async captureOpeningSize() {
      // 等待本轮插槽及 v-show 渲染完，在首帧绘制前测量一次。关闭动画期间保留外框。
      await this.$nextTick()
      const dialog = this.visible && this.$el?.closest?.('.workspace-dialog')
      if (!dialog || dialog.style.height) return
      dialog.style.removeProperty('--workspace-opening-height')
      const { width, height } = dialog.getBoundingClientRect()
      if (!height) return
      // 异步内容可能只有一行加载提示，为宽表单预留正文区域。
      const initial = Math.max(height, this.minHeight, Math.min(width / 2, 420))
      dialog.style.setProperty('--workspace-opening-height', `${Math.ceil(initial)}px`)
    },
    start(event) { if (event.button === 0) this.begin(event.clientX, event.clientY) },
    startTouch(event) {
      const touch = event.touches && event.touches[0]
      if (touch) this.begin(touch.clientX, touch.clientY)
    },
    begin(clientX, clientY) {
      if (this.resizing) return
      const dialog = this.$el && this.$el.closest ? this.$el.closest('.el-dialog') : null
      if (!dialog) return
      const rect = dialog.getBoundingClientRect()
      this.dialog = dialog
      this.resizing = true
      this.startX = clientX
      this.startY = clientY
      this.startWidth = rect.width
      this.startHeight = rect.height
      // 标题栏被拖离中心后，以更靠近视口边缘的一侧限制对称伸缩。
      const movable = dialog.classList.contains('is-draggable')
      this.offsetX = movable ? Math.abs(rect.left + rect.width / 2 - window.innerWidth / 2) : 0
      this.offsetY = movable ? Math.abs(rect.top + rect.height / 2 - window.innerHeight / 2) : 0
      if (!this.initialHeight) this.initialHeight = rect.height
      this.bodyCursor = document.body.style.cursor
      this.bodyUserSelect = document.body.style.userSelect
      document.body.style.cursor = 'nwse-resize'
      document.body.style.userSelect = 'none'
      window.addEventListener('mousemove', this.move)
      window.addEventListener('mouseup', this.stop)
      window.addEventListener('touchmove', this.moveTouch, { passive: false })
      window.addEventListener('touchend', this.stop)
      window.addEventListener('touchcancel', this.stop)
      window.addEventListener('blur', this.stop)
    },
    move(event) { this.resize(event.clientX, event.clientY) },
    moveTouch(event) {
      const touch = event.touches && event.touches[0]
      if (!touch) return
      event.preventDefault()
      this.resize(touch.clientX, touch.clientY)
    },
    resize(clientX, clientY) {
      if (!this.resizing || !this.dialog) return
      const overlay = this.dialog.closest('.el-overlay-dialog')
      const padding = overlay && getComputedStyle(overlay)
      const horizontal = padding ? parseFloat(padding.paddingLeft) + parseFloat(padding.paddingRight) : 32
      const vertical = padding ? parseFloat(padding.paddingTop) + parseFloat(padding.paddingBottom) : 32
      const maxWidth = Math.max(0, window.innerWidth - 2 * this.offsetX - horizontal)
      const maxHeight = Math.max(0, window.innerHeight - 2 * this.offsetY - vertical)
      // 弹窗保持居中，两侧同步伸缩，让右下角跟随指针。
      const width = Math.min(Math.max(this.startWidth + 2 * (clientX - this.startX), this.minWidth), maxWidth)
      const height = Math.min(Math.max(this.startHeight + 2 * (clientY - this.startY), this.minHeight), maxHeight)
      this.dialog.style.width = `${Math.round(width)}px`
      this.dialog.style.height = `${Math.round(height)}px`
      this.dialog.style.setProperty('--dialog-resize-height-delta', `${Math.round(height - this.initialHeight)}px`)
    },
    onKeydown(event) {
      const delta = { ArrowRight: [10, 0], ArrowLeft: [-10, 0], ArrowDown: [0, 10], ArrowUp: [0, -10] }[event.key]
      if (!delta) return
      event.preventDefault()
      event.stopPropagation()
      this.begin(0, 0)
      this.resize(...delta)
      this.stop()
    },
    stop() {
      window.removeEventListener('mousemove', this.move)
      window.removeEventListener('mouseup', this.stop)
      window.removeEventListener('touchmove', this.moveTouch)
      window.removeEventListener('touchend', this.stop)
      window.removeEventListener('touchcancel', this.stop)
      window.removeEventListener('blur', this.stop)
      if (!this.resizing) return
      this.resizing = false
      document.body.style.cursor = this.bodyCursor
      document.body.style.userSelect = this.bodyUserSelect
      this.dialog = null
    },
  },
}
</script>

<style>
.el-dialog.resizable-config-dialog { position: relative; overflow: hidden; }
.resizable-config-dialog > .el-dialog__body { flex: 1 1 auto; min-height: 0; overflow: auto; }
</style>

<style scoped>
.dialog-resize-handle {
  position: absolute;
  right: 2px;
  bottom: 2px;
  z-index: 10;
  width: 18px;
  height: 18px;
  cursor: nwse-resize;
  touch-action: none;
}
.dialog-resize-handle::after {
  content: '';
  position: absolute;
  right: 2px;
  bottom: 2px;
  width: 9px;
  height: 9px;
  border-right: 2px solid var(--tianshu-text-tertiary);
  border-bottom: 2px solid var(--tianshu-text-tertiary);
  border-bottom-right-radius: 2px;
}
.dialog-resize-handle:is(:hover, :focus-visible)::after { border-color: var(--tianshu-primary-text); }
.dialog-resize-handle:focus-visible { outline: 2px solid var(--tianshu-primary-text); outline-offset: -2px; }
</style>
