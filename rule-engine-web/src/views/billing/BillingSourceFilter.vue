<template>
  <el-form-item label="账单来源" required class="billing-source-filter">
    <el-select :model-value="modelValue" aria-label="账单来源" :clearable="false" :disabled="disabled"
      popper-class="filter-select-options" style="width: 160px" @change="select">
      <el-option value="customer" :label="summary ? '客户计费汇总' : '客户计费明细'" />
      <el-option value="legacy" label="历史计费与成本" />
    </el-select>
  </el-form-item>
</template>
<script setup>
const props = defineProps({
  modelValue: { type: String, required: true, validator: value => ['customer', 'legacy'].includes(value) },
  summary: Boolean,
  disabled: Boolean,
})
const emit = defineEmits(['update:modelValue', 'change'])
function select(value) {
  if (props.disabled || value === props.modelValue || !['customer', 'legacy'].includes(value)) return
  emit('update:modelValue', value)
  emit('change', value)
}
</script>
