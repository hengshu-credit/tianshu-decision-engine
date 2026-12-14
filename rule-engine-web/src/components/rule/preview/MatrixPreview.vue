<template>
  <div class="mv-table mv-cross-trace">
    <div class="trace-cross-matrix-wrap" tabindex="0" :aria-label="advanced ? '复杂交叉表' : '交叉表'">
      <table class="trace-cross-matrix result-matrix">
        <thead>
          <template v-for="(headers, level) in columnLevels" :key="level">
            <tr>
              <th v-if="level === 0" class="result-field" :rowspan="columnLevels.length * 2" :colspan="rowFields.length * 2">
                {{ fieldLabel(definitionModel.resultVar) }}
              </th>
              <th scope="colgroup" class="column-field" :colspan="columnCount">
                {{ fieldLabel(columnFields[level]) }}<strong v-if="running"> = {{ inputValue(columnFields[level]) }}</strong>
              </th>
            </tr>
            <tr>
              <th v-for="header in headers" :key="header.colStart" class="trace-col-header"
                :scope="header.colspan > 1 ? 'colgroup' : 'col'" :colspan="header.colspan"
                :class="{ 'trace-cross-axis--hit': hit && hit.c >= header.colStart && hit.c < header.colEnd }">
                {{ header.label }}
              </th>
            </tr>
          </template>
        </thead>
        <tbody>
          <tr v-for="(row, ri) in rowLevels" :key="ri">
            <template v-for="cell in row" :key="cell.level">
              <th v-if="ri === 0" class="row-field" scope="rowgroup" :rowspan="rowLevels.length">
                <span>{{ fieldLabel(rowFields[cell.level]) }}</span>
                <strong v-if="running">= {{ inputValue(rowFields[cell.level]) }}</strong>
              </th>
              <th class="trace-row-header" :scope="cell.rowspan > 1 ? 'rowgroup' : 'row'" :rowspan="cell.rowspan"
                :class="{ 'trace-cross-axis--hit': hit && hit.r >= ri && hit.r < ri + cell.rowspan }">{{ cell.label }}</th>
            </template>
            <td v-for="ci in columnCount" :key="'col-' + ci" :data-change="cellChanges.get(ri + '/' + (ci - 1))" class="trace-data-cell"
              :class="{ 'trace-cross-cell--hit': hit && hit.r === ri && hit.c === ci - 1 }">
              <span class="trace-cell-inner">{{ cellValue(ri, ci - 1) }}</span>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-if="hit" class="trace-cross-legend">
        <span class="trace-cross-legend-dot"></span>绿色高亮为本次执行命中的单元格
      </div>
    </div>
  </div>
</template>

<script>
import { cartesianProduct, segmentSummary } from '@/utils/advancedCrossTable'
import { operandDisplay } from '@/utils/operand'
import { displayValue } from './runtimeWrite'

