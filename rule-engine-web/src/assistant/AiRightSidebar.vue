<template>
  <aside class="ts-ai-right-sidebar" :style="sidebarStyle" aria-label="AI 工作区侧栏">
    <div
      class="ts-ai-right-sidebar-resizer"
      role="separator"
      tabindex="0"
      aria-label="调整右侧工作区宽度"
      :aria-valuenow="width"
      aria-valuemin="300"
      aria-valuemax="720"
      @pointerdown.prevent="startResize"
      @keydown.left.prevent="resizeBy(-24)"
      @keydown.right.prevent="resizeBy(24)"
    ></div>
    <header class="ts-ai-right-sidebar-head">
      <strong>工作区</strong>
      <button type="button" aria-label="关闭右侧工作区" title="关闭右侧工作区" @click="emit('close')">
        <app-icon name="Close" />
      </button>
    </header>
    <nav class="ts-ai-right-sidebar-tabs" role="tablist" aria-label="工作区内容">
      <button
        v-for="item in tabs"
        :key="item.id"
        type="button"
        role="tab"
        :aria-selected="activeId === item.id"
        :class="{ active: activeId === item.id }"
        @click="select(item.id)"
      >
        <app-icon :name="item.icon" />{{ item.label }}
      </button>
    </nav>
    <component
      :is="selectedTab.component"
      v-if="selectedTab"
      v-bind="tabContext"
      @open-file="emit('open-file', $event)"
      @attach-file="emit('attach-file', $event)"
      @context-file="emit('context-file', $event)"
    />
  </aside>
</template>

<script setup>
import { computed, onBeforeUnmount } from 'vue'
import AppIcon from '@/components/common/AppIcon.vue'
import AiSidebarFiles from './AiSidebarFiles.vue'
import AiSidebarProject from './AiSidebarProject.vue'
import AiSidebarChanges from './AiSidebarChanges.vue'
import { aiSidebarTabs, registerAiSidebarTab } from './aiSidebarRegistry'

const props = defineProps({
  messages: { type: Array, default: () => [] },
  files: { type: Array, default: () => [] },
  activeTab: { type: String, default: 'files' },
  projectId: { type: [Number, String], default: null },
  canReadBuiltin: Boolean,
  canReadExternal: Boolean,
  busy: Boolean,
  width: { type: Number, default: 360 },
})
const emit = defineEmits(['close', 'tab', 'open-file', 'attach-file', 'context-file', 'resize'])

registerAiSidebarTab({ id: 'files', label: '会话文件', icon: 'Document', order: 10, component: AiSidebarFiles })
registerAiSidebarTab({ id: 'project', label: '项目内容', icon: 'FolderOpened', order: 20, component: AiSidebarProject })
registerAiSidebarTab({ id: 'changes', label: '变更对比', icon: 'Operation', order: 30, component: AiSidebarChanges })

const tabs = aiSidebarTabs()
const activeId = computed(() => tabs.some(item => item.id === props.activeTab) ? props.activeTab : tabs[0]?.id)
const selectedTab = computed(() => tabs.find(item => item.id === activeId.value) || tabs[0])
const sidebarStyle = computed(() => ({ width: props.width + 'px', flexBasis: props.width + 'px' }))
const tabContext = computed(() => ({
  messages: props.messages,
  files: props.files,
  projectId: props.projectId,
  canReadBuiltin: props.canReadBuiltin,
  canReadExternal: props.canReadExternal,
  busy: props.busy,
}))
let resizeState

function clampWidth(value) {
  return Math.min(720, Math.max(300, Math.round(value)))
}

function startResize(event) {
  if (event.button !== 0 || resizeState) return
  event.currentTarget.setPointerCapture?.(event.pointerId)
  resizeState = { id: event.pointerId, start: event.clientX, width: props.width, target: event.currentTarget }
  window.addEventListener('pointermove', resize)
  window.addEventListener('pointerup', finishResize)
  window.addEventListener('pointercancel', finishResize)
}

function resize(event) {
  if (!resizeState || resizeState.id !== event.pointerId) return
  emit('resize', clampWidth(resizeState.width + resizeState.start - event.clientX))
}

function finishResize(event) {
  if (!resizeState || (event?.pointerId != null && resizeState.id !== event.pointerId)) return
  const active = resizeState
  resizeState = null
  window.removeEventListener('pointermove', resize)
  window.removeEventListener('pointerup', finishResize)
  window.removeEventListener('pointercancel', finishResize)
  if (active.target?.hasPointerCapture?.(active.id)) active.target.releasePointerCapture?.(active.id)
}

function resizeBy(delta) {
  emit('resize', clampWidth(props.width + delta))
}

onBeforeUnmount(() => finishResize())

function select(id) {
  emit('tab', id)
}
</script>

