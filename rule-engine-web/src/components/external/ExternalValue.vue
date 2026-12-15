<template>
  <span v-if="value?.kind === 'PATH' && value.protocolPath" class="protocol-path">
    <small>路径</small><code>{{ value.value }}</code>
  </span>
  <span v-else-if="value?.kind" class="bound-value">
    <operand-value-display :operand="value" decorated />
    <small v-if="value.refId != null" class="ref-id">#{{ value.refId }}</small>
  </span>
  <preview-code-editor v-else-if="value && typeof value === 'object'" class="structured" :label="label" :value="externalText('', value)" />
  <span v-else :class="{ empty: value == null || value === '' }">{{ externalText(field, value) }}</span>
</template>

<script setup>
import OperandValueDisplay from '@/components/common/OperandValueDisplay.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import { externalText } from '@/utils/externalPreview'
defineProps({ field: { type: String, default: '' }, value: { default: undefined }, label: String })
</script>

<style scoped>
.bound-value, .protocol-path { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 5px; min-width: 0; max-width: 100%; }
.protocol-path small, .ref-id, .empty { color: var(--tianshu-text-tertiary); font-size: inherit; }
.bound-value :deep(.content-ref) { font-size: inherit; }
.protocol-path code { color: var(--tianshu-primary-text); }
.structured { width: 100%; }
</style>
