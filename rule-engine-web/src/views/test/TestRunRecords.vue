<template>
  <section class="run-records" :class="{ 'management-list-page management-table-region': review }">
    <div class="uiue-search-container uiue-filter-toolbar">
      <span v-if="review">仅显示待审批的生产测试。通过后仍需申请人确认执行。</span>
      <el-form v-else inline size="small" @submit.prevent="search">
        <el-form-item label="追踪号">
          <el-input v-model="traceId" clearable placeholder="输入生产订单的 trace_id" aria-label="追踪号 trace_id" @clear="search" />
        </el-form-item>
        <el-form-item><el-button type="primary" native-type="submit" :loading="loading">查询</el-button></el-form-item>
      </el-form>
      <div class="uiue-btn-bar"><div class="btn-right">
        <table-column-settings v-model="order" :columns="columns" :storage-key="'tianshu:table-columns:test-runs:' + (review ? 'review' : 'own')" />
        <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      </div></div>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table v-else :data="records" :aria-busy="loading" size="small" border show-overflow-tooltip :max-height="review ? undefined : 440"
      :class="{ 'management-table': review }" :empty-text="loading ? '正在查询…' : review ? '没有待审批的生产测试' : appliedTraceId ? '未找到该追踪号对应的生产测试' : '暂无测试记录'">
      <el-table-column v-for="column in visibleColumns" :key="column.key" :label="column.label" :min-width="column.width">
        <template #default="{ row }">
          <el-tag v-if="column.key === 'status'" :type="runStatusType(displayStatus(row))" size="small">{{ runStatusLabel(displayStatus(row)) }}</el-tag>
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
    <el-dialog v-if="detail" v-model="visible" append-to-body :width="detail.batch && !review ? 'min(1640px, 96vw)' : 'min(1160px, 94vw)'"
      :title="review ? '生产测试审批详情' : '测试记录详情'" @close="close">
      <div class="record-info">
        <strong>{{ detail.targetName }} · {{ detail.batch ? '批量' : '单笔' }} · {{ detail.rowCount }} 笔</strong>
        <el-tag size="small" :type="runStatusType(displayStatus(detail))">{{ runStatusLabel(displayStatus(detail)) }}</el-tag>
        <span>申请人 {{ detail.applicant }} · {{ detail.createdAt }}</span>
        <span v-if="detail.reviewer">审批人 {{ detail.reviewer }} · {{ detail.reviewedAt }}</span>
        <span v-if="detail.comment">审批意见 · {{ detail.comment }}</span>
        <span v-if="detail.error">{{ detail.error }}</span>
      </div>
      <el-alert v-if="review" type="warning" :closable="false" show-icon
        title="会真实调用生产服务、执行写入、记录日志并按配置计费。审批仅授权当前全部输入执行一次。" />
      <section v-else-if="showRecoveries" aria-label="生产订单执行状态" class="recoveries">
        <div class="recovery-heading">
          <strong>生产订单执行状态</strong>
          <span v-if="appliedTraceId">仅显示追踪号 {{ appliedTraceId }}</span>
          <span v-if="detail.batch && detail.hasUnknown && appliedTraceId && !recoveryRows.some(row => row.status === 'UNKNOWN')">
            本批另有回执待核实，请在结果明细中查看。
          </span>
          <el-button size="small" :disabled="deciding" :loading="refreshing" @click="refreshRecovery">刷新状态</el-button>
        </div>
        <el-alert v-if="recoveryError" :title="recoveryError" type="error" :closable="false" />
        <el-table :data="recoveryPageRows" border size="small" max-height="320" empty-text="未记录匹配的生产订单，无法恢复">
          <el-table-column prop="rowNo" label="序号" width="64" />
          <el-table-column prop="traceId" label="追踪号 (trace_id)" min-width="260" />
          <el-table-column label="状态" width="116">
            <template #default="{ row }"><el-tag size="small" :type="runStatusType(row.status)">{{ runStatusLabel(row.status) }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="attemptNo" label="尝试次数" width="88" />
          <el-table-column label="说明" min-width="180">
            <template #default="{ row }">{{ recoveryReason(row) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="100" fixed="right" align="center" class-name="table-operation-column">
            <template #default="{ row }">
              <el-button v-if="canResume(row)" size="small" type="primary" :disabled="deciding || refreshing" @click="resume(row)">恢复执行</el-button>
              <span v-else>不可恢复</span>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination v-if="recoveryRows.length > 10" v-model:current-page="recoveryPage" size="small"
          :total="recoveryRows.length" :page-size="10" layout="total, prev, pager, next" />
      </section>
      <p v-else-if="detail.mode === 'OFFLINE'">离线测试每次重新执行，可载入原输入后再次测试。查看和下载只读取本批已保存的结果。</p>
      <template v-if="!review && detail.batch && !showRecoveries && (detail.status === 'RUNNING' || detail.status === 'CANCELLED' && detail.startedAt || recoveryError)">
        <el-button size="small" :loading="refreshing" @click="refreshRecovery">刷新状态</el-button>
        <el-alert v-if="recoveryError" :title="recoveryError" type="error" :closable="false" />
      </template>
      <test-run-summary v-if="!review && showResult" :key="detail.id" :record="detail" />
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
        <el-button v-if="!review && detail.request?.rows?.length && (detail.mode === 'OFFLINE' || !['INTERRUPTED', 'UNKNOWN'].includes(displayStatus(detail)))"
          type="primary" :disabled="deciding || refreshing" @click="$emit('restore', detail)">载入测试</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script>