<style scoped>
.ts-ai-right-sidebar {
  position: relative;
  display: flex;
  flex: 0 0 auto;
  flex-direction: column;
  min-width: 300px;
  min-height: 0;
  border-left: 1px solid var(--tianshu-border-subtle);
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-text-primary);
}
.ts-ai-right-sidebar-resizer {
  position: absolute;
  z-index: 5;
  top: 0;
  bottom: 0;
  left: -5px;
  width: 10px;
  cursor: col-resize;
  touch-action: none;
}
.ts-ai-right-sidebar-resizer::before {
  position: absolute;
  top: 50%;
  left: 3px;
  width: 3px;
  height: 42px;
  border-radius: 3px;
  background: var(--tianshu-border-strong);
  content: '';
  transform: translateY(-50%);
}
.ts-ai-right-sidebar-resizer:hover::before,
.ts-ai-right-sidebar-resizer:focus-visible::before {
  background: var(--el-color-primary);
}
.ts-ai-right-sidebar-head,
.ts-ai-right-sidebar-tabs,
:deep(.ts-ai-right-sidebar-summary),
:deep(.ts-ai-right-file-actions),
:deep(.ts-ai-change-group > header) {
  display: flex;
  align-items: center;
  gap: 8px;
}
.ts-ai-right-sidebar-head { flex: none; justify-content: space-between; padding: 12px 14px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-ai-right-sidebar-head button,
:deep(.ts-ai-right-file-actions button) { border: 0; border-radius: 6px; color: var(--tianshu-text-secondary); background: transparent; cursor: pointer; font: inherit; }
.ts-ai-right-sidebar-head button { display: grid; width: 28px; height: 28px; place-items: center; }
.ts-ai-right-sidebar-head button:hover,
:deep(.ts-ai-right-file-actions button:hover) { color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); }
.ts-ai-right-sidebar-tabs { flex: none; padding: 8px 10px 0; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-ai-right-sidebar-tabs button { display: inline-flex; align-items: center; gap: 5px; min-width: 0; padding: 8px 9px 9px; border: 0; border-bottom: 2px solid transparent; color: var(--tianshu-text-secondary); background: transparent; cursor: pointer; font: inherit; font-size: 12px; white-space: nowrap; }
.ts-ai-right-sidebar-tabs button.active { border-bottom-color: var(--el-color-primary); color: var(--tianshu-primary-text); font-weight: 600; }
:deep(.ts-ai-right-sidebar-body) { display: flex; flex: 1; flex-direction: column; min-width: 0; min-height: 0; overflow: auto; padding: 12px; }
:deep(.ts-ai-right-sidebar-summary) { justify-content: space-between; flex: none; margin-bottom: 10px; color: var(--tianshu-text-secondary); font-size: 12px; }
:deep(.ts-ai-right-sidebar-summary strong) { color: var(--tianshu-text-primary); font-size: 13px; }
:deep(.ts-ai-right-file-list), :deep(.ts-ai-change-list) { display: grid; gap: 8px; }
:deep(.ts-ai-right-file) { display: grid; gap: 6px; padding: 9px; border: 1px solid var(--tianshu-border-subtle); border-radius: 9px; background: var(--tianshu-bg-soft); }
:deep(.ts-ai-right-file-main) { display: flex; min-width: 0; align-items: flex-start; gap: 8px; padding: 0; border: 0; color: inherit; background: transparent; cursor: pointer; font: inherit; text-align: left; }
:deep(.ts-ai-right-file-main > .el-icon) { flex: none; color: var(--tianshu-primary-text); margin-top: 2px; }
:deep(.ts-ai-right-file-main span) { display: grid; min-width: 0; gap: 3px; }
:deep(.ts-ai-right-file-main strong), :deep(.ts-ai-right-file-main small) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
:deep(.ts-ai-right-file-main strong) { font-size: 13px; }
:deep(.ts-ai-right-file-main small) { color: var(--tianshu-text-tertiary); font-size: 11px; }
:deep(.ts-ai-right-file-actions) { justify-content: flex-end; }
:deep(.ts-ai-right-file-actions button) { padding: 3px 7px; font-size: 12px; }
:deep(.ts-ai-right-empty) { margin: auto; max-width: 260px; color: var(--tianshu-text-tertiary); font-size: 13px; line-height: 1.7; text-align: center; }
:deep(.ts-ai-project-body) { padding: 8px; }
:deep(.ts-ai-project-body .sftp-workspace) { min-height: 0; height: 100%; }
:deep(.ts-ai-project-body .workspace-body) { gap: 8px; }
:deep(.ts-ai-project-body .directory) { border-radius: 7px; }
:deep(.ts-ai-project-body .file-client) { min-width: 0; }
:deep(.ts-ai-change-group) { padding: 9px; border: 1px solid var(--tianshu-border-subtle); border-radius: 9px; background: var(--tianshu-bg-soft); }
:deep(.ts-ai-change-group > header) { justify-content: space-between; min-width: 0; }
:deep(.ts-ai-change-group > header strong) { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12px; }
:deep(.ts-ai-change-group > header small) { flex: none; color: var(--tianshu-text-tertiary); font-size: 11px; }
:deep(.ts-ai-change-group .ts-change-journal) { margin: 8px 0 0; padding: 0; border: 0; background: transparent; }
@container chat (max-width: 760px) { .ts-ai-right-sidebar { min-width: 280px; flex-basis: min(360px, 42vw); } .ts-ai-right-sidebar-tabs { overflow-x: auto; } }
@media (max-width: 640px) { .ts-ai-right-sidebar { min-width: 0; flex: 0 0 100%; border-left: 0; border-top: 1px solid var(--tianshu-border-subtle); } }
</style>
