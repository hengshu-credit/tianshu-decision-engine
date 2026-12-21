<template>
  <section v-if="record" class="run-summary">
    <div class="summary-head">
      <strong>{{ record.batch ? (production ? '生产调用结果' : '批量回溯结果') : '执行结果' }}</strong>
      <el-tag :type="hasUnresolved ? 'warning' : runStatusType(record.status)" size="small">{{ hasUnresolved ? '已结束，待核实' : runStatusLabel(record.status) }}</el-tag>
      <span>共 {{ record.rowCount }} 笔</span>
      <span v-if="!record.batch && record.summary">成功 {{ record.summary.success }} · 失败 {{ record.summary.failed }}</span>
      <template v-if="record.batch">
        <span>已完成 {{ totals.completed }} / {{ totals.total }} 笔</span>
        <span class="buckets">
          <template v-for="(item,i) in buckets" :key="item.key">
            <span v-if="i" aria-hidden="true">{{ ' · ' }}</span>
            <button class="bucket" type="button" :class="item.key" @click="openDetails(item.key)">{{ item.label }} {{ totals[item.key] }}</button>
          </template>
        </span>
      </template>
      <el-button v-if="record.batch && ['COMPLETED','FAILED','CANCELLED','INTERRUPTED'].includes(record.status)"
        size="small" type="primary" plain @click="downloadRunResult(record)">下载结果</el-button>
    </div>
    <div v-if="record.batch && totals.total" class="run-progress" role="progressbar" aria-label="执行进度"
      :aria-valuenow="totals.completed" :aria-valuemax="totals.total">
      <span :style="{width: 100 * totals.success / totals.total + '%'}" />
      <span :style="{width: 100 * totals.failed / totals.total + '%'}" />
    </div>
    <el-alert v-if="record.error" type="error" :title="record.error" :closable="false" />
    <template v-if="record.batch">
      <el-tabs v-model="section" aria-label="批量测试结果">
        <el-tab-pane label="汇总统计" name="summary" />
        <el-tab-pane label="时段趋势" name="periods" />
        <el-tab-pane label="结果明细" name="details" />
      </el-tabs>
      <div v-if="section === 'summary'">
        <p v-if="totals.remaining || mismatch" class="run-note">
          {{ mismatch ? '历史追踪与当前已完成笔数不一致，已隐藏无法核对的追踪统计。' : '仅汇总已有最终结果的订单，未完成的订单可在结果明细中查看。' }}
        </p>
        <batch-trace-summary v-if="trace && !mismatch && totals.completed > 0" :summary="trace" :mode="mode">
          <template #scope>
            <strong>{{ record.targetName || '批量执行追踪树' }}</strong>
            <span>{{ production ? '生产调用' : '离线回溯' }} · {{ record.targetType === 'EXPERIMENT' ? '分流实验' : '规则' }}</span>
            <span v-if="identity?.versionNo != null">v{{ identity.versionNo }}</span>
            <span v-if="identity?.revisionNo != null">修订 {{ identity.revisionNo }}</span>
          </template>
        </batch-trace-summary>
        <template v-else>
          <div v-if="totals.completed" class="batch-trace result-overview">
            <div class="trace-overview">
              <div><span>已完成</span><strong>{{ totals.completed }} 笔</strong></div>
              <div><span>执行成功率</span><strong>{{ rate(totals.success,totals.completed) }}</strong></div>
              <div><span>耗时样本</span><strong>{{ timings.count }} 笔</strong></div>
              <div><span>平均耗时</span><strong>{{ ms(timings.avgMs) }}</strong></div>
              <div><span>P95 耗时</span><strong>{{ ms(timings.p95Ms) }}</strong></div>
            </div>
          </div>
          <div class="no-trace">
            <span>{{ fallback }}</span>
            <button type="button" @click="openDetails('all')">查看结果明细</button>
          </div>
        </template>
      </div>
      <template v-if="section === 'periods'">
        <p class="run-note">{{ production ? '按服务端首次执行时间分组，未派发的订单没有执行时间。' : '按输入中的进件时间 create_time 分组，保留原业务时间。' }}点击时段查看对应订单。耗时只统计有记录的已完成订单。</p>
        <div class="batch-trace">
          <div class="table-scroll">
            <table class="trace-table">
              <thead><tr><th>{{ production ? '首次执行时间' : '进件时间' }}</th><th>总笔数</th><th>成功</th><th>失败</th><th>未完成</th><th>成功率</th><th>平均耗时</th><th>P95</th></tr></thead>
              <tbody><tr v-for="item in periods" :key="item.period">
                <td><button type="button" @click="openDetails('all',item.period)">{{ item.period }}</button></td>
                <td>{{ item.total }}</td><td>{{ item.success }}</td><td>{{ item.failed }}</td><td>{{ item.remaining }}</td>
                <td><trace-rate :value="item.success" :total="item.completed" /></td>
                <td>{{ ms(item.avgMs) }}</td><td>{{ ms(item.p95Ms) }}</td>
              </tr></tbody>
            </table>
          </div>
        </div>
      </template>
      <batch-run-details v-if="section === 'details'" v-model:bucket="bucket" v-model:period="period" :periods="periods"
        :record="record" :rows="rows" :production="production" :editor="editor" :key="detailKey">
        <template #actions><slot name="actions" /></template>
      </batch-run-details>
    </template>
    <el-table v-else-if="record.results?.length" :data="record.results" size="small" border max-height="320" show-overflow-tooltip>
      <el-table-column type="index" label="序号" width="64" />
      <el-table-column prop="traceId" label="追踪号" min-width="165" />
      <el-table-column label="状态" width="116">
        <template #default="{ row }">{{ resultStatus(row) }}</template>
      </el-table-column>
      <el-table-column label="输出" min-width="180">
        <template #default="{ row }">{{ showCell(row.result) }}</template>
      </el-table-column>
      <el-table-column prop="errorMessage" label="错误信息" min-width="150" />
      <el-table-column prop="executeTimeMs" label="耗时 (ms)" width="100" />
    </el-table>
  </section>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import BatchTraceSummary from './BatchTraceSummary.vue'
