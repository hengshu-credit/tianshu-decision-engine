<template>
  <span v-if="total > 0 && value != null" class="trace-rate" :title="fmt(value) + ' / ' + fmt(total)">
    <span><i :style="{ width: Math.min(100, 100 * value / total) + '%' }" /></span>
    {{ rate(value, total) }}
  </span>
  <span v-else>—</span>
</template>
<script setup>
import { fmt, rate } from './format'
defineProps({ value: Number, total: Number })
</script>
