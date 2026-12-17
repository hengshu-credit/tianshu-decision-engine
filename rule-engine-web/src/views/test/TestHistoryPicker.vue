<template>
  <el-dialog :model-value="true" title="选择历史" width="min(1024px, 96vw)" append-to-body @close="$emit('close')">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form inline size="small" @submit.prevent="load">
        <el-form-item label="进件时间">
          <el-date-picker v-model="range" type="datetimerange" start-placeholder="开始时间（含）" end-placeholder="结束时间（不含）"
            value-format="YYYY-MM-DD HH:mm:ss" />
        </el-form-item>
        <el-form-item label="最近">
          <el-input-number v-model="limit" :min="1" :max="500" :precision="0" /> 笔
        </el-form-item>
        <el-form-item><el-button type="primary" :loading="loading" @click="load">查询</el-button></el-form-item>
      </el-form>
      <div class="uiue-btn-bar"><div class="btn-right">
        <el-button v-if="target.batch" size="small" :disabled="!selection.length" @click="download">下载已选样本</el-button>
      </div></div>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table :data="rows" size="small" border max-height="400" row-key="trace_id" show-overflow-tooltip
      :empty-text="loading ? '正在查询历史…' : '未找到可用的历史订单'" @selection-change="selection = $event">
      <el-table-column v-if="target.batch" type="selection" width="48" />
      <el-table-column v-for="field in fields" :key="field.scriptName" :label="field.label || field.scriptName" min-width="168">
        <template #default="{ row }">{{ showCell(readParamPath(row, field.scriptName)) }}</template>
      </el-table-column>
      <el-table-column v-if="!target.batch" fixed="right" label="操作" width="90">
        <template #default="{ row }"><el-button link type="primary" @click="$emit('apply', [row])">回填</el-button></template>
      </el-table-column>
    </el-table>
    <template #footer>
      <el-button @click="$emit('close')">取消</el-button>
      <el-button v-if="target.batch" type="primary" :disabled="!selection.length" @click="$emit('apply', selection)">回填已选 {{ selection.length }} 笔</el-button>
    </template>
  </el-dialog>
</template>
<script>
import { testRunHistory, testRunTemplate } from '@/api/testRuns'
import { readParamPath } from '@/utils/testSchema'
import { showCell, saveWorkbook } from './testRunTools'

export default {
  props: { target: { type: Object, required: true }, fields: { type: Array, required: true } },
  emits: ['close', 'apply'],
  data: () => ({ limit: 20, range: null, loading: false, error: '', rows: [], selection: [], sequence: 0 }),
  mounted() { this.load() },
  beforeUnmount() { this.sequence++ },
  methods: {
    readParamPath, showCell,
    async load() {
      const sequence = ++this.sequence
      this.loading = true
      this.rows = []
      this.selection = []
      this.error = ''
      try {
        const { data } = await testRunHistory({ request: this.target, limit: this.limit, startTime: this.range?.[0], endTime: this.range?.[1] })
        if (sequence === this.sequence) this.rows = data.rows
      } catch (error) {
        if (sequence === this.sequence) this.error = error.message || '查询历史失败'
      } finally { if (sequence === this.sequence) this.loading = false }
    },
    async download() {
      const sequence = this.sequence
      const response = await testRunTemplate({ ...this.target, rows: this.selection })
      if (sequence === this.sequence) saveWorkbook(response.data, '离线测试-历史样本')
    },
  },
}
</script>
<style scoped>
.el-form { min-width: 0; }
.el-form-item { max-width: 100%; }
.el-form-item :deep(.el-form-item__content) { min-width: 0; }
.el-form-item :deep(.el-date-editor) { max-width: 100%; }
</style>
