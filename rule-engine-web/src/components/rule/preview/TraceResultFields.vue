<template>
  <dl class="trace-results" aria-label="执行结果" tabindex="0">
    <template v-for="field in fields" :key="field.code">
      <dt><content-reference mode="trace" :value="field.operand" wrap /></dt>
      <dd><span aria-hidden="true">=</span><code class="result-value">{{ field.text }}</code></dd>
    </template>
  </dl>
</template>

<script setup>
import ContentReference from '@/components/common/ContentReference.vue'

defineProps({ fields: { type: Array, required: true } })
</script>

<style scoped>
.trace-results {
  display: grid;
  grid-template-columns: fit-content(min(64%, 360px)) minmax(0, 1fr);
  align-items: start;
  gap: 6px 12px;
  max-height: 240px;
  overflow: auto;
  margin: 0;
  font-size: 12px;
  line-height: 20px;
  color: var(--tianshu-text-primary);
  overflow-wrap: anywhere;
}
dt, dd { min-width: 0; margin: 0; }
dt :deep(.content-ref) { flex-wrap: wrap; }
dd { display: flex; align-items: baseline; gap: 10px; color: var(--tianshu-text-tertiary); }
.result-value {
  min-width: 0;
  color: var(--tianshu-success-text);
  font-weight: 600;
  white-space: pre-wrap;
}
</style>
