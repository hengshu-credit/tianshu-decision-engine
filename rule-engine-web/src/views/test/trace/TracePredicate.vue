<template>
  <span v-if="value.children?.length" class="predicate-group" :class="{ nested: nested && value.children.length > 1 }">
    <template v-for="(child,i) in value.children" :key="i">
      <b v-if="i" class="logic">{{ value.op === 'OR' ? '或' : '且' }}</b>
      <trace-predicate :value="child" nested />
    </template>
  </span>
  <score-condition v-else-if="value.field" :conditions="[value]" />
  <span v-else class="muted">{{ value.children ? '无条件' : '条件未记录' }}</span>
</template>
<script setup>
import ScoreCondition from './ScoreCondition.vue'
defineProps({ value: { type: Object, required: true }, nested: Boolean })
</script>
