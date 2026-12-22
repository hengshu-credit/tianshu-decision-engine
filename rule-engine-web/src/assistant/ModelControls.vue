<template>
  <div ref="root" class="ts-model-controls">
    <button
      type="button"
      ref="modelButton"
      class="ts-model-trigger"
      aria-label="选择模型"
      :title="active?.name || '暂无可用模型'"
      aria-haspopup="listbox"
      :aria-expanded="open === 'model'"
      :aria-controls="open === 'model' ? uid : undefined"
      :disabled="disabled || !models.length"
      @click="toggle('model')"
      @keydown.down.prevent="show('model')"
    >
      <span>{{ active?.name || '暂无可用模型' }}</span
      ><app-icon name="ArrowDown" />
    </button>
    <button
      type="button"
      ref="effortButton"
      class="ts-effort-trigger"
      aria-label="思考强度"
      :title="adjustable ? '调整思考强度' : '此模型沿用固定配置'"
      aria-haspopup="listbox"
      :aria-expanded="open === 'effort'"
      :aria-controls="open === 'effort' ? uid : undefined"
      :disabled="disabled || !adjustable"
      @click="toggle('effort')"
      @keydown.down.prevent="show('effort')"
    >
      <app-icon name="Odometer" /><span>思考 · {{ effortLabel(effort) }}</span>
      <app-icon v-if="adjustable" name="ArrowDown" />
    </button>
    <Teleport to="body">
      <div
        v-if="open"
        ref="popup"
        class="ts-model-menu"
        :class="{ 'is-effort': open === 'effort' }"
        :style="position"
        @keydown="key"
        @focusout="leave"
      >
        <div class="ts-menu-heading">{{ open === 'model' ? '选择模型' : '思考强度' }}</div>
        <div
          :id="uid"
          class="ts-model-list"
          role="listbox"
          :aria-label="open === 'model' ? '可用模型' : '可用思考强度'"
        >
          <template v-if="open === 'model'">
            <div v-for="group in groups" :key="group.provider" role="group" :aria-label="group.provider">
              <div class="ts-provider">{{ group.provider }}</div>
              <button
                v-for="model in group.items"
                :key="model.key"
                type="button"
                role="option"
                :aria-selected="model.key === modelKey"
                tabindex="-1"
                @click="select(model.key)"
              >
                <span>{{ model.name }}</span
                ><app-icon v-if="model.key === modelKey" name="Check" />
              </button>
            </div>
          </template>
          <template v-else>
            <button
              v-for="level in levels"
              :key="level"
              type="button"
              role="option"
              :aria-selected="effort === level"
              tabindex="-1"
              @click="select(level)"
            >
              <span>{{ effortLabel(level) }}</span
              ><app-icon v-if="effort === level" name="Check" />
            </button>
          </template>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<script setup>
import { computed, ref, nextTick, useId, watch, onBeforeUnmount } from 'vue'
import { effortLabel, groupModels, orderedEfforts } from './modelOptions.mjs'

const props = defineProps({ models: Array, modelKey: String, effort: String, disabled: Boolean })
const emit = defineEmits(['model', 'effort'])
const active = computed(() => props.models.find((m) => m.key === props.modelKey))
const levels = computed(() => orderedEfforts(active.value?.efforts))
const adjustable = computed(() => levels.value.length > 1)
const groups = computed(() => groupModels(props.models))
const uid = useId()
const root = ref()
const popup = ref()
const modelButton = ref()
const effortButton = ref()
const open = ref('')
const position = ref({})
const trigger = () => (open.value === 'model' ? modelButton.value : effortButton.value)

