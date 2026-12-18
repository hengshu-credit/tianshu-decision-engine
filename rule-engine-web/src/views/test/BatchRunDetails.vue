<template>
  <section class="batch-detail" aria-label="本批结果明细">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form inline size="small" @submit.prevent>
        <el-form-item label="追踪号">
          <el-input v-model="keyword" placeholder="输入本批追踪号" clearable aria-label="本批追踪号" />
        </el-form-item>
        <el-form-item label="执行状态">
          <el-select v-model="bucket" aria-label="明细状态" style="width: 116px">
            <el-option v-for="option in options" :key="option.value" :value="option.value" :label="option.label" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="period"><el-tag closable @close="period = ''">{{ period }}</el-tag></el-form-item>
        <el-form-item><el-button @click="reset">重置</el-button></el-form-item>
      </el-form>
      <span class="found">共 {{ filtered.length }} 笔</span>
    </div>
    <el-table :data="pageRows" row-key="rowNo" border size="small" max-height="480" show-overflow-tooltip empty-text="没有匹配的结果">
      <el-table-column prop="rowNo" label="序号" width="62" />
      <el-table-column prop="traceId" label="追踪号" min-width="175">
        <template #default="{row}">{{ row.traceId || '—' }}</template>
      </el-table-column>
      <el-table-column :label="production ? '首次执行时间' : '进件时间'" min-width="165">
        <template #default="{row}">{{ row.time || '—' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="126">
        <template #default="{row}"><el-tag size="small" :type="runStatusType(row.status)">{{ statusLabel(row.status) }}</el-tag></template>
      </el-table-column>
      <el-table-column v-if="production" label="尝试次数" width="86">
        <template #default="{row}">{{ row.attempt ?? '—' }}</template>
      </el-table-column>
      <el-table-column label="输出" min-width="158">
        <template #default="{row}">{{ row.done ? showCell(row.result?.result) : '—' }}</template>
      </el-table-column>
      <el-table-column label="耗时 (ms)" width="96" align="right">
        <template #default="{row}">{{ row.duration ?? '—' }}</template>
      </el-table-column>
      <el-table-column label="结果说明" min-width="148">
        <template #default="{row}">{{ row.reason || '—' }}</template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" width="86" fixed="right" align="center">
        <template #default="{row}"><el-button link type="primary" size="small" @click="selected = row.rowNo">详情</el-button></template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="filtered.length > size" v-model:current-page="page" size="small" :pager-count="5"
      :page-size="size" :total="filtered.length" layout="prev, pager, next" />
    <resource-workspace-drawer v-if="active" :model-value="true" :title="'第 ' + active.rowNo + ' 笔 · 结果详情'"
      size="min(900px, 96vw)" destroy-on-close @update:model-value="selected = null">
      <div class="batch-row-detail">
        <div class="row-key">
          <el-tag size="small" :type="runStatusType(active.status)">{{ statusLabel(active.status) }}</el-tag>
          <strong>{{ record.targetName || '批量测试' }}</strong><span>{{ production ? '生产调用' : '离线回溯' }}</span>
          <span>追踪号 {{ active.traceId || '—' }}</span>
          <span>{{ production ? '首次执行时间' : '进件时间' }} {{ active.time || '—' }}</span>
          <span v-if="production">尝试 {{ active.attempt ?? '—' }} 次</span>
          <span v-if="active.duration != null">耗时 {{ active.duration }} ms</span>
          <span v-if="identity?.versionNo != null">版本 v{{ identity.versionNo }}</span>
          <span v-if="identity?.revisionNo != null">修订 {{ identity.revisionNo }}</span>
        </div>
        <el-alert v-if="active.reason" :type="active.bucket === 'failed' ? 'error' : 'info'" :closable="false" :title="active.reason" />
        <div class="row-values">
          <div v-for="area in areas" :key="area.title">
            <h4>{{ area.title }}</h4>
            <template v-if="area.fields?.length && area.value != null && typeof area.value === 'object'">
              <dl>
                <div v-for="(field,i) in area.fields" :key="i">
                  <dt>{{ field.label || field.scriptName }}<code v-if="field.label && field.label !== field.scriptName">{{ field.scriptName }}</code></dt>
                  <dd>{{ showCell(readParamPath(area.value, field.scriptName)) }}</dd>
                </div>
              </dl>
              <details><summary>查看原始 JSON</summary><pre>{{ pretty(area.value) }}</pre></details>
            </template>
            <pre v-else>{{ area.waiting ? '暂无最终输出' : pretty(area.value) }}</pre>
          </div>
        </div>
        <details v-if="active.result?.executionIssues?.length" open>
          <summary>执行提示</summary><pre>{{ pretty(active.result.executionIssues) }}</pre>
        </details>
        <details v-if="identity"><summary>目标与版本</summary><pre>{{ pretty(identity) }}</pre></details>
        <p>{{ production ? '追踪号由服务端分配，恢复执行沿用原追踪号。' : '按本批保存的输入和结果展示。离线回溯不保存单笔执行过程日志。' }}</p>
      </div>
    </resource-workspace-drawer>
  </section>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import { stringifyExactJson } from '@/utils/exactJson'
