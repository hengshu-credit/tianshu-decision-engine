<template>
  <div class="threshold-list" :class="{ 'is-compact': compact, 'is-readonly': readOnly }">
    <div v-for="(threshold, index) in thresholds" :key="index" class="threshold-item" :data-validation-path="`$.thresholds[${index}]`">
      <div class="thresh-color-bar" :style="{ background: thresholdColor(index) }" />
      <div v-if="readOnly" class="thresh-range">{{ thresholdCondition(threshold) }}</div>
      <div v-else class="thresh-range">
        <el-select :model-value="threshold.operator || 'range'" :aria-label="'等级 ' + (index + 1) + ' 判断方式'"
          class="thresh-mode" size="small" @update:model-value="setOperator(threshold, $event)">
          <el-option label="区间" value="range" />
          <el-option label="为空" value="is_null" />
          <el-option label="不为空" value="not_null" />
        </el-select>
        <template v-if="!threshold.operator || threshold.operator === 'range'">
          <template v-for="side in sides" :key="side.key">
            <div class="thresh-end" :class="['is-' + side.key, mode(threshold, side.key)]">
              <el-select :model-value="mode(threshold, side.key)" :aria-label="'等级 ' + (index + 1) + ' ' + side.name + '类型'"
                class="thresh-mode" size="small" @update:model-value="setMode(threshold, side.key, $event)">
                <el-option label="数值" value="number" />
                <el-option label="内容" value="content" />
                <el-option :label="side.infinity" value="infinite" />
              </el-select>
              <el-input-number v-if="mode(threshold, side.key) === 'number'" :model-value="threshold[side.key]"
                :aria-label="'等级 ' + (index + 1) + ' ' + side.label" size="small" :controls="false"
                :min="side.key === 'max' && threshold.min != null ? threshold.min : -Infinity"
                @update:model-value="$emit('change-' + side.key, threshold, $event)" />
              <operand-picker v-else-if="mode(threshold, side.key) === 'content'" :value="threshold[side.key + 'Operand']"
                :vars="vars" :selected-vars="selectedVars" :functions="functions" expected-type="NUMBER"
                :placeholder="'选择' + side.name + '数值'" width="100%"
                @input="setOperand(threshold, side.key + 'Operand', $event)" />
              <button type="button" class="bound-toggle" :disabled="!!threshold[side.key + 'Infinite']"
                :aria-label="'等级 ' + (index + 1) + ' ' + side.name + (closed(threshold, side.key) ? '闭区间' : '开区间')"
                :title="closed(threshold, side.key) ? '包含边界，点击改为不包含' : '不包含边界，点击改为包含'"
                @click="toggle(threshold, side.key)">{{ closed(threshold, side.key) ? '≤' : '<' }}</button>
            </div>
            <span v-if="side.key === 'min'" class="thresh-sep">分数</span>
          </template>
        </template>
        <operand-picker v-else :value="threshold.nullOperand" :vars="vars" :selected-vars="selectedVars"
          :functions="functions" expected-type="NUMBER" placeholder="默认判断总分，可选数值内容" width="100%"
          @input="setOperand(threshold, 'nullOperand', $event)" />
      </div>
      <div class="thresh-result"><slot name="result" :threshold="threshold" /></div>
      <el-tag :color="thresholdColor(index)" effect="dark" size="small" :title="String(threshold.result ?? '')" class="thresh-badge">
        {{ threshold.result === 0 ? '0' : threshold.result || '等级 ' + (index + 1) }}
      </el-tag>
      <el-button v-if="!readOnly" link size="small" :icon="ElIconDelete" class="btn-delete thresh-remove"
        :aria-label="`删除等级 ${index + 1}`" @click="$emit('remove', index)" />
    </div>
    <slot v-if="thresholds.length === 0" name="empty" />
  </div>
</template>

<script>
import OperandPicker from '@/components/common/OperandPicker.vue'
import { inferOperandType } from '@/utils/operand'
import { thresholdCondition } from '@/utils/scorecardLevel'
import { markRaw } from 'vue'
import { Delete as ElIconDelete } from '@element-plus/icons-vue'

const THRESHOLD_COLORS = [
  '#52c41a', 'var(--el-color-primary)', '#fa8c16', '#f5222d', '#722ed1', '#13c2c2', '#eb2f96',
]

