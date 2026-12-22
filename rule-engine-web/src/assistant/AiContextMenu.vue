<template>
  <Teleport :to="modelValue?.container || 'body'">
    <div
      v-if="modelValue"
      ref="menu"
      class="ts-ai-context-menu"
      role="menu"
      :aria-label="modelValue.title || '操作菜单'"
      :style="position"
      @contextmenu.prevent
      @pointerdown.stop
      @keydown.esc.prevent="close"
    >
      <strong v-if="modelValue.title" :title="modelValue.title">{{ modelValue.title }}</strong>
      <template v-for="item in modelValue.items" :key="item.separator ? item.key : item.key">
        <div v-if="item.separator" class="ts-ai-context-separator" role="separator" />
        <button
          v-else
          type="button"
          role="menuitem"
          :class="{ danger: item.danger }"
          :disabled="item.disabled"
          @click="select(item)"
        >
          <app-icon v-if="item.icon" :name="item.icon" aria-hidden="true" />
          <span>{{ item.label }}</span>
        </button>
      </template>
    </div>
  </Teleport>
</template>

<script setup>
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'

const props = defineProps({ modelValue: { type: Object, default: null } })
const emit = defineEmits(['close', 'select'])
const menu = ref()
const position = ref({})

function close() {
  emit('close')
}
async function place() {
  if (!props.modelValue) return
  await nextTick()
  const node = menu.value
  if (!node) return
  const margin = 8
  const x = Math.min(props.modelValue.x || margin, window.innerWidth - node.offsetWidth - margin)
  const y = Math.min(props.modelValue.y || margin, window.innerHeight - node.offsetHeight - margin)
  position.value = { left: Math.max(margin, x) + 'px', top: Math.max(margin, y) + 'px' }
  node.querySelector('button:not(:disabled)')?.focus({ preventScroll: true })
}
function pointerDown(event) {
  if (!event.target?.closest?.('.ts-ai-context-menu')) close()
}
function select(item) {
  if (item.disabled) return
  emit('select', item.key)
}
watch(() => props.modelValue, place, { flush: 'post' })
window.addEventListener('pointerdown', pointerDown, true)
onBeforeUnmount(() => window.removeEventListener('pointerdown', pointerDown, true))
</script>

<style>
.ts-ai-context-menu {
  position: fixed;
  z-index: 2147483000;
  display: flex;
  width: 238px;
  max-width: calc(100vw - 16px);
  flex-direction: column;
  gap: 3px;
  padding: 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 10px;
  background: var(--tianshu-bg-elevated);
  box-shadow: var(--tianshu-shadow-large, var(--tianshu-shadow-medium));
  color: var(--tianshu-text-primary);
}
.ts-ai-context-menu strong {
  padding: 6px 9px 8px;
  overflow: hidden;
  font-size: 13px;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-ai-context-menu button {
  display: flex;
  align-items: center;
  width: 100%;
  gap: 8px;
  padding: 8px 10px;
  border: 0;
  border-radius: 7px;
  color: inherit;
  background: transparent;
  cursor: pointer;
  font: inherit;
  text-align: left;
}
.ts-ai-context-menu button:enabled:is(:hover, :focus-visible) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-hover-bg);
  outline: none;
}
.ts-ai-context-menu button:disabled { cursor: not-allowed; color: var(--tianshu-text-disabled); }
.ts-ai-context-menu button.danger:enabled { color: var(--tianshu-danger-text); }
.ts-ai-context-menu .ts-ai-context-separator {
  height: 1px;
  margin: 5px 0;
  background: var(--tianshu-border-subtle);
}
</style>
