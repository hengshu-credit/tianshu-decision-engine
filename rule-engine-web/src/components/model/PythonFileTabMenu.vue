<template>
  <teleport to="body">
    <div ref="menu" class="file-tab-menu layout-popup-menu" role="menu" aria-label="文件标签操作"
      @contextmenu.prevent @keydown.esc.stop.prevent="dismiss" @keydown="navigate">
      <button v-for="item in items" :key="item.key" type="button" role="menuitem" tabindex="-1"
        class="layout-popup-menu__item" :class="{ 'is-divided': item.divided }" :disabled="item.disabled"
        @click="choose(item.key)">
        <app-icon :name="item.icon" />{{ item.label }}
      </button>
    </div>
  </teleport>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from '@/components/common/AppIcon.vue'

const props = defineProps({
  target: { type: Object, required: true },
  tabs: { type: Array, required: true },
  pending: { type: Object, required: true },
})
const emit = defineEmits(['close', 'operate'])
const menu = ref(null)
const items = computed(() => {
  const index = props.tabs.indexOf(props.target.tab)
  return [
    { key: 'reveal', label: '在目录中定位', icon: 'Aim' },
    { key: 'path', label: '复制相对路径', icon: 'CopyDocument' },
    { key: 'name', label: '复制文件名', icon: 'Document' },
    { key: 'current', label: '关闭当前', icon: 'Close', divided: true },
    { key: 'others', label: '关闭其他', icon: 'Files', disabled: props.tabs.length < 2 },
    { key: 'left', label: '关闭左侧', icon: 'Back', disabled: index === 0 },
    { key: 'right', label: '关闭右侧', icon: 'Right', disabled: index === props.tabs.length - 1 },
    { key: 'saved', label: '关闭已保存', icon: 'Finished', disabled: props.tabs.every(tab => props.pending[tab.path]) },
    { key: 'all', label: '关闭全部', icon: 'CircleClose' },
  ]
})
function dismiss() {
  emit('close')
  props.target.trigger.focus({ preventScroll: true })
}
function choose(key) {
  emit('operate', key, props.target.tab)
  dismiss()
}
function navigate(event) {
  const buttons = [...menu.value.querySelectorAll('button:enabled')]
  const index = buttons.indexOf(event.target)
  const last = buttons.length - 1
  if (event.key === 'Tab') return dismiss()
  const next = { ArrowDown: (index + 1) % buttons.length, ArrowUp: index <= 0 ? last : index - 1, Home: 0, End: last }[event.key]
  if (next == null) return
  event.preventDefault()
  buttons[next].focus()
}
function close() { emit('close') }
function outside(event) {
  if (!menu.value.contains(event.target)) close()
}
function onScroll(event) {
  // 仅标签栏及其祖先滚动会移动锚点。文件树展开动画也会产生滚动事件。
  if (event.target.contains?.(props.target.trigger)) close()
}
onMounted(() => {
  const { width, height } = menu.value.getBoundingClientRect()
  const rect = props.target.trigger.getBoundingClientRect()
  const y = rect.bottom + height + 12 <= window.innerHeight ? rect.bottom + 4 : rect.top - height - 4
  menu.value.style.left = Math.max(8, Math.min(props.target.x || rect.left, window.innerWidth - width - 8)) + 'px'
  menu.value.style.top = Math.max(8, Math.min(y, window.innerHeight - height - 8)) + 'px'
  menu.value.querySelector('button').focus({ preventScroll: true })
  document.addEventListener('pointerdown', outside, true)
  document.addEventListener('focusin', outside, true)
  window.addEventListener('scroll', onScroll, true)
  window.addEventListener('resize', close)
  window.addEventListener('blur', close)
})
onBeforeUnmount(() => {
  document.removeEventListener('pointerdown', outside, true)
  document.removeEventListener('focusin', outside, true)
  window.removeEventListener('scroll', onScroll, true)
  window.removeEventListener('resize', close)
  window.removeEventListener('blur', close)
})
</script>

<style scoped>
.file-tab-menu {
  position: fixed;
  z-index: 3000;
  width: 194px;
  max-width: calc(100vw - 16px);
  max-height: calc(100dvh - 16px);
  overflow: auto;
}
</style>
