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
              >
                <app-icon name="ChatDotSquare" /><span>{{ row.title }}</span>
              </button>
              <button
                class="ts-more" type="button" :aria-label="'会话操作 ' + row.title" :disabled="locked"
                @click="showActions(row.id)"
              >•••</button>
            </div>
            <p v-if="s.historyError">暂时无法读取历史记录</p>
          </nav>
          <button type="button" :disabled="locked" @click="s.dialog = 'archive'">
            <app-icon name="FolderOpened" />归档聊天
          </button>
        </aside>
      </template>
    </AiPanel>
  </div>
  <el-empty v-else description="当前账户未获 AI 助手使用权限" />
</template>
<script setup>
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { allowed, assistant, switchConversation } from './session'
import { listSessions, sessionById } from './sessions'
import { getCurrentUser } from '@/security/permissionState'
import AiPanel from './AiPanel.vue'
const identity = computed(() => JSON.stringify([getCurrentUser()?.userId, getCurrentUser()?.permissionVersion]))
const s = computed(() => {
  return identity.value && assistant()
})
const recent = computed(() => listSessions(s.value))
function showActions(id) {
  s.value.actionId = id
  s.value.dialog = 'actions'
}
const route = useRoute()
const router = useRouter()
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
.ts-history button.ts-more { width: 30px; padding: 8px 4px; justify-content: center; color: var(--tianshu-text-tertiary); }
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