function place() {
  if (!popup.value || !open.value) return
  const box = trigger().getBoundingClientRect()
  const width = Math.min(innerWidth - 24, open.value === 'model' ? 288 : 176)
  const above = box.top >= innerHeight - box.bottom
  const height = Math.max(80, (above ? box.top : innerHeight - box.bottom) - 20)
  position.value = {
    width: width + 'px',
    left: Math.max(12, Math.min(box.left, innerWidth - width - 12)) + 'px',
    maxHeight: Math.min(height, 390) + 'px',
    [above ? 'bottom' : 'top']: (above ? innerHeight - box.top + 7 : box.bottom + 7) + 'px',
  }
}
function close(restore = false) {
  if (!open.value) return
  const button = trigger()
  open.value = ''
  window.removeEventListener('pointerdown', outside, true)
  window.removeEventListener('resize', place)
  window.removeEventListener('scroll', scroll, true)
  if (restore) button?.focus({ preventScroll: true })
}
function outside(event) {
  if (!root.value?.contains(event.target) && !popup.value?.contains(event.target)) close()
}
function scroll(event) {
  if (!popup.value?.contains(event.target)) close()
}
function leave(event) {
  if (!popup.value?.contains(event.relatedTarget) && !root.value?.contains(event.relatedTarget)) close()
}
async function show(kind) {
  if (props.disabled || (kind === 'model' ? !props.models.length : !adjustable.value)) return
  open.value = kind
  await nextTick()
  if (!popup.value) return
  place()
  await nextTick()
  if (!popup.value) return
  const selected =
    popup.value.querySelector('[aria-selected=true]') || popup.value.querySelector('[role=option]')
  focusOption(selected)
  window.addEventListener('pointerdown', outside, true)
  window.addEventListener('resize', place)
  window.addEventListener('scroll', scroll, true)
}
function toggle(kind) {
  if (open.value === kind) close(true)
  else show(kind)
}
function focusOption(target) {
  target?.focus({ preventScroll: true })
  target?.scrollIntoView({ block: 'nearest' })
}
function key(event) {
  if (event.key === 'Tab') return close(true)
  if (!['Escape', 'ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return
  event.preventDefault()
  event.stopPropagation()
  if (event.key === 'Escape') return close(true)
  const items = Array.from(popup.value.querySelectorAll('[role=option]'))
  const i = items.indexOf(document.activeElement)
  const next =
    event.key === 'Home'
      ? 0
      : event.key === 'End'
        ? items.length - 1
        : (i + (event.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length
  focusOption(items[next])
}
function select(value) {
  const kind = open.value
  close(true)
  if (!props.disabled) emit(kind, value)
}
watch(
  () => [props.disabled, props.models, props.modelKey],
  () => close(),
)
onBeforeUnmount(() => close())
defineExpose({ show })
</script>

<style scoped>
.ts-model-controls {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  max-width: 100%;
}
.ts-model-controls button,
.ts-model-list button {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  border: none;
  cursor: pointer;
  font: inherit;
  color: var(--tianshu-text-secondary);
  border-radius: 8px;
  line-height: 20px;
  background: transparent;
  gap: 6px;
  padding: 5px 9px;
}
.ts-model-controls button {
  font-size: 13px;
  white-space: nowrap;
  background: var(--tianshu-bg-muted);
}
.ts-model-controls .ts-model-trigger {
  min-width: 0;
  max-width: 260px;
  background: var(--tianshu-primary-soft-bg);
  color: var(--tianshu-primary-text);
  font-weight: 600;
}
.ts-effort-trigger {
  flex: none;
}
.ts-model-trigger span {
  text-overflow: ellipsis;
  overflow: hidden;
}
.ts-model-controls .el-icon,
.ts-model-list .el-icon {
  flex: none;
}
.ts-model-controls .el-icon:last-child {
  font-size: 11px;
}
.ts-model-controls button:disabled {
  cursor: not-allowed;
  color: var(--tianshu-text-disabled);
  background: var(--tianshu-bg-muted);
}
.ts-model-controls button[aria-expanded='true'],
.ts-model-controls button:not(:disabled):is(:hover, :focus-visible) {
  background: var(--tianshu-primary-soft-hover-bg);
  color: var(--tianshu-primary-text);
}
.ts-model-menu {
  position: fixed;
  display: flex;
  flex-direction: column;
  z-index: 3001;
  box-sizing: border-box;
  padding: 6px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 14px;
  background: var(--tianshu-bg-elevated);
  color: var(--tianshu-text-primary);
  box-shadow: var(--tianshu-shadow-medium);
  font-size: 13px;
  line-height: 1.5;
}
.ts-menu-heading {
  padding: 7px 10px 10px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
  font-size: 14px;
  font-weight: 600;
}
.ts-model-list {
  overflow: auto;
  overscroll-behavior: contain;
  padding-top: 4px;
}
.ts-provider {
  font-weight: 600;
  font-size: 12px;
  padding: 8px 10px 4px;
  color: var(--tianshu-text-tertiary);
  overflow-wrap: anywhere;
}
.ts-model-list button {
  text-align: left;
  width: 100%;
  padding: 7px 10px;
  overflow-wrap: anywhere;
}
.ts-model-list button[aria-selected='true'] {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-bg-active);
}
.ts-model-list button:is(:hover, :focus-visible) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-hover-bg);
}
.ts-model-controls button:focus-visible,
.ts-model-list button:focus-visible {
  outline: 2px solid var(--tianshu-primary-text);
  outline-offset: -2px;
}
@container chat (max-width: 560px) {
  .ts-model-controls button {
    font-size: 12px;
    padding: 5px 7px;
    gap: 4px;
  }
}
@container chat (max-width: 395px) {
  .ts-effort-trigger .el-icon { display: none; }
  .ts-model-controls { gap: 4px; }
}
</style>
