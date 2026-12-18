<template>
  <span v-for="(clause, i) in conditions" :key="i" class="clause">
    <b v-if="i">且</b><content-reference :value="clause.field" mode="trace" wrap />
    <span>{{ comparison(clause) }}</span>
    <content-reference v-if="clause.rightField" :value="clause.rightField" mode="trace" wrap />
  </span>
  <span v-if="!conditions.length">无条件</span>
</template>
<script setup>
import ContentReference from '@/components/common/ContentReference.vue'
import { scoreComparison } from '@/components/rule/preview/scoreFormula'
defineProps({ conditions: { type: Array, required: true } })
function comparison(clause) {
  const { symbol, threshold } = scoreComparison({ ...clause, value: clause.threshold, varType: clause.field?.valueType || clause.field?.varType },
    clause.operator, clause.threshold)
  return symbol + (threshold === '' || clause.rightField ? '' : ' ' + (clause.threshold == null ? '—' : threshold))
}
</script>
