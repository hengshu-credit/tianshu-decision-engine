<template>
  <div class="runtime-write">
    <div class="write-value">
      <content-reference mode="trace" :value="write.operand" wrap />
      <span>=</span><strong>{{ write.display }}</strong>
    </div>
    <details v-if="!compact">
      <summary>引擎调用</summary>
      <div class="fc-expr-panel">
        <span v-if="structured">规则表达式</span>
        <pre class="fc-expr" tabindex="0">{{ write.invocation }}</pre>
      </div>
      <div v-if="structured" class="fc-result-panel">
        <span>执行结果</span>
        <pre class="fc-expr-result" tabindex="0">{{ JSON.stringify(write.value, null, 2) }}</pre>
      </div>
    </details>
  </div>
</template>
<script setup>
import { computed } from 'vue'
import ContentReference from '@/components/common/ContentReference.vue'
const props = defineProps({ write: { type: Object, required: true }, compact: Boolean })
const structured = computed(() => props.write.value != null && typeof props.write.value === 'object')
</script>
<style scoped>
.runtime-write { min-width: 0; font-size: 12px; line-height: 1.6; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.flow-trace-detail .runtime-write { border-top: 1px solid var(--tianshu-border-subtle); padding-top: 12px; margin-top: 14px; }
.write-value { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; color: var(--tianshu-text-primary); }
.write-value :deep(.content-ref) { flex-wrap: wrap; }
.write-value strong { font-size: 16px; color: var(--tianshu-success-text); font-variant-numeric: tabular-nums; }
details { margin-top: 6px; color: var(--tianshu-text-tertiary); }
summary { cursor: pointer; width: fit-content; }
pre { overflow: auto; max-height: 200px; margin: 6px 0 0; padding: 8px; white-space: pre-wrap; background: var(--tianshu-bg-soft); font: 12px/1.6 Consolas, monospace; }
</style>
