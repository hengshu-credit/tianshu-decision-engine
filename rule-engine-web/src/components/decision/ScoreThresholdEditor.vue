<template>
  <div class="threshold-list" :class="{ 'is-compact': compact, 'is-readonly': readOnly }">
    <div v-for="(threshold, index) in thresholds" :key="draftsFor(threshold).key" class="threshold-item" :data-validation-path="`$.thresholds[${index}]`">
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
                :min="side.key === 'max' ? minimumForUpperBound(threshold) : -Infinity"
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

const boundKeys = side => [side, side + 'Mode', side + 'Operand', side + 'Infinite']
const conditionKeys = ['operator', 'nullOperand', 'rangeBoundary', ...boundKeys('min'), ...boundKeys('max')]

// 保留原本缺省的属性，切回旧配置时不额外写入默认值，避免误报未保存修改。
const snapshot = (row, keys) => Object.fromEntries(keys.map(key => [key, row[key]]))

export default {
  name: 'ScoreThresholdEditor',
  components: { OperandPicker },
  props: {
    vars: { type: Array, default: () => [] },
    selectedVars: { type: Array, default: () => [] },
    functions: { type: Array, default: () => [] },
    thresholds: { type: Array, required: true }, compact: Boolean, readOnly: Boolean },
  emits: ['change', 'change-min', 'change-max', 'remove'],
  data: () => ({
    ElIconDelete: markRaw(ElIconDelete),
    drafts: markRaw(new WeakMap()),
    sides: [
      { key: 'min', name: '下界', label: '最小分数', infinity: '负无穷' },
      { key: 'max', name: '上界', label: '最大分数', infinity: '正无穷' },
    ],
  }),
  methods: {
    thresholdCondition,
    // 临时输入只跟随当前编辑器里的等级对象，不进入 modelJson、引用收集或其他版本。
    draftsFor(row) {
      if (!this.drafts.has(row)) {
        this.drafts.set(row, { key: Symbol(), initialBoundary: row.rangeBoundary, operators: {}, min: {}, max: {} })
      }
      return this.drafts.get(row)
    },
    minimumForUpperBound(row) {
      // 切走期间下界可能已调整。重新挂载输入框时不能把旧上界自动改成新下界。
      if (row.min == null || (row.max != null && row.max < row.min)) return -Infinity
      return row.min
    },
    storedBoundary(row, boundary) {
      const initial = this.draftsFor(row).initialBoundary
      return boundary === '[)' && initial == null ? initial : boundary
    },
    mode(row, side) {
      if (row[side + 'Infinite']) return 'infinite'
      return row[side + 'Operand'] || row[side + 'Mode'] === 'content' ? 'content' : 'number'
    },
    setOperator(row, operator) {
      const current = row.operator || 'range'
      if (current === operator) return
      const drafts = this.draftsFor(row).operators
      drafts[current] = snapshot(row, conditionKeys)
      const next = drafts[operator] || (operator === 'range'
        ? { operator, min: 0, max: 50 }
        : { operator, nullOperand: row.nullOperand ?? null })
      this.$emit('change', row, snapshot(next, conditionKeys))
    },
    setMode(row, side, mode) {
      const current = this.mode(row, side)
      if (current === mode) return
      const drafts = this.draftsFor(row)[side]
      const edges = [...(row.rangeBoundary || '[)')]
      const index = side === 'min' ? 0 : 1
      drafts[current] = { fields: snapshot(row, boundKeys(side)), edge: edges[index] }
      const saved = drafts[mode]
      const fields = saved?.fields || {
        [side + 'Infinite']: mode === 'infinite', [side + 'Mode']: mode, [side + 'Operand']: null, [side]: null,
      }
      // 只恢复正在切换的一侧，保留另一侧在此期间的开闭调整。
      edges[index] = mode === 'infinite' ? '()'[index] : saved?.edge ?? edges[index]
      this.$emit('change', row, { ...fields, rangeBoundary: this.storedBoundary(row, edges.join('')) })
    },
    setOperand(row, key, operand) {
      if (operand && inferOperandType(operand) !== 'NUMBER') {
        this.$message.warning('等级条件只能选择数值类型的内容')
        return
      }
      const patch = { [key]: operand || null }
      // 从上一档继承的端点可能只带 operand。清空字段后仍保持在内容模式。
      if (!operand && key === 'minOperand') patch.minMode = 'content'
      if (!operand && key === 'maxOperand') patch.maxMode = 'content'
      this.$emit('change', row, patch)
    },
    closed(row, side) {
      if (row[side + 'Infinite']) return false
      const boundary = row.rangeBoundary || '[)'
      return side === 'min' ? boundary[0] === '[' : boundary[1] === ']'
    },
    toggle(row, side) {
      const [left, right] = row.rangeBoundary || '[)'
      const rangeBoundary = side === 'min' ? (left === '[' ? '(' : '[') + right : left + (right === ']' ? ')' : ']')
      this.$emit('change', row, { rangeBoundary: this.storedBoundary(row, rangeBoundary) })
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
