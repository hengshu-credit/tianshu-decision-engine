<template>
  <div class="latest-version-choice">
    <el-checkbox :model-value="modelValue" :disabled="disabled || required" @update:model-value="$emit('update:modelValue', $event)">
      设为最新版
    </el-checkbox>
    <span>{{ required ? '首次发布将成为最新版' : modelValue ? '跟随最新版的引用将使用新版本' : '保留原最新版，新版本可单独引用' }}</span>
  </div>
</template>

<script setup>
defineProps({ modelValue: Boolean, disabled: Boolean, required: Boolean })
defineEmits(['update:modelValue'])
</script>

<style scoped>
.latest-version-choice {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0 12px;
  width: 100%;
  margin: 4px 0 12px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  line-height: 1.5;
}
.latest-version-choice .el-checkbox { margin-right: 0; }
</style>