import { getTestRun, listTestRuns, resumeTestRun, reviewTestRun } from '@/api/testRuns'
import { stringifyExactJson } from '@/utils/exactJson'
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import TestRunSummary from './TestRunSummary.vue'
import { allowsRunAction, pendingReceipt, runStatusLabel, runStatusType } from './testRunTools'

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
  emits: ['restore', 'resumed'],
  data: () => ({
    records: [], loading: false, error: '', sequence: 0, page: 1, pageSize: DEFAULT_TABLE_PAGE_SIZE, total: 0,
    columns, order: columns.map(column => column.key),
    visible: false, detail: null, inputPage: 1, detailSequence: 0, deciding: false, comment: '',
    traceId: '', appliedTraceId: '', recoveryPage: 1, recoveryError: '', refreshing: false, recoveryTimer: null,
  }),
  computed: {
    showResult() {
      const run = this.detail
      if (!run) return false
      if (run.results?.length || run.traceSummary) return true
      if (!run.batch) return false
      return ['FAILED','COMPLETED','RUNNING','INTERRUPTED'].includes(run.status)
        || run.status === 'CANCELLED' && !!run.startedAt
    },
    visibleColumns() { return this.order.map(key => columns.find(column => column.key === key)).filter(Boolean) },
    showRecoveries() {
      if (this.detail?.batch && this.detail.status === 'COMPLETED' && !this.appliedTraceId && !this.detail.summary?.remaining) return false
      return !this.review && this.detail?.mode === 'PRODUCTION' && (this.detail.recoveries?.length > 0 ||
        ['RUNNING', 'INTERRUPTED', 'UNKNOWN'].includes(this.detail.status))
    },
    recoveryRows() {
      if (!this.showRecoveries) return []
      const rows = this.detail.recoveries || []
      return this.appliedTraceId ? rows.filter(row => row.traceId === this.appliedTraceId) : rows
    },
    recoveryPageRows() {
      return this.recoveryRows.slice((this.recoveryPage - 1) * 10, this.recoveryPage * 10)
    },
    hasResumePermission() {
      return this.showRecoveries && ['RULE', 'EXPERIMENT'].includes(this.detail.targetType)
        && (!this.projectId || String(this.projectId) === String(this.detail.projectId))
        && allowsRunAction(this.detail, 'edit') && allowsRunAction(this.detail, 'submit')
    },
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
  beforeUnmount() { this.sequence++; this.close() },
  methods: {
    runStatusLabel, runStatusType,
    displayStatus(run) { return pendingReceipt(run) ? 'UNKNOWN' : run.status },
    search() {
      this.appliedTraceId = this.traceId.trim()
      this.page = 1
      return this.load()
    },
    async load() {
      const sequence = ++this.sequence
      if (!this.visible) this.detailSequence++
      this.error = ''
      this.loading = true
      this.records = []
      try {
        const { data } = await listTestRuns({ review: this.review, projectId: this.projectId || undefined,
          traceId: this.review ? undefined : this.appliedTraceId || undefined, pageNum: this.page, pageSize: this.pageSize })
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
      clearTimeout(this.recoveryTimer)
      this.refreshing = false
      this.visible = false
      this.detail = null
      this.deciding = false
    },
    updateDetail(data) {
      this.detail = data
      // 中断时，详情从加密断点核实的状态比列表摘要更完整。
      const record = this.records.find(item => item.id === data.id)
      if (record) Object.assign(record, { status: data.status, hasUnknown: data.hasUnknown, canResume: data.canResume })
    },
    async inspect(row) {
      const sequence = ++this.detailSequence
      try {
        const { data } = await getTestRun(row.id)
        if (sequence !== this.detailSequence || String(data?.id) !== String(row.id)) return
        this.inputPage = 1
        this.comment = ''
        this.recoveryError = ''
        this.updateDetail(data)
        this.visible = true
        clearTimeout(this.recoveryTimer)
        if (!this.review && data.status === 'RUNNING') this.recoveryTimer = setTimeout(() => this.refreshRecovery(), 2500)
        const first = this.recoveryRows.findIndex(row => this.canResume(row))
        this.recoveryPage = first < 0 ? 1 : Math.floor(first / 10) + 1
        if (this.appliedTraceId && this.recoveryRows.length) this.inputPage = this.recoveryRows[0].rowNo
        else if (first >= 0) this.inputPage = this.recoveryRows[first].rowNo
      } catch (error) {
        if (sequence === this.detailSequence) this.error = error.message || '读取测试详情失败'
      }
    },
    canResume(row) {
      return this.visible && !this.recoveryError && this.hasResumePermission && this.detail.status === 'INTERRUPTED'
        && this.detail.canResume === true && row.canResume === true && this.recoveryRows.includes(row)
        && ['INTERRUPTED', 'QUEUED', 'WAITING_EXTERNAL', 'FAILED_RETRYABLE'].includes(row.status)
        && typeof row.traceId === 'string' && !!row.traceId.trim() && Number.isInteger(row.attemptNo) && row.attemptNo >= 0
        && Number.isInteger(row.rowNo) && row.rowNo > 0 && row.rowNo <= this.detail.rowCount
    },
    recoveryReason(row) {
      if (this.recoveryError) return '请刷新状态后核对'
      if (!this.hasResumePermission) return '没有该项目的生产测试执行权限'
      if (row.reason) return row.reason
      if (this.canResume(row)) return '可按原审批快照恢复'
      return { SUCCEEDED: '已成功，不重复执行', COMPLETED: '已完成，不重复执行', RUNNING: '执行中，请稍后刷新',
        QUEUED: '尚未执行' }[row.status] || '当前订单不可恢复'
    },
    async refreshRecovery() {
      if (!this.visible || this.review || !(this.showRecoveries || this.detail?.batch) || this.refreshing) return
      clearTimeout(this.recoveryTimer)
      const sequence = this.detailSequence
      const id = this.detail.id
      this.refreshing = true
      try {
        const { data } = await getTestRun(id)
        if (sequence !== this.detailSequence) return
        if (data?.id !== id || data.mode !== this.detail.mode || data.batch !== this.detail.batch) throw new Error('返回的测试记录与当前记录不符')
        this.updateDetail(data)
        this.recoveryError = ''
        if (data.status === 'RUNNING') this.recoveryTimer = setTimeout(() => this.refreshRecovery(), 2500)
      } catch (error) {
        if (sequence === this.detailSequence) this.recoveryError = error.message || '刷新失败，请重新核对订单状态'
      } finally { if (sequence === this.detailSequence) this.refreshing = false }
    },
    async resume(row) {
      if (this.deciding || this.refreshing || !this.canResume(row)) return
      const sequence = this.detailSequence
      const { id, batch, targetName } = this.detail
      const { traceId, rowNo, attemptNo } = row
      const scope = batch ? '随后继续未派发的订单，跳过已完成的订单。' +
        (this.detail.hasUnknown ? '受理状态未知的订单也会跳过，禁止重发。' : '') : ''
      this.deciding = true
      try {
        await this.$confirm(targetName + ' · 第 ' + rowNo + ' 笔 · trace_id ' + traceId +
          '。按已批准的原始快照恢复，无需重新审批。' + scope + '可能真实调用外部服务、执行写入并按配置计费。',
          '确认恢复生产测试', { type: 'warning', confirmButtonText: '确认恢复', cancelButtonText: '取消', closeOnClickModal: false })
        if (sequence !== this.detailSequence || !this.canResume(row) || this.detail.id !== id || row.traceId !== traceId ||
            row.rowNo !== rowNo || row.attemptNo !== attemptNo) return
        const { data } = await resumeTestRun(id, traceId, attemptNo)
        if (sequence !== this.detailSequence) return
        if (data?.id !== id || !data.status || (!batch && data.status === 'COMPLETED' && data.results?.[0]?.traceId !== traceId)) {
          throw new Error('恢复响应与原测试记录不符')
        }
        this.$emit('resumed', data, this.detail.request)
        await this.refreshRecovery()
      } catch (error) {
        if (sequence === this.detailSequence && error?.message) this.recoveryError = error.message + '。请刷新状态后核对，勿重复提交。'
      } finally { if (sequence === this.detailSequence) this.deciding = false }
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
.uiue-filter-toolbar { flex-wrap: wrap; }
.uiue-filter-toolbar .el-form-item { min-width: 0; max-width: 100%; }
.uiue-filter-toolbar .el-input { width: min(280px, 100%); }
.recoveries { min-width: 0; margin-block: 16px; }
.recovery-heading { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; margin-bottom: 12px; overflow-wrap: anywhere; }
.recovery-heading span { color: var(--tianshu-text-secondary); font-size: 13px; }
.recovery-heading .el-button { margin-inline-start: auto; }
.recoveries .el-alert { margin-bottom: 12px; }
.record-info { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; margin-bottom: 16px; overflow-wrap: anywhere; }
summary { cursor: pointer; margin-block: 12px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 240px; overflow: auto; padding: 12px; background: var(--tianshu-bg-soft); }
.el-pagination { margin-block: 12px; overflow: auto; }
</style>