import { readParamPath } from '@/utils/testSchema'
import ResourceWorkspaceDrawer from '@/components/common/ResourceWorkspaceDrawer.vue'
import { showCell, runStatusType } from './testRunTools'
import { statusLabel } from './batchResults'

const props = defineProps({ record: { type: Object, required: true }, rows: { type: Array, required: true }, production: Boolean,
  periods: { type: Array, required: true } })
const bucket = defineModel('bucket', { type: String, default: 'all' })
const period = defineModel('period', { type: String, default: '' })
const page = ref(1), keyword = ref(''), selected = ref(null)
const size = 20
const options = [{ value: 'all', label: '全部状态' }, { value: 'success', label: '成功' },
  { value: 'failed', label: '失败' }, { value: 'remaining', label: '未完成' }]
const filtered = computed(() => {
  const term = keyword.value.trim().toLowerCase()
  const range = props.periods.find(item => item.period === period.value)
  return props.rows.filter(row => (bucket.value === 'all' || bucket.value === row.bucket)
    && (!period.value || range?.rowNumbers.has(row.rowNo)) && (!term || String(row.traceId ?? '').toLowerCase().includes(term)))
})
const pageRows = computed(() => filtered.value.slice((page.value-1)*size,page.value*size))
const active = computed(() => props.rows.find(row => row.rowNo === selected.value))
const identity = computed(() => active.value?.result?.executionIdentity || props.record.schema?.executionIdentity)
const areas = computed(() => [
  { title: props.production ? '审批输入' : '回溯输入', fields: props.record.schema?.inputs, value: active.value?.input },
  { title: '执行输出', fields: props.record.schema?.outputs, value: active.value?.done ? active.value.result?.result : undefined, waiting: !active.value?.done },
])
const pretty = value => value === undefined ? '未记录' : stringifyExactJson(value,2)
watch([keyword,bucket,period], () => { page.value = 1 })
watch(() => filtered.value.length, length => { page.value = Math.min(page.value,Math.max(1,Math.ceil(length/size))) })
function reset() { keyword.value = ''; bucket.value = 'all'; period.value = '' }
</script>
<style scoped>
.batch-detail, .batch-row-detail, .row-values > div { min-width: 0; }
.batch-detail .el-form-item { max-width: 100%; min-width: 0; }
.batch-detail .el-input { width: min(208px, 100%); }
.batch-detail .el-pagination { margin: 12px 0; max-width: 100%; overflow: auto; }
.found, .batch-row-detail p { color: var(--tianshu-text-secondary); font-size: 12px; }
.row-key { display: flex; gap: 8px 16px; align-items: center; flex-wrap: wrap; border-left: 3px solid var(--el-color-primary); padding: 12px; background: var(--tianshu-bg-soft); margin-bottom: 16px; overflow-wrap: anywhere; }
.row-values { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(min(300px, 100%), 1fr)); }
dl { margin: 0; border: 1px solid var(--tianshu-border-subtle); border-radius: 5px; overflow: hidden; }
dl > div { display: grid; grid-template-columns: minmax(95px, 40%) minmax(0, 1fr); font-size: 13px; overflow-wrap: anywhere; }
dl > div + div { border-top: 1px solid var(--tianshu-border-subtle); }
dt, dd { margin: 0; padding: 10px 12px; }
dt { background: var(--tianshu-bg-soft); }
dt code { display: block; color: var(--tianshu-text-secondary); font-size: 12px; }
dd { align-self: center; white-space: pre-wrap; }
h4 { font-size: 14px; margin: 16px 0 8px; }
pre { padding: 12px; margin: 0; background: var(--tianshu-bg-soft); line-height: 1.65; font-size: 13px; white-space: pre-wrap; overflow-wrap: anywhere; }
details { margin-top: 14px; }
summary { cursor: pointer; margin-bottom: 8px; }
</style>
