<template>
  <div class="impact">
    <div class="spread">
      <strong>通过率变化</strong>
      <span class="delta" :class="{ up: stats.delta > 0 }"
        >{{ stats.delta > 0 ? '+' : '' }}{{ ((100 * stats.delta) / logs.length).toFixed(2) }} pp</span
      >
    </div>
    <div v-for="(value, i) in [stats.before[0], stats.after[0]]" :key="i" class="bar-row">
      <span>{{ i ? '调整后' : '调整前' }}</span>
      <div><i :style="{ width: rate(value) }"></i></div>
      <b>{{ rate(value) }}</b>
    </div>
  </div>
</template>
<script setup>
import { rate, logs } from './policy.mjs'
defineProps({ stats: Object })
</script>
