<template>
  <div class="rule-designer-version-select" data-testid="designer-version-control">
    <span>{{ label }}</span>
    <el-select
      :model-value="modelValue"
      :loading="loading"
      :disabled="disabled"
      size="small"
      :aria-label="'选择' + label"
      :data-testid="testId"
      :placeholder="'选择' + label"
      @visible-change="$emit('visible-change', $event)"
      @change="$emit('change', $event)"
    >
      <el-option-group v-for="group in optionGroups" :key="group.label" :label="group.label">
        <el-option
          v-for="item in group.options"
          :key="item.value"
          :label="item.label"
          :value="item.value"
        >
          <div class="version-option">
            <span class="version-option__label" :title="item.sourceLabel || item.label">{{ item.label }}</span>
            <button v-if="allowDelete && item.state === 'DRAFT'" v-permission="'rule:edit'" type="button" class="delete-draft" :aria-label="`删除${item.label}`" :disabled="disabled" @click.stop="$emit('delete', item)">删除</button>
          </div>
        </el-option>
      </el-option-group>
    </el-select>
  </div>
</template>

<script>
/**
 * 受控版本选择器。modelValue 使用 VERSION:快照主键 或 REVISION:修订主键。
 * change 只报告切换意图，等待父组件处理未保存修改后才改变选中项。删除事件单独传出完整草稿行。
 */
export default {
  name: 'RuleDesignerVersionSelect',
  props: {
    label: { type: String, default: '规则版本' },
    testId: { type: String, default: 'designer-version-select' },
    options: { type: Array, default: () => [] },
    modelValue: { type: String, default: '' },
    loading: { type: Boolean, default: false },
    disabled: { type: Boolean, default: false },
    allowDelete: { type: Boolean, default: true },
  },
  emits: ['change', 'delete', 'visible-change'],
  computed: {
    revisionOptions() {
      return this.options.filter((item) => item.group === 'REVISION')
    },
    versionOptions() {
      return this.options.filter((item) => item.group === 'VERSION')
    },
    optionGroups() {
      return [
        { label: '生产版本', options: this.versionOptions },
        { label: '草稿与评审记录', options: this.revisionOptions },
      ].filter(group => group.options.length)
    },
  },
}
</script>

<style scoped>
.rule-designer-version-select {
  display: flex;
  max-width: 100%;
  min-width: 0;
  align-items: center;
  gap: 8px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  white-space: nowrap;
}

.rule-designer-version-select .el-select {
  width: 184px;
  min-width: 0;
}
.version-option { display: flex; align-items: center; justify-content: space-between; gap: 12px; height: 100%; }
.version-option__label { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.delete-draft { flex: none; padding: 2px 8px; line-height: 20px; color: var(--tianshu-text-primary); background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border-subtle); border-radius: 4px; cursor: pointer; }
.delete-draft:focus-visible { outline: 2px solid var(--el-color-primary); }
</style>
