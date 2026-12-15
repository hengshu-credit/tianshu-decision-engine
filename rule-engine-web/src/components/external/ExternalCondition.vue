<template>
  <div v-if="Array.isArray(condition?.children)" class="condition-group">
    <strong class="join">{{ (condition.operator || condition.op) === 'OR' ? '或' : '且' }}</strong>
    <span v-if="!condition.children.length">未设置条件</span>
    <external-condition v-for="(child,i) in condition.children" :key="i" :condition="child" />
  </div>
  <external-condition v-else-if="condition?.condition" :condition="condition.condition" />
  <div v-else-if="left != null" class="condition-leaf">
    <external-value :value="left" />
    <b>{{ operators[condition.operator] || condition.operator || '等于' }}</b>
    <template v-if="right !== undefined">
      <span v-if="Array.isArray(right)" class="options"><external-value v-for="(option,index) in right" :key="index" :value="option" /></span>
      <code v-else-if="typeof right === 'boolean'">{{ right }}</code>
      <external-value v-else :value="right" />
    </template>
  </div>
  <external-value v-else :value="condition" />
</template>

<script setup>
import { computed } from 'vue'
import ExternalValue from './ExternalValue.vue'
const props = defineProps({ condition: { default: null } })
const left = computed(() => props.condition?.left ?? props.condition?.path ?? props.condition?.field ?? props.condition?.varCode)
const right = computed(() => {
  const item = props.condition || {}
  if (Object.hasOwn(item, 'right')) return item.right
  return Object.hasOwn(item, 'value') ? item.value : item.values
})
const operators = {
  '==': '等于', '!=': '不等于', '>': '大于', '<': '小于', '>=': '大于等于', '<=': '小于等于',
  starts_with: '开头为', ends_with: '结尾为', contains: '包含', exists: '存在', missing: '不存在',
  in: '属于', not_in: '不属于', is_null: '为空', is_not_null: '不为空', not_null: '不为空', is_true: '为真', is_false: '为假',
  not_empty: '非空', is_empty: '为空', not_exists: '不存在', present: '存在', eq: '等于', ne: '不等于',
  between: '介于', not_between: '不在区间', not_contains: '不包含',
}
</script>
<style scoped>
.condition-group { border-inline-start: 2px solid var(--tianshu-border); padding-inline-start: 10px; }
.condition-group .condition-group { margin-inline-start: calc(4ch - 12px); margin-top: 6px; }
.join { display: inline-block; padding: 0 8px; background: var(--tianshu-info-bg); color: var(--tianshu-info-text); border-radius: 10px; font-size: 12px; }
.condition-leaf { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; padding: 3px 0; }
.condition-leaf b { color: var(--tianshu-text-secondary); font-size: 12px; }
.options { display: inline-flex; gap: 4px; flex-wrap: wrap; }
.options > *, .condition-leaf code { background: var(--tianshu-primary-soft-bg); color: var(--tianshu-primary-text); padding: 0 5px; border-radius: 3px; }
</style>