export default {
  name: 'ScoreThresholdEditor',
  components: { OperandPicker },
  props: {
    vars: { type: Array, default: () => [] },
    selectedVars: { type: Array, default: () => [] },
    functions: { type: Array, default: () => [] },
    thresholds: { type: Array, required: true }, compact: Boolean, readOnly: Boolean },
  emits: ['change', 'change-min', 'change-max', 'remove'],
  data: () => ({ ElIconDelete: markRaw(ElIconDelete), sides: [
    { key: 'min', name: '下界', label: '最小分数', infinity: '负无穷' },
    { key: 'max', name: '上界', label: '最大分数', infinity: '正无穷' },
  ] }),
  methods: {
    thresholdCondition,
    mode(row, side) {
      if (row[side + 'Infinite']) return 'infinite'
      return row[side + 'Operand'] || row[side + 'Mode'] === 'content' ? 'content' : 'number'
    },
    setOperator(row, operator) {
      if (operator === 'range') {
        this.$emit('change', row, { operator, nullOperand: null, min: 0, max: 50 })
      } else {
        this.$emit('change', row, { operator, min: null, max: null, minOperand: null, maxOperand: null,
          minMode: null, maxMode: null, minInfinite: false, maxInfinite: false, rangeBoundary: '[)' })
      }
    },
    setMode(row, side, mode) {
      const patch = { [side + 'Infinite']: mode === 'infinite', [side + 'Mode']: mode,
        [side + 'Operand']: null, [side]: null }
      if (mode === 'infinite') {
        const boundary = row.rangeBoundary || '[)'
        patch.rangeBoundary = side === 'min' ? '(' + boundary[1] : boundary[0] + ')'
      }
      this.$emit('change', row, patch)
    },
    setOperand(row, key, operand) {
      if (operand && inferOperandType(operand) !== 'NUMBER') {
        this.$message.warning('等级条件只能选择数值类型的内容')
        return
      }
      this.$emit('change', row, { [key]: operand || null })
    },
    closed(row, side) {
      if (row[side + 'Infinite']) return false
      const boundary = row.rangeBoundary || '[)'
      return side === 'min' ? boundary[0] === '[' : boundary[1] === ']'
    },
    toggle(row, side) {
      const [left, right] = row.rangeBoundary || '[)'
      const rangeBoundary = side === 'min' ? (left === '[' ? '(' : '[') + right : left + (right === ']' ? ')' : ']')
      this.$emit('change', row, { rangeBoundary })
    },
    thresholdColor(index) { return THRESHOLD_COLORS[index % THRESHOLD_COLORS.length] },
  },
}
</script>

<style scoped>
.threshold-list { display: flex; flex-direction: column; gap: 10px; }
.threshold-list.is-compact { gap: 8px; margin-bottom: 12px; }
.threshold-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-muted);
}
:where(.is-compact) .threshold-item { gap: 10px; padding: 8px 10px; }
.thresh-color-bar { width: 4px; height: 36px; border-radius: 2px; flex-shrink: 0; }
.thresh-range, .thresh-end { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; min-width: 0; }
.thresh-range { flex: 4 1 675px; color: var(--tianshu-text-primary); overflow-wrap: anywhere; }
.thresh-end { flex: 1 1 202px; }
.thresh-end.content { flex: 3 1 332px; }
.thresh-end.infinite { flex: 0 0 auto; }
.thresh-end.is-min { justify-content: flex-end; }
.thresh-end.is-max { justify-content: flex-start; }
.thresh-end.is-max .bound-toggle { order: -1; }
.thresh-mode { flex: 0 0 82px; }
.thresh-end :deep(.el-input-number), .thresh-range > .operand-picker, .thresh-end .operand-picker { flex: 1 1 78px; width: 0; min-width: 0; }
.bound-toggle { flex: none; width: 28px; min-height: 28px; background: var(--tianshu-bg-surface); color: var(--tianshu-primary-text);
  border: 1px solid var(--tianshu-border-subtle); border-radius: 4px; font-size: 16px; cursor: pointer; }
.bound-toggle:hover:not(:disabled), .bound-toggle:focus-visible { border-color: var(--el-color-primary); }
.bound-toggle:disabled { cursor: default; background: transparent; color: var(--tianshu-text-secondary); }
.thresh-sep { font-size: 12px; color: var(--tianshu-text-secondary); white-space: nowrap; }
.thresh-result { flex: 1 1 145px; min-width: 0; }
.thresh-badge { flex-shrink: 0; max-width: 140px; border-color: transparent !important; }
.thresh-badge :deep(.el-tag__content) { overflow: hidden; text-overflow: ellipsis; }
.threshold-list { container-type: inline-size; }
@container (max-width: 1000px) {
  .thresh-range { flex-basis: calc(100% - 16px); }
  .thresh-result { margin-inline-start: 16px; }
}
@container (max-width: 790px) {
  .thresh-range > .thresh-mode { flex-basis: 100%; }
  .thresh-end.content { flex-basis: 290px; }
}
@container (max-width: 670px) {
  .thresh-end, .thresh-end.content, .thresh-end.infinite { flex-basis: 100%; }
  .thresh-sep { margin: 0 auto; }
  .thresh-remove { margin-inline-start: auto; }
}
@container (max-width: 410px) {
  .thresh-end.content { display: grid; grid-template-columns: 1fr 28px; }
  .thresh-end.content.is-max { grid-template-columns: 28px 1fr; }
  .thresh-end.content .thresh-mode { grid-column: 1 / -1; order: -2; width: 100%; }
  .thresh-end.content .operand-picker { width: 100%; }
  .thresh-badge { display: none; }
}
</style>
