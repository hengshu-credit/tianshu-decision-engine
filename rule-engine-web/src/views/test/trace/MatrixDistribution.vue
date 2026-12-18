<template>
  <div class="report-title">
    <strong>{{ title }}</strong>
    <div v-if="grid.compact" class="matrix-mode" role="group" aria-label="单元格指标">
      <button type="button" :aria-pressed="!percent" @click="percent = false">次数</button>
      <button type="button" :aria-pressed="percent" @click="percent = true">占比</button>
    </div>
  </div>
  <div class="outcomes">
    <span>成功查表 <b>{{ fmt(node.success) }}</b></span>
    <span>已落格 <b>{{ fmt(node.located) }}</b></span>
    <span>落格率 <b>{{ rate(node.located,node.success) }}</b></span>
    <span>未落格 <b>{{ fmt(node.unmatched) }}</b></span>
    <span v-if="unknown">证据不足 <b>{{ fmt(unknown) }}</b></span>
  </div>
  <div v-if="grid.compact" class="table-scroll">
    <table class="trace-table matrix">
      <thead>
        <tr>
          <th :colspan="grid.rowFields.length">行条件</th>
          <th scope="colgroup" :colspan="grid.columns.length">{{ grid.colFields.join(' / ') }}</th>
          <th :rowspan="grid.colFields.length + 1">行合计</th>
        </tr>
        <tr v-for="(field,level) in grid.colFields" :key="level">
          <template v-if="level === 0">
            <th v-for="(rowField,i) in grid.rowFields" :key="i" :rowspan="grid.colFields.length">{{ rowField }}</th>
          </template>
          <template v-for="column in grid.columns" :key="column.key">
            <th v-if="column.spans[level]" class="axis-col" :colspan="column.spans[level]" :title="field">{{ column.labels[level] }}</th>
          </template>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in grid.rows" :key="row.key">
          <template v-for="(name,i) in row.labels" :key="i">
            <th v-if="row.spans[i]" class="axis-row" :rowspan="row.spans[i]">{{ name }}</th>
          </template>
          <td v-for="column in grid.columns" :key="column.key">
            <button v-if="row.cells.has(column.key)" type="button"
              :title="description(row.cells.get(column.key))" :style="heat(row.cells.get(column.key))"
              @click="emit('choose',row.cells.get(column.key))">
              <b>{{ show(count(row.cells.get(column.key))) }}</b>
              <small v-if="row.cells.get(column.key).configured != null">配置 {{ row.cells.get(column.key).configured }}</small>
            </button>
            <span v-else>—</span>
          </td>
          <th>{{ show(row.total) }}</th>
        </tr>
        <tr><th :colspan="grid.rowFields.length">列合计</th><th v-for="col in grid.columns" :key="col.key">{{ show(col.total) }}</th><th>{{ show(grid.total) }}</th></tr>
      </tbody>
    </table>
  </div>
  <p v-if="!grid.rows.length" class="trace-note">未记录可定位的行列坐标，不按结果值推算落格。</p>
  <p v-else-if="!grid.compact" class="trace-note">行列组合较多，按单元格列出判定统计。</p>
  <p v-else class="trace-note">{{ verified ? '占比以成功查表次数为分母，未落格和失败分开统计。' : '历史追踪仅能确认命中格，占比以已定位的命中次数为分母。' }}点击格子可查看条件。横线表示缺少记录。</p>
</template>
<script setup>
import { computed, ref } from 'vue'
import { description, fmt, rate } from './format'
import { cellCount as count } from './matrix'
const props = defineProps({ node: { type: Object, required: true }, grid: { type: Object, required: true }, title: String })
const emit = defineEmits(['choose'])
const percent = ref(false)
const verified = computed(() => props.node.located != null)
const unknown = computed(() => verified.value ? props.node.success - props.node.located - props.node.unmatched : props.node.success)
const show = n => percent.value ? rate(n,verified.value ? props.node.success : props.grid.total) : fmt(n) + ' 次'
const heat = cell => ({ '--heat': 4 + 30 * count(cell) / props.grid.peak + '%' })
</script>
