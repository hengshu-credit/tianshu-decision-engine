<template>
  <section v-if="record" class="run-summary">
    <div class="summary-head">
      <strong>执行结果</strong>
      <el-tag :type="runStatusType(record.status)" size="small">{{ runStatusLabel(record.status) }}</el-tag>
      <span>共 {{ record.rowCount }} 笔</span>
      <span v-if="record.summary">成功 {{ record.summary.success }} · 失败 {{ record.summary.failed }}</span>
      <span v-if="record.summary?.remaining > 0">未完成 {{ record.summary.remaining }}</span>
      <el-button v-if="record.batch && ['COMPLETED','FAILED','CANCELLED','INTERRUPTED'].includes(record.status)"
        size="small" type="primary" plain @click="downloadRunResult(record)">下载结果</el-button>
    </div>
    <el-alert v-if="record.error" type="error" :title="record.error" :closable="false" />
    <el-tabs v-if="record.batch" v-model="section" aria-label="批量测试结果">
      <el-tab-pane label="汇总统计" name="summary" />
      <el-tab-pane label="结果明细" name="details" />
    </el-tabs>
    <template v-if="record.batch && section === 'summary'">
      <batch-trace-summary v-if="record.traceSummary" :summary="record.traceSummary" />
      <p v-else class="no-trace">{{ record.status === 'RUNNING' ? '正在执行，结束后可查看本批追踪统计。' : '本批未记录可分析的追踪，仍可查看结果明细。' }}</p>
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
import { ref } from 'vue'
import BatchTraceSummary from './BatchTraceSummary.vue'
import { runStatusLabel, runStatusType, showCell, downloadRunResult } from './testRunTools'
const section = ref('summary')
defineProps({ record: { type: Object, required: true } })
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
.no-trace { color: var(--tianshu-text-secondary); margin-top: 0; }
.summary-head { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; font-size: 13px; margin-bottom: 12px; }
.summary-head .el-button { margin-inline-start: auto; }
</style>
