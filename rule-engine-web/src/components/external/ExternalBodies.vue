<template>
  <div class="bodies">
    <div v-for="body in formatted" :key="body.label" class="body-column">
      <strong>{{ body.label }} <small v-if="body.text !== undefined && body.origin">{{ body.origin }}</small></strong>
      <preview-code-editor v-if="body.text !== undefined" :value="body.text" :label="body.label" :min-lines="pairedLines" />
      <p v-else>{{ body.empty || '未记录' }}</p>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'

const props = defineProps({ bodies: { type: Array, required: true } })
const formatted = computed(() => props.bodies.map(({ label, origin, empty, value }) => ({
  label, origin, empty, text: JSON.stringify(value, null, 2),
})))
const pairedLines = computed(() => Math.max(1, ...formatted.value.map(body => body.text?.split('\n', 12).length || 0)))
</script>

<style scoped>
.bodies { display: flex; flex-wrap: wrap; gap: 12px; min-width: 0; }
.body-column { display: grid; grid-template-rows: auto 1fr; min-width: 0; flex: 1 1 300px; }
strong { font-size: 13px; margin-bottom: 6px; }
small { margin-left: 6px; font-weight: 400; font-size: 12px; color: var(--tianshu-text-secondary); }
p { margin: 0; background: var(--tianshu-bg-soft); padding: 9px 12px; border-radius: 4px; color: var(--tianshu-text-secondary); }
</style>