// 只调整轴标题的位置，组合、分段合并、非空格编译顺序及单元格显示沿用 TraceTree。
export default {
  props: {
    modelType: String, definitionModel: Object, running: Boolean,
    hit: Object, readInput: Function, lanes: { type: Array, default: () => [] }, side: String,
  },
  computed: {
    combinations() { return cartesianProduct(this.definitionModel.rowDimensions || []) },
    cellChanges() {
      const map = new Map()
      if (!this.lanes.length) return map
      const changes = new Map(this.lanes.map(lane => [lane[this.side + 'Index'], lane.status]))
      let index = 0
      this.cells.forEach((row, i) => row.forEach((_, j) => {
        const status = changes.get(index++)
        if (status && status !== 'unchanged') map.set(i + '/' + j, status)
      }))
      return map
    },
    cells() { return this.definitionModel.cells || this.definitionModel.cellData || [] },
    advanced() { return this.modelType === 'CROSS_ADV' },
    rowFields() { return this.advanced ? this.definitionModel.rowDimensions || [] : [this.definitionModel.rowVar] },
    columnFields() { return this.advanced ? this.definitionModel.colDimensions || [] : [this.definitionModel.colVar] },
    columnCount() {
      return this.advanced ? this.columnFields.reduce((n, dim) => n * (dim.segments?.length || 0), 1)
        : this.cells.reduce((n, row) => Math.max(n, row.length), this.definitionModel.colHeaders?.length || 0)
    },
    columnLevels() {
      if (!this.advanced) return [Array.from({ length: this.columnCount }, (_, i) =>
        ({ label: this.axisLabel('col', i), colStart: i, colEnd: i + 1, colspan: 1 }))]
      let span = this.columnCount
      return this.columnFields.map(dim => {
        const segments = dim.segments || []
        if (!span || !segments.length) return []
        span /= segments.length
        return Array.from({ length: this.columnCount / span }, (_, i) => ({
          label: this.segmentText(dim, segments[i % segments.length]), colspan: span, colStart: i * span, colEnd: (i + 1) * span,
        }))
      })
    },
    rowLevels() {
      if (!this.advanced) return Array.from({ length: Math.max(this.definitionModel.rowHeaders?.length || 0, this.cells.length) },
        (_, i) => [{ label: this.axisLabel('row', i), level: 0, rowspan: 1 }])
      return this.combinations.map((combo, ri) => {
        let span = this.combinations.length
        return this.rowFields.flatMap((dim, level) => {
          span /= dim.segments.length
          return ri % span ? [] : [{ label: this.segmentText(dim, combo[level]), rowspan: span, level }]
        })
      })
    },
  },
  methods: {
    axisLabel(axis, index) {
      const op = this.definitionModel[axis + 'HeaderOperands']?.[index]
      return op ? operandDisplay(op) : this.definitionModel[axis + 'Headers']?.[index] ?? (index + 1)
    },
    segmentText(dim, segment) {
      return segment?.label || (segment ? segmentSummary(dim, segment) : '—')
    },
    cellValue(row, col) {
      let cell = this.definitionModel.cellOperands?.[row]?.[col] ?? this.cells[row]?.[col]
      if (this.advanced && Array.isArray(cell)) cell = cell[0]
      return cell && typeof cell === 'object' ? operandDisplay(cell) : (cell === undefined ? '—' : displayValue(cell))
    },
    fieldLabel(field) { return field?.varLabel || field?.operand?.label || field?.varCode || field?.operand?.code || '' },
    inputValue(field) { return displayValue(this.readInput?.(field?.varCode ?? field?.operand?.code)) },
  },
}
</script>

<style scoped>
.trace-data-cell[data-change] { box-shadow: inset 0 0 0 2px var(--preview-accent); background: var(--preview-fill); }
.mv-cross-trace { min-width: 0; padding: 12px 0; }
.trace-cross-matrix-wrap {
  max-width: 100%; overflow-x: auto; padding: 12px; background: var(--tianshu-bg-muted);
  border: 1px solid var(--tianshu-border-subtle); border-radius: 6px;
}
.trace-cross-matrix { border-collapse: collapse; width: 100%; color: var(--tianshu-text-primary); background: var(--tianshu-bg-surface); }
.trace-cross-matrix :is(th,td) { border: 1px solid var(--tianshu-border-subtle); padding: 8px 10px; vertical-align: middle; text-align: center; font-size: 13px; }
.result-field { color: var(--tianshu-text-secondary); font-weight: 500; background: var(--tianshu-bg-soft); }
.column-field, .row-field { background: var(--tianshu-bg-soft); font-weight: 600; }
.trace-cross-matrix .row-field { width: 1%; padding: 10px 8px; min-width: 38px; }
.row-field span { display: block; writing-mode: vertical-rl; margin: auto; white-space: nowrap; letter-spacing: 2px; }
.row-field strong { display: block; margin-top: 6px; white-space: nowrap; }
.row-field strong, .column-field strong { color: var(--tianshu-primary-text); font-weight: 600; }
.trace-col-header { background: var(--tianshu-info-bg); font-weight: 600; white-space: nowrap; }
.trace-row-header { background: var(--tianshu-success-bg); font-weight: 500; min-width: 76px; white-space: nowrap; }
.trace-cell-inner { display: inline-block; min-width: 48px; font-weight: 500; }
.trace-cross-cell--hit { background: var(--tianshu-success-bg); box-shadow: inset 0 0 0 2px var(--tianshu-success-text); }
.trace-cross-axis--hit { background: var(--tianshu-success-border); box-shadow: inset 0 0 0 1px var(--tianshu-success-text); }
.trace-cross-legend { display: flex; align-items: center; gap: 8px; margin-top: 10px; font-size: 12px; color: var(--tianshu-text-secondary); }
.trace-cross-legend-dot { width: 12px; height: 12px; border-radius: 3px; background: var(--tianshu-success-bg); border: 2px solid var(--tianshu-success-text); }
</style>
