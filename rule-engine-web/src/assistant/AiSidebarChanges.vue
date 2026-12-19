<template>
  <section class="ts-ai-right-sidebar-body" role="tabpanel" aria-label="变更对比">
    <div class="ts-ai-right-sidebar-summary">
      <strong>变更对比</strong>
      <span>{{ changeGroups.length }} 轮</span>
    </div>
    <div v-if="changeGroups.length" class="ts-ai-change-list">
      <article v-for="group in changeGroups" :key="group.key" class="ts-ai-change-group">
        <header>
          <strong>{{ group.title }}</strong>
          <small>{{ group.changes.length }} 项 · {{ group.time }}</small>
        </header>
        <ChangeJournal
          :changes="group.message.changes"
          :turn-id="group.message.turnId"
          :disabled="busy"
          @update="group.message.changes = $event"
        />
      </article>
    </div>
    <p v-else class="ts-ai-right-empty">执行需要确认的引擎变更后，前后摘要和复原入口会显示在这里。</p>
  </section>
</template>

<script setup>
import { computed } from 'vue'
import ChangeJournal from './ChangeJournal.vue'

const props = defineProps({
  messages: { type: Array, default: () => [] },
  busy: Boolean,
})

const changeGroups = computed(() => props.messages
  .map((message, index) => {
    if (!message.changes?.length) return null
    return {
      key: message.turnId || String(index),
      title: message.text || '本轮引擎变更',
      time: message.model || '天枢助手',
      message,
      changes: message.changes,
    }
  })
  .filter(Boolean)
  .toReversed())
</script>