import BatchRunDetails from './BatchRunDetails.vue'
import TraceRate from './trace/TraceRate.vue'
import { ms, rate } from './trace/format'
import { batchMode, batchRows, batchCounts, batchPeriods, batchTiming } from './batchResults'
import { pendingReceipt, runStatusLabel, runStatusType, showCell, downloadRunResult } from './testRunTools'

const props = defineProps({ record: { type: Object, required: true }, editor: Object })
const section = ref('summary'), bucket = ref('all'), period = ref(''), detailKey = ref(0)
const buckets = [{ key: 'success', label: '成功' }, { key: 'failed', label: '失败' }, { key: 'remaining', label: '未完成' }]
const mode = computed(() => batchMode(props.record))
const production = computed(() => mode.value === 'PRODUCTION')
const identity = computed(() => props.record.schema?.executionIdentity)
const rows = computed(() => batchRows(props.record))
const totals = computed(() => batchCounts(rows.value))
const hasUnresolved = computed(() => pendingReceipt(props.record)
  || props.record.batch && props.record.status === 'COMPLETED' && totals.value.remaining > 0)
const timings = computed(() => batchTiming(rows.value))
const periods = computed(() => batchPeriods(rows.value))
const trace = computed(() => props.record.traceSummary)
const mismatch = computed(() => {
  const root = trace.value?.root
  if (!root) return false
  return ['success','failed'].some(key => root[key] != null && root[key] !== totals.value[key])
    || root.executions != null && root.executions !== totals.value.completed
})
const fallback = computed(() => {
  if (props.record.status === 'RUNNING') return '正在执行，结束后可查看本批追踪统计。'
  if (!totals.value.completed) return '本批暂无已完成的订单。'
  if (mismatch.value) return '请以已保存的逐笔结果为准。'
  return '本批未记录可分析的追踪，仍可查看结果明细。'
})
watch(() => props.record.id, () => {
  if (!props.editor || section.value !== 'details') section.value = 'summary'
  bucket.value = 'all'
  period.value = ''
})
function openDetails(filter, time = '') {
  bucket.value = filter
  period.value = time
  detailKey.value++
  section.value = 'details'
}
function resultStatus(row) {
  const status = row.executionStatus
  if (['QUEUED', 'RUNNING', 'IN_PROGRESS', 'INTERRUPTED', 'WAITING_EXTERNAL', 'FAILED_RETRYABLE', 'UNKNOWN', 'CANCELLED'].includes(status)) {
    return runStatusLabel(status)
  }
  return row.success ? '成功' : '失败'
}
</script>

<style scoped>
.run-summary { min-width: 0; margin: 16px 0; container-type: inline-size; }
.result-overview { margin-bottom: 14px; }
.no-trace { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; padding: 18px; background: var(--tianshu-bg-soft); }
.run-note, .no-trace { margin: 0 0 14px; font-size: 13px; color: var(--tianshu-text-secondary); }
.summary-head { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; font-size: 13px; margin-bottom: 12px; }
.summary-head .el-button { margin-inline-start: auto; }
.buckets { display: inline-flex; align-items: center; gap: 7px; flex-wrap: wrap; }
.bucket, .no-trace button { border: 0; font: inherit; color: var(--tianshu-primary-text); cursor: pointer; background: transparent; padding: 2px 0; }
.bucket.success { color: var(--tianshu-success-text); }
.bucket.failed { color: var(--tianshu-danger-text); }
.bucket:hover, .no-trace button:hover { text-decoration: underline; }
.run-progress { display: flex; background: var(--tianshu-bg-muted); height: 5px; border-radius: 3px; overflow: hidden; margin-bottom: 12px; }
.run-progress span:first-child { background: var(--tianshu-status-success-solid); }
.run-progress span:last-child { background: var(--tianshu-danger-text); }
</style>
