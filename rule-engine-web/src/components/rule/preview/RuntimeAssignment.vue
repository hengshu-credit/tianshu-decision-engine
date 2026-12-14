<template>
  <div class="runtime-write">
    <div class="write-caption">动作赋值</div>
    <div class="write-value">
      <content-reference v-if="write.binding" mode="trace" :value="write.binding" wrap />
      <code v-else>{{ write.path }}</code>
      <span>=</span><strong>{{ write.display }}</strong>
    </div>
    <div class="write-hint">写入本次请求的执行上下文，供后续步骤读取。</div>
    <details>
      <summary>引擎调用与参数</summary>
      <div class="fc-expr-panel"><span>规则表达式</span><pre class="fc-expr" tabindex="0">{{ write.invocation }}</pre></div>
      <div class="fc-result-panel"><span>执行结果</span><pre class="fc-expr-result" tabindex="0">{{ JSON.stringify(write.trace.value, null, 2) ?? '未记录' }}</pre></div>
      <dl>
        <dt>字段路径</dt><dd>{{ write.path }}</dd>
        <dt>写入值</dt><dd>{{ JSON.stringify(write.value) }}</dd>
      </dl>
      <details>
        <summary>引擎表达式追踪</summary>
        <pre tabindex="0">{{ JSON.stringify(write.trace, null, 2) }}</pre>
      </details>
    </details>
  </div>
</template>
<script setup>
import ContentReference from '@/components/common/ContentReference.vue'
defineProps({ write: { type: Object, required: true } })
</script>
<style scoped>
.runtime-write { min-width: 0; font-size: 12px; line-height: 1.6; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.flow-trace-detail .runtime-write { border-top: 1px solid var(--tianshu-border-subtle); padding-top: 12px; margin-top: 14px; }
.write-caption { font-weight: 600; }
.write-value { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 10px 0; color: var(--tianshu-text-primary); }
.write-value :deep(.content-ref.content-ref--wrap) { width: max-content; flex-wrap: nowrap; }
.write-value :deep(.content-ref.content-ref--wrap .content-ref__segment) { min-width: 0; flex-shrink: 1; }
.write-value strong { font-size: 16px; color: var(--tianshu-success-text); font-variant-numeric: tabular-nums; }
.write-hint { color: var(--tianshu-text-tertiary); }
details { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--tianshu-border-subtle); }
summary { cursor: pointer; font-weight: 600; }
pre { overflow: auto; max-height: 200px; margin: 8px 0; padding: 8px; white-space: pre-wrap; background: var(--tianshu-bg-soft); font: 12px/1.6 Consolas, monospace; }
dl { display: grid; grid-template-columns: auto minmax(0,1fr); gap: 6px 14px; }
dd { margin: 0; font-family: Consolas, monospace; color: var(--tianshu-text-primary); }
</style>
