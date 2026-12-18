<template>
  <section v-if="changes?.length" class="ts-change-journal" aria-label="引擎变更记录">
    <div class="cj-head">
      <strong>本轮修改的引擎内容</strong>
      <button type="button" :disabled="disabled || changes.every((item) => item.restored)" @click="restoreAll">整体复原</button>
    </div>
    <div v-for="change in changes" :key="change.id" class="cj-row">
      <div><strong>{{ change.label || change.tool }}</strong><small>{{ change.resourceType || change.tool }}<template v-if="change.resourceId"> · #{{ change.resourceId }}</template></small><details v-if="change.before || change.after"><summary>查看前后摘要</summary><pre>{{ format(change.before) }}
→
{{ format(change.after) }}</pre></details></div>
      <button type="button" :disabled="disabled || change.restored" @click="restoreOne(change)">{{ change.restored ? '已复原' : '复原此项' }}</button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>
<script setup>
import { ref } from 'vue'
import { assistant } from './session'
import { saveTurnChange } from '@/api/assistant'
const props = defineProps({ changes: { type: Array, required: true }, turnId: String, disabled: Boolean })
const emit = defineEmits(['update'])
const s = assistant()
const error = ref('')
const format = (value) => value == null ? '—' : JSON.stringify(value, null, 2)
async function restoreOne(change) {
  if (props.disabled || change.restored) return
  error.value = ''
  try {
    const { restoreEngineChange } = await import('./engineActions')
    await restoreEngineChange(change)
    const restored = { ...change, restored: '已复原' }
    emit('update', props.changes.map((item) => item.id === change.id ? restored : item))
    await saveTurnChange(s.conversation, { turnId: props.turnId, change: restored, local: false })
  } catch (e) { error.value = e.message || '复原失败，请刷新后核对引擎状态' }
}
async function restoreAll() {
  for (const change of props.changes) if (!change.restored) await restoreOne(change)
}
</script>
<style scoped>
.ts-change-journal { margin-top: 10px; padding: 10px; border: 1px solid var(--tianshu-border-subtle); border-radius: 8px; background: var(--tianshu-bg-muted); }
.cj-head, .cj-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.cj-row { padding-top: 8px; margin-top: 8px; border-top: 1px solid var(--tianshu-border-subtle); }
.cj-row div { min-width: 0; display: grid; gap: 2px; }
.cj-row small { color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.cj-row details { margin-top: 5px; color: var(--tianshu-text-secondary); }
.cj-row pre { max-height: 180px; overflow: auto; white-space: pre-wrap; margin: 5px 0 0; font-size: 12px; }
.ts-change-journal button { border: 1px solid var(--tianshu-border); background: var(--tianshu-bg-surface); color: inherit; border-radius: 6px; padding: 4px 8px; white-space: nowrap; }
.ts-change-journal p { color: var(--tianshu-danger-text); margin: 8px 0 0; }
</style>
