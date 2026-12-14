<template>
  <span class="trace-field">
    <content-reference :value="operand" mode="trace" wrap />
    <strong v-if="show" class="trace-field__actual">= {{ displayValue(value) }}</strong>
  </span>
</template>
<script setup>
import ContentReference from '@/components/common/ContentReference.vue'
import { displayValue } from './runtimeWrite'
defineProps({ operand: Object, value: { default: undefined }, show: Boolean })
</script>
<style scoped>
.trace-field { display: inline-flex; align-items: center; flex-wrap: wrap; max-width: 100%; min-width: 0; }
.trace-field__actual { background: var(--tianshu-bg-muted); color: var(--tianshu-text-primary); padding: 0 5px; font: 600 12px/20px Consolas, monospace; overflow-wrap: anywhere; }
</style>
