<template>
  <div v-if="allowed()" :key="identity" class="ts-workbench">
    <AiPanel full>
      <template #history="{ clear, resume, locked }">
        <aside class="ts-history" aria-label="会话记录">
          <button class="ts-start" :disabled="locked" @click="clear">
            <app-icon name="Plus" />新建会话
          </button>
          <h3>会话记录</h3>
          <nav aria-label="最近的会话">
            <div v-for="row in recent" :key="row.id" class="ts-history-row">
              <button
                type="button"
                :disabled="locked"
                :title="row.title"
                :aria-current="row.id === s.conversation ? 'true' : undefined"
                @click="resume(row.id)"
                @contextmenu.prevent="openContextMenu($event, row)"
                @keydown="keyboardContextMenu($event, row)"
              >
                <app-icon name="ChatDotSquare" /><app-icon v-if="row.pinned" name="StarFilled" class="ts-pinned-icon" /><span>{{ row.title }}</span>
              </button>
            </div>
            <p v-if="s.historyError">暂时无法读取历史记录</p>
          </nav>
          <button type="button" :disabled="locked" @click="s.dialog = 'archive'">
            <app-icon name="FolderOpened" />归档聊天
          </button>
        </aside>
      </template>
    </AiPanel>
    <Teleport to="body">
      <div
        v-if="contextMenu"
        ref="contextMenuElement"
        class="ts-session-context-menu"
        role="menu"
        aria-label="会话操作"
        :style="contextMenuStyle"
        @contextmenu.prevent
        @pointerdown.stop
      >
        <strong :title="contextMenu.row.title">{{ contextMenu.row.title }}</strong>
        <button type="button" role="menuitem" @click="resumeFromContext">打开会话</button>
        <button type="button" role="menuitem" @click="pinFromContext">
          {{ contextMenu.row.pinned ? '取消置顶' : '置顶会话' }}
        </button>
        <button type="button" role="menuitem" @click="renameFromContext">重命名会话</button>
        <button type="button" role="menuitem" @click="forkFromContext">分叉会话</button>
        <button v-if="contextMenu.row.messages.length" type="button" role="menuitem" @click="exportFromContext">
          导出为 Markdown
        </button>
        <button v-if="contextMenu.row.persisted" type="button" role="menuitem" @click="copyFromContext">
          复制会话链接
        </button>
        <button
          v-if="contextMenu.row.persisted && contextMenu.row.id !== s.conversation && !s.archived"
          type="button"
          role="menuitem"
          @click="referenceFromContext"
        >
          引用到当前会话
        </button>
        <button v-if="contextMenu.row.messages.length" type="button" role="menuitem" @click="archiveFromContext">
          {{ contextMenu.row.archived ? '恢复会话' : '归档会话' }}
        </button>
        <button type="button" role="menuitem" class="danger" @click="deleteFromContext">删除会话</button>
      </div>
    </Teleport>
  </div>
  <el-empty v-else description="当前账户未获 AI 助手使用权限" />
