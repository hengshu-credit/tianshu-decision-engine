<template>
  <section class="run-records" :class="{ 'management-list-page management-table-region': review }">
    <div class="uiue-search-container uiue-filter-toolbar">
      <span>{{ review ? '仅显示待审批的生产测试。通过后仍需申请人确认执行。' : '可载入待审批或已通过的申请，继续执行原输入。' }}</span>
      <div class="uiue-btn-bar"><div class="btn-right">
        <table-column-settings v-model="order" :columns="columns" :storage-key="'tianshu:table-columns:test-runs:' + (review ? 'review' : 'own')" />
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      </div></div>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table v-else :data="records" :aria-busy="loading" size="small" border show-overflow-tooltip :max-height="review ? undefined : 440"
      :class="{ 'management-table': review }" :empty-text="review ? '没有待审批的生产测试' : '暂无测试记录'">
      <el-table-column v-for="column in visibleColumns" :key="column.key" :label="column.label" :min-width="column.width">
        <template #default="{ row }">
          <el-tag v-if="column.key === 'status'" :type="runStatusType(row.status)" size="small">{{ runStatusLabel(row.status) }}</el-tag>
          <template v-else>{{ column.format ? column.format(row) : row[column.key] || '—' }}</template>
        </template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" fixed="right" align="center" width="92">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="inspect(row)">查看</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="total" v-model:current-page="page" :page-size="pageSize" :total="total"
      layout="total, prev, pager, next" @current-change="load" />
    <el-dialog v-if="detail" v-model="visible" append-to-body width="min(1160px, 94vw)"
      :title="review ? '生产测试审批详情' : '测试记录详情'" @close="close">
      <div class="record-info">
        <strong>{{ detail.targetName }} · {{ detail.batch ? '批量' : '单笔' }} · {{ detail.rowCount }} 笔</strong>
        <el-tag size="small" :type="runStatusType(detail.status)">{{ runStatusLabel(detail.status) }}</el-tag>
        <span>申请人 {{ detail.applicant }} · {{ detail.createdAt }}</span>
        <span v-if="detail.reviewer">审批人 {{ detail.reviewer }} · {{ detail.reviewedAt }}</span>
        <span v-if="detail.comment">审批意见 · {{ detail.comment }}</span>
        <span v-if="detail.error">{{ detail.error }}</span>
      </div>
      <el-alert v-if="review" type="warning" :closable="false" show-icon
        title="会真实调用生产服务、执行写入、记录日志并按配置计费。审批仅授权当前全部输入执行一次。" />
      <test-run-summary v-if="detail.results?.length || detail.batch && ['FAILED','CANCELLED','RUNNING'].includes(detail.status)" :key="detail.id" :record="detail" />
      <details v-if="detail.request" :open="review || detail.status === 'PENDING'">
        <summary>查看目标与申请输入</summary>
        <h4>目标与版本</h4>
        <pre>{{ targetJson }}</pre>
        <h4>申请输入</h4>
        <pre>{{ inputJson }}</pre>
        <el-pagination v-if="detail.request.rows.length > 1" v-model:current-page="inputPage"
          :total="detail.request.rows.length" :page-size="1" layout="prev, pager, next, total" size="small" />
      </details>
      <el-input v-if="canReview" v-model="comment" type="textarea" maxlength="500" :rows="3"
        aria-label="审批意见" placeholder="填写审批意见" />
      <template #footer>
        <el-button @click="close">关闭</el-button>
        <template v-if="canReview">
          <el-button type="danger" plain :disabled="deciding" @click="decide('REJECT')">驳回</el-button>
          <el-button type="primary" :disabled="deciding" @click="decide('APPROVE')">通过</el-button>
        </template>
        <el-button v-if="!review && detail.status === 'PENDING'" type="danger" plain :disabled="deciding" @click="decide('CANCEL')">撤回申请</el-button>
        <el-button v-if="!review && detail.request?.rows?.length" type="primary" :disabled="deciding" @click="$emit('restore', detail)">载入测试</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script>
import { getTestRun, listTestRuns, reviewTestRun } from '@/api/testRuns'
import { stringifyExactJson } from '@/utils/exactJson'
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import TestRunSummary from './TestRunSummary.vue'
import { allowsRunAction, runStatusLabel, runStatusType } from './testRunTools'

