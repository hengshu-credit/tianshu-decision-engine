<template>
  <p v-if="activity.partial" class="trace-note">节点较多，时段和明细只展示部分记录。节点汇总仍统计完整查询范围。</p>
  <template v-if="section === '时段趋势'">
    <div class="report-title"><strong>调用分布</strong><small>按根执行时间统计，仅展示到达此节点的时段</small></div>
    <div class="table-scroll">
      <table class="trace-table">
        <thead><tr><th>时段</th><th>调用次数</th><th>涉及笔数</th><th>失败笔数</th><template v-if="node.evaluated"><th>判定</th><th>命中</th><th>命中率</th></template></tr></thead>
        <tbody>
          <tr v-for="[period, row] in series" :key="period">
            <td>{{ period }}</td>
            <td><span class="trend-bars"><span><i :style="{width: (row.calls / max * 100) + '%'}" /></span>{{ fmt(row.calls) }}</span></td>
            <td>{{ fmt(row.roots) }}</td><td :class="{ failed: row.failedRoots }">{{ fmt(row.failedRoots) }}</td>
            <template v-if="node.evaluated"><td>{{ fmt(row.evaluated) }}</td><td>{{ fmt(row.hit) }}</td><td><trace-rate :value="row.hit" :total="row.evaluated" /></td></template>
          </tr>
        </tbody>
      </table>
    </div>
  </template>
  <template v-else>
    <div class="report-title"><strong>到达此节点的根执行</strong><small>最近 {{ activity.recent.length }} 笔 · 共 {{ fmt(node.rootCount) }} 笔</small></div>
    <div class="table-scroll">
      <table class="trace-table">
        <thead><tr><th>执行时间</th><th>根执行状态</th><th>根耗时</th><th>节点调用</th><template v-if="node.evaluated"><th>判定</th><th>命中</th></template><th>操作</th></tr></thead>
        <tbody><tr v-for="row in activity.recent" :key="row.id">
          <td>{{ row.createTime }}</td><td :class="row.success ? 'success' : 'failed'">{{ row.success ? '成功' : '失败' }}</td>
          <td>{{ ms(row.durationMs) }}</td><td>{{ fmt(row.calls) }}</td>
          <template v-if="node.evaluated"><td>{{ fmt(row.evaluated) }}</td><td>{{ fmt(row.hit) }}</td></template>
          <td><button type="button" @click="emit('detail', { id: row.id, createTime: row.createTime, traceAvailable: true })">查看日志</button></td>
        </tr></tbody>
      </table>
    </div>
  </template>
</template>
<script setup>
import { computed } from 'vue'
import TraceRate from './TraceRate.vue'
import { fmt, ms } from './format'
const props = defineProps({ activity: { type: Object, required: true }, node: { type: Object, required: true }, section: String })
const emit = defineEmits(['detail'])
const series = computed(() => Object.entries(props.activity.trend).sort(([a],[b]) => a.localeCompare(b)))
const max = computed(() => Math.max(1, ...series.value.map(([, row]) => row.calls)))
</script>