</template>
<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { allowed, archiveConversation, assistant, deleteConversation, forkConversation, switchConversation } from './session'
import { conversationLink, exportConversation } from './conversationFiles'
import { listSessions, sessionById, updateSessionMetadata } from './sessions'
import { getCurrentUser } from '@/security/permissionState'
import AiPanel from './AiPanel.vue'
const identity = computed(() => JSON.stringify([getCurrentUser()?.userId, getCurrentUser()?.permissionVersion]))
const s = computed(() => {
  return identity.value && assistant()
})
const recent = computed(() => listSessions(s.value))
const contextMenu = ref(null)
const contextMenuElement = ref()
const contextMenuStyle = computed(() => ({
  left: (contextMenu.value?.x || 0) + 'px',
  top: (contextMenu.value?.y || 0) + 'px',
}))
const busy = computed(() => Boolean(s.value?.controller || s.value?.engineBusy || s.value?.authorizing || s.value?.officePending))
function closeContextMenu() {
  contextMenu.value = null
}
async function openContextMenu(event, row) {
  if (busy.value) return
  const rect = event.currentTarget?.getBoundingClientRect?.()
  contextMenu.value = {
    row,
    x: event.clientX || rect?.left || 0,
    y: event.clientY || rect?.bottom || 0,
  }
  await nextTick()
  const menu = contextMenuElement.value
  if (!menu) return
  const margin = 8
  const x = Math.min(contextMenu.value.x, window.innerWidth - menu.offsetWidth - margin)
  const y = Math.min(contextMenu.value.y, window.innerHeight - menu.offsetHeight - margin)
  contextMenu.value = { ...contextMenu.value, x: Math.max(margin, x), y: Math.max(margin, y) }
}
function keyboardContextMenu(event, row) {
  if (event.key !== 'ContextMenu' && !(event.shiftKey && event.key === 'F10')) return
  event.preventDefault()
  openContextMenu({ currentTarget: event.currentTarget, clientX: 0, clientY: 0 }, row)
}
function resumeFromContext() {
  const id = contextMenu.value?.row.id
  closeContextMenu()
  if (id) switchConversation(s.value, id)
}
function pinFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (row) updateSessionMetadata(s.value, row.id, { pinned: !row.pinned })
}
async function renameFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (!row) return
  try {
    const { value } = await ElMessageBox.prompt('请输入会话名称。', '重命名会话', {
      inputValue: row.title,
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: (value) => String(value || '').trim().length > 0 || '会话名称不能为空',
    })
    updateSessionMetadata(s.value, row.id, { title: String(value).trim() })
  } catch (error) {
    if (!['cancel', 'close'].includes(error)) ElMessage.error('重命名失败，请重试')
  }
}
function forkFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (row && forkConversation(s.value, row.id)) ElMessage.success('已创建分叉会话')
}
function exportFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (row) exportConversation(row)
}
async function copyFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (!row) return
  try {
    await navigator.clipboard.writeText(conversationLink(row.id))
    ElMessage.success('会话链接已复制')
  } catch {
    ElMessage.warning('复制失败，请在会话搜索中手动复制链接')
  }
}
function referenceFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (!row) return
  const link = conversationLink(row.id)
  if (s.value.text.length + link.length + 2 > 16000) return ElMessage.warning('输入内容过长，请先缩短当前草稿')
  if (!s.value.text.includes(link)) s.value.text += (s.value.text ? '\n' : '') + link + '\n'
}
async function archiveFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (!row) return
  try {
    await archiveConversation(s.value, row.id, !row.archived)
  } catch {
    ElMessage.error(row.archived ? '恢复失败，请刷新后重试' : '归档失败，请刷新后重试')
  }
}
async function deleteFromContext() {
  const row = contextMenu.value?.row
  closeContextMenu()
  if (!row || busy.value) return
  try {
    await ElMessageBox.confirm('将永久删除「' + row.title + '」及其临时文件，删除后无法恢复。', '确认删除会话', {
      confirmButtonText: '确认删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
    await deleteConversation(s.value, row.id)
  } catch (error) {
    if (!['cancel', 'close'].includes(error)) ElMessage.error('删除失败，请重试')
  }
}
function handleDocumentPointerDown(event) {
  if (!event.target?.closest?.('.ts-session-context-menu')) closeContextMenu()
}
const route = useRoute()
const router = useRouter()
document.addEventListener('pointerdown', handleDocumentPointerDown, true)
onBeforeUnmount(() => document.removeEventListener('pointerdown', handleDocumentPointerDown, true))
watch(
  () => [route.name, route.query.conversation, s.value.loaded, s.value.loading],
  ([name, id, loaded, loading]) => {
    if (name !== 'AiWorkbench' || !id || !loaded || loading || !allowed()) return
    if (!sessionById(s.value, id)) ElMessage.warning('会话不存在、已过期或无权访问')
    else if (s.value.controller || s.value.engineBusy || s.value.authorizing || s.value.officePending)
      ElMessage.warning('请在当前任务结束后打开链接')
    else switchConversation(s.value, id)
    router.replace({ name, query: { ...route.query, conversation: undefined } })
  },
  { immediate: true },
)
</script>
<style>
.ts-workbench {
  display: flex;
  height: 100%;
  min-height: 0;
  min-width: 0;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 12px;
  background: var(--tianshu-bg-surface);
  overflow: hidden;
  container: workbench / inline-size;
}
.ts-workbench > .ts-ai-chat {
  flex: 1;
}
.ts-history {
  display: flex;
  flex-direction: column;
  width: clamp(204px, 15%, 246px);
  flex: none;
  border-right: 1px solid var(--tianshu-border-subtle);
  background: color-mix(in srgb, var(--tianshu-primary-soft-bg) 36%, var(--tianshu-bg-surface));
  padding: 12px;
}
.ts-history button {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  padding: 11px 12px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--tianshu-text-primary);
  cursor: pointer;
  font: inherit;
  font-size: 14px;
  text-align: left;
  line-height: 1.45;
}
.ts-history button:disabled {
  cursor: default;
}
.ts-history button span {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ts-history .el-icon {
  flex: none;
  font-size: 16px;
}
.ts-history .ts-pinned-icon { color: var(--tianshu-warning-text); font-size: 13px; }
.ts-history h3,
.ts-history p {
  font-size: 13px;
  color: var(--tianshu-text-tertiary);
  font-weight: 500;
  margin: 24px 10px 12px;
}
.ts-history nav {
  flex: 1;
  overflow: auto;
  min-height: 0;
}
.ts-history-row { display: flex; align-items: center; gap: 2px; }
.ts-history-row button:first-child { min-width: 0; flex: 1; padding-right: 4px; }
.ts-history > button:last-child { margin-top: 8px; }
.ts-history nav button {
  margin-bottom: 4px;
}
.ts-history button:is(:hover, [aria-current='true']) {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
}
.ts-history button.ts-start {
  justify-content: center;
  font-weight: 600;
  background: var(--tianshu-brand-background);
  color: var(--tianshu-brand-foreground);
  padding: 10px;
  box-shadow: var(--tianshu-shadow-small);
}
.ts-history .ts-start:hover {
  filter: brightness(1.06);
}
.ts-session-context-menu {
  position: fixed;
  z-index: 2147483000;
  display: flex;
  width: 224px;
  max-width: calc(100vw - 16px);
  flex-direction: column;
  gap: 4px;
  padding: 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 10px;
  background: var(--tianshu-bg-elevated);
  box-shadow: var(--tianshu-shadow-large, var(--tianshu-shadow-medium));
}
.ts-session-context-menu strong {
  padding: 6px 9px 8px;
  overflow: hidden;
  color: var(--tianshu-text-primary);
  font-size: 13px;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-session-context-menu button {
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: 7px;
  color: var(--tianshu-text-primary);
  background: transparent;
  cursor: pointer;
  font: inherit;
  text-align: left;
}
.ts-session-context-menu button:hover,
.ts-session-context-menu button:focus-visible {
  color: var(--tianshu-primary-text);
  background: var(--tianshu-primary-soft-bg);
  outline: none;
}
.ts-session-context-menu button.danger { color: var(--tianshu-danger-text); }
@container workbench (max-width: 1000px) {
  .ts-history {
    display: none;
  }
}
@container workbench (min-width: 1001px) {
  .ts-workbench .ts-chat-head .ts-new {
    display: none;
  }
}
</style>