const columns = [
  { key: 'targetName', label: '测试目标', width: 165, required: true },
  { key: 'targetType', label: '类型', width: 98, format: row => row.targetType === 'RULE' ? '规则' : '分流实验' },
  { key: 'projectId', label: '项目 ID', width: 100, format: row => row.projectId || '全局' },
  { key: 'mode', label: '执行模式', width: 104, format: row => row.mode === 'OFFLINE' ? '离线测试' : '生产调用' },
  { key: 'rowCount', label: '测试笔数', width: 110, format: row => row.batch ? '批量 · ' + row.rowCount : '单笔' },
  { key: 'status', label: '状态', width: 96 },
  { key: 'applicant', label: '申请人', width: 120 },
  { key: 'createdAt', label: '提交时间', width: 170, format: row => row.createdAt?.slice(0, 19).replace('T', ' ') },
  { key: 'id', label: '测试编号', width: 185 },
]
export default {
  components: { TableColumnSettings, TestRunSummary },
  props: { review: Boolean, projectId: { type: [String, Number], default: null } },
  emits: ['restore'],
  data: () => ({
    records: [], loading: false, error: '', sequence: 0, page: 1, pageSize: DEFAULT_TABLE_PAGE_SIZE, total: 0,
    columns, order: columns.map(column => column.key),
    visible: false, detail: null, inputPage: 1, detailSequence: 0, deciding: false, comment: '',
  }),
  computed: {
    visibleColumns() { return this.order.map(key => columns.find(column => column.key === key)).filter(Boolean) },
    targetJson() {
      const { executionIdentity, ruleBindings } = this.detail.schema || {}
      return stringifyExactJson({ ...this.detail.request, rows: undefined, executionIdentity, ruleBindings }, 2)
    },
    inputJson() { return stringifyExactJson(this.detail.request.rows[this.inputPage - 1], 2) },
    canReview() {
      return this.review && this.detail?.mode === 'PRODUCTION' && this.detail.status === 'PENDING'
        && this.detail.request?.rows?.length === this.detail.rowCount && allowsRunAction(this.detail, 'approve')
    },
  },
  mounted() { this.load() },
  deactivated() { this.close() },
  beforeUnmount() { this.sequence++; this.detailSequence++ },
  methods: {
    runStatusLabel, runStatusType,
    async load() {
      const sequence = ++this.sequence
      this.error = ''
      this.loading = true
      this.records = []
      try {
        const { data } = await listTestRuns({ review: this.review, projectId: this.projectId || undefined, pageNum: this.page, pageSize: this.pageSize })
        if (sequence !== this.sequence) return
        this.total = Number(data.total)
        if (!data.records.length && this.page > 1) { this.page = 1; return this.load() }
        this.records = data.records
      } catch (error) {
        if (sequence === this.sequence) this.error = error.message || '读取测试记录失败'
      } finally { if (sequence === this.sequence) this.loading = false }
    },
    close() {
      this.detailSequence++
      this.visible = false
      this.detail = null
      this.deciding = false
    },
    async inspect(row) {
      const sequence = ++this.detailSequence
      try {
        const { data } = await getTestRun(row.id)
        if (sequence !== this.detailSequence || String(data?.id) !== String(row.id)) return
        this.inputPage = 1
        this.comment = ''
        this.detail = data
        this.visible = true
      } catch (error) {
        if (sequence === this.detailSequence) this.error = error.message || '读取测试详情失败'
      }
    },
    async decide(action) {
      if (this.deciding || !this.visible || (action === 'CANCEL' ? this.review || this.detail.status !== 'PENDING' : !this.canReview)) return
      const sequence = this.detailSequence
      const label = { APPROVE: '通过', REJECT: '驳回', CANCEL: '撤回' }[action]
      this.deciding = true
      try {
        await this.$confirm(this.detail.targetName + ' · ' + this.detail.rowCount + ' 笔。通过后仍须由申请人确认执行。',
          '确认' + label + '生产测试申请', { type: 'warning', confirmButtonText: '确认' + label, cancelButtonText: '取消' })
        if (sequence !== this.detailSequence) return
        await reviewTestRun(this.detail.id, action, this.comment)
        if (sequence !== this.detailSequence) return
        this.close()
        await this.load()
      } catch (error) {
        if (sequence === this.detailSequence && error?.message) this.$message.error(error.message)
      } finally { if (sequence === this.detailSequence) this.deciding = false }
    },
  },
}
</script>

<style scoped>
.run-records { min-width: 0; }
.uiue-filter-toolbar > span { color: var(--tianshu-text-secondary); font-size: 13px; }
.record-info { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; margin-bottom: 16px; overflow-wrap: anywhere; }
summary { cursor: pointer; margin-block: 12px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 240px; overflow: auto; padding: 12px; background: var(--tianshu-bg-soft); }
.el-pagination { margin-block: 12px; overflow: auto; }
</style>
