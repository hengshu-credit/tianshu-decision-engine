<template>
  <div class="uiue-list-page approval-page management-list-page">
    <section aria-label="审批任务概览">
      <el-tabs v-model="activeScope" @tab-change="changeScope">
        <el-tab-pane v-for="scope in taskScopes" :key="scope.name" :name="scope.name" :label="scope.label">
          <template #label>
            {{ scope.label }}<span v-if="scope.count" class="scope-count" aria-hidden="true">{{ summary[scope.count] ?? '—' }}</span>
          </template>
        </el-tab-pane>
      </el-tabs>
    </section>

    <test-run-records v-if="activeScope === 'TEST_RUNS'" ref="testApprovals" :project-id="contextProjectId" review />
    <template v-else>
    <div class="filter-bar uiue-search-container uiue-filter-toolbar">
      <el-form inline size="small" class="approval-filters" @submit.prevent @keyup.enter="search">
        <el-form-item label="关键词" class="approval-keyword">
          <remote-filter-select
            v-model:value="filters.keyword"
            :fetch-options="fetchKeywordOptions"
            :option-fields="['requestNo', 'changeSummary']"
            allow-free-input
            placeholder="审批单号或变更说明"
          />
        </el-form-item>
        <el-form-item label="资源类型">
          <el-select popper-class="filter-select-options" v-model="filters.resourceType" clearable filterable placeholder="全部类型">
            <el-option v-for="item in resourceOptions" :key="item.value" :label="item.label" :title="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="!['PENDING', 'MY_DRAFT'].includes(activeScope)" label="申请状态">
          <el-select popper-class="filter-select-options" v-model="filters.status" clearable placeholder="全部状态">
            <el-option v-for="item in visibleStatusOptions" :key="item.value" :label="item.label" :title="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="生命周期动作">
          <el-select popper-class="filter-select-options" v-model="filters.action" clearable placeholder="全部动作">
            <el-option v-for="item in actionOptions" :key="item.value" :label="item.label" :title="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item class="approval-query-actions">
          <el-button type="primary" @click="search">查询</el-button>
          <el-button @click="resetFilters">重置</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings v-model="tableColumnOrders.approvalColumns" :columns="approvalColumns" :storage-key="columnStorageKey" />
          <el-button v-if="activeScope === 'PENDING'" type="success" size="small" :loading="batchBusy" :disabled="loading || batchBusy || !selectedApprovals.length" @click="batchApproveSelected">
            批量审批通过{{ selectedApprovals.length ? '（' + selectedApprovals.length + '）' : '' }}
          </el-button>
        </div>
      </div>
    </div>

    <async-state v-if="loadError" compact :error="loadError" @retry="refreshApprovals" />
    <div v-if="selectedApprovals.length" class="approval-selection-summary">
      <span>已选择 {{ selectedApprovals.length }} 项待审批申请</span>
      <el-button v-if="canSelectAcrossPages" link type="primary" size="small" :disabled="loading || batchBusy" @click="selectAllAcrossPages">
        选择全部 {{ total }} 项
      </el-button>
      <el-button link size="small" :disabled="batchBusy" @click="clearSelection">清除选择</el-button>
    </div>
    <el-table v-if="!loadError" ref="approvalTable" border size="small" show-overflow-tooltip
      :aria-busy="loading"
      :data="records"
      row-key="id"
      class="approval-table management-table"
      @row-click="openDetail"
      @selection-change="onSelectionChange"
    >
      <el-table-column v-if="showSelectionColumn" type="selection" :selectable="canSelectApproval" width="44" />
      <template v-for="columnKey in (tableColumnOrders.approvalColumns || approvalColumns.map(column => column.key))" :key="columnKey">
        <el-table-column v-if="columnKey === 'projectScope'" label="项目范围" width="100" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.projectScope" size="small"
              :class="row.projectScope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'">
              {{ row.projectScope === 'GLOBAL' ? '全局' : '项目级' }}
            </el-tag>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'projectCode'" label="项目编码" min-width="145">
          <template #default="{ row }">{{ row.projectCode || '—' }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'projectName'" label="项目名称" min-width="160">
          <template #default="{ row }">{{ row.projectName || '—' }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'resourceCode'" label="资源编码" min-width="155">
          <template #default="{ row }">{{ row.resourceCode || '—' }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'request'" label="资源名称" min-width="180">
          <template #default="{ row }">{{ row.resourceName || '—' }}</template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'requestNo'" prop="requestNo" label="审批单号" min-width="210" />
        <el-table-column v-if="columnKey === 'type'" label="类型" width="110">
          <template #default="{ row }">
            {{ resourceTypeLabel(row.resourceType) }}
          </template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'action'" label="动作" width="100">
          <template #default="{ row }">
            {{ actionLabel(row.action) }}
          </template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'status'" label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small">
              {{ statusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="columnKey === 'applicant'" prop="applicant" label="申请人" width="130" />
        <el-table-column v-if="columnKey === 'submitTime'" label="提交时间" width="172">
          <template #default="{ row }">
            {{ formatTime(row.submitTime || row.createTime) }}
          </template>
        </el-table-column>
      </template>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="actionColumnWidth" align="center" fixed="right">
        <template #default="{ row }">
          <div class="table-operation-group" @click.stop>
            <route-button link size="small" type="primary" :to="detailLocation(row)">查看</route-button>
            <el-button v-for="action in actionsById.get(row.id)" :key="action.key"
              link size="small" :type="action.type" :title="action.title"
              @click="$refs.actionDialog.open(row, action.key)">{{ action.label }}</el-button>
          </div>
        </template>
      </el-table-column>
      <template #empty><span v-if="!loading">{{ emptyTitle }}</span></template>
    </el-table>

    <el-pagination v-if="!loading && !loadError" v-model:current-page="pageNum" v-model:page-size="pageSize"
      layout="total, sizes, prev, pager, next" :page-sizes="[10, 20, 30, 50, 100, 200, 500]" :total="total"
      @current-change="changePage" @size-change="changePageSize" />
    <approval-action-dialog ref="actionDialog" @refresh="refreshApprovals" />
    </template>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import TestRunRecords from '../test/TestRunRecords.vue'
import ApprovalActionDialog from './ApprovalActionDialog.vue'
import { approvalActions } from './approvalActions'
import { approvalTableRow, completeApprovalLabels } from './approvalTableRow'
import router from '@/router'
import {
  approveGovernanceRequests,
  getGovernanceSummary,
  listGovernanceRequests,
} from '@/api/governance'
import { routeProjectId } from '@/utils/projectContext'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import AsyncState from '@/components/common/AsyncState.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

const oldColumnKey = 'tianshu:table-columns:approval-list'
const projectResourceKey = oldColumnKey + ':project-resource'
const columnStorageKey = projectResourceKey + ':scope'

function migrateColumnSelection() {
  try {
    if (localStorage.getItem(columnStorageKey) !== null) return
    const previous = localStorage.getItem(projectResourceKey)
    const old = JSON.parse(previous ?? localStorage.getItem(oldColumnKey))
    const keys = Array.isArray(old) && old.length ? old : old?.visibleKeys
    if (!Array.isArray(keys)) return
    const visibleKeys = [...keys]
    if (previous === null) {
      visibleKeys.splice(Math.max(0, keys.indexOf('request')), 0, 'projectCode', 'projectName', 'resourceCode')
    }
    visibleKeys.splice(Math.max(0, visibleKeys.indexOf('projectCode')), 0, 'projectScope')
    localStorage.setItem(columnStorageKey, JSON.stringify({ version: 2, visibleKeys }))
  } catch { /* 浏览器禁用存储时使用默认列。 */ }
}

const STATUS_OPTIONS = [
  { value: 'EDITING', label: '草稿' },
  { value: 'PENDING', label: '审批中' },
  { value: 'APPROVED', label: '已通过' },
  { value: 'REJECTED', label: '已驳回' },
  { value: 'CONFLICT', label: '审批冲突' },
  { value: 'CANCELLED', label: '已取消' }
]

const TERMINAL_STATUS_VALUES = new Set([
  'APPROVED',
  'REJECTED',
  'CANCELLED',
  'CONFLICT',
])

const ACTION_OPTIONS = [
  { value: 'CREATE', label: '新增' },
  { value: 'UPDATE', label: '修改' },
  { value: 'ENABLE', label: '启用' },
  { value: 'DISABLE', label: '停用' },
  { value: 'DELETE', label: '删除' },
  { value: 'RESTORE', label: '恢复版本' }
]

const RESOURCE_OPTIONS = [
  { value: 'SYSTEM_SETTING', label: '系统配置' },
  { value: 'VARIABLE', label: '字段' },
  { value: 'DATA_OBJECT', label: '数据对象' },
  { value: 'FIELD_VALIDATION', label: '字段校验' },
  { value: 'MODEL', label: '模型' },
  { value: 'PYTHON_ENVIRONMENT', label: 'Python 环境' },
  { value: 'EXTERNAL_DATASOURCE', label: '外数源' },
  { value: 'EXTERNAL_API', label: '外数 API' },
  { value: 'DATABASE', label: '数据库' },
  { value: 'SFTP', label: 'SFTP' },
  { value: 'FUNCTION', label: '函数' },
  { value: 'RULE', label: '规则' },
  { value: 'RULE_PROJECT_BINDING', label: '项目规则关联' },
  { value: 'LIST_LIBRARY', label: '名单库' },
  { value: 'LIST_RECORD_BATCH', label: '名单内容批次' },
  { value: 'BILLING_POLICY', label: '账单策略' },
  { value: 'BILLING_CONFIG', label: '计费配置' },
  { value: 'EXPERIMENT', label: '分流' },
  { value: 'TRANSFER_PLAN', label: '迁移方案' },
  { value: 'PROJECT', label: '项目' },
]

export default {
  mixins: [pageTabState('activeScope', ['PENDING', 'MY_DRAFT', 'MINE', 'COMPLETED', 'ALL', 'TEST_RUNS'])],
  name: 'ApprovalList',
  components: { TestRunRecords, ApprovalActionDialog, AsyncState, RemoteFilterSelect, TableColumnSettings },
  data() {
    return {
      columnStorageKey,
      tableColumnOrders: { approvalColumns: null },
      approvalColumns: [
        { key: 'projectScope', label: '项目范围' },
        { key: 'projectCode', label: '项目编码' },
        { key: 'projectName', label: '项目名称' },
        { key: 'resourceCode', label: '资源编码' },
        { key: 'request', label: '资源名称' },
        { key: 'requestNo', label: '审批单号' },
        { key: 'type', label: '类型' },
        { key: 'action', label: '动作' },
        { key: 'status', label: '状态' },
        { key: 'applicant', label: '申请人' },
        { key: 'submitTime', label: '提交时间' },
      ],
      taskScopes: [
        { name: 'PENDING', label: '待处理', count: 'pendingCount' },
        { name: 'MY_DRAFT', label: '我的草稿', count: 'myDraftCount' },
        { name: 'MINE', label: '我的申请', count: 'myRequestCount' },
        { name: 'COMPLETED', label: '已结束', count: 'completedCount' },
        { name: 'ALL', label: '全部记录' },
        { name: 'TEST_RUNS', label: '生产测试审批' },
      ],
      resourceOptions: RESOURCE_OPTIONS,
      statusOptions: STATUS_OPTIONS,
      actionOptions: ACTION_OPTIONS,
      activeScope: 'PENDING',
      filters: {
        keyword: '',
        resourceType: '',
        status: '',
        action: '',
      },
      summary: {},
      records: [],
      pageNum: 1,
      pageSize: DEFAULT_TABLE_PAGE_SIZE,
      total: 0,
      loading: false,
      loadError: '',
      requestSequence: 0,
      hasActivated: false,
      summarySequence: 0,
      contextProjectId: null,
      selectedApprovals: [],
      selectionSyncing: false,
      batchBusy: false,
    }
  },
  computed: {
    scopeQuery() {
      return this.activeScope === 'MY_DRAFT'
        ? { taskScope: 'MINE', status: 'EDITING' }
        : { taskScope: this.activeScope, status: this.filters.status || undefined }
    },
    actionsById() {
      return new Map(this.records.map(row => [row.id, approvalActions(row)]))
    },
    showSelectionColumn() {
      return this.activeScope === 'PENDING' && (this.records.some(this.canSelectApproval) || this.selectedApprovals.length > 0)
    },
    canSelectAcrossPages() {
      return this.activeScope === 'PENDING' && this.selectedApprovals.length > 0 && this.total > this.records.length && this.selectedApprovals.length < this.total
    },
    actionColumnWidth() {
      let width = getOperationColumnWidth(['查看'])
      for (const actions of this.actionsById.values()) {
        width = Math.max(width, getOperationColumnWidth(['查看', ...actions.map(action => action.label)]))
      }
      return width
    },
    visibleStatusOptions() {
      if (this.activeScope !== 'COMPLETED') return this.statusOptions
      return this.statusOptions.filter((item) =>
        TERMINAL_STATUS_VALUES.has(item.value)
      )
    },
    emptyTitle() {
      return this.activeScope === 'PENDING'
        ? '当前没有等待处理的审批'
        : '没有符合条件的审批记录'
    },
  },
  created() {
    migrateColumnSelection()
    this.contextProjectId = routeProjectId(
      this.$route || router.currentRoute.value,
      this.$store && this.$store.state.currentProject
    )
    this.loadSummary()
    this.loadRequests()
  },
  mounted() {
    this.listenForChanges()
  },
  activated() {
    if (this.hasActivated) this.refreshApprovals()
    this.hasActivated = true
    this.listenForChanges()
  },
  deactivated() {
    window.removeEventListener('focus', this.refreshApprovals)
    window.removeEventListener('tianshu:resource-draft-change', this.refreshApprovals)
  },
  beforeUnmount() {
    this.requestSequence++
    this.summarySequence++
    window.removeEventListener('focus', this.refreshApprovals)
    window.removeEventListener('tianshu:resource-draft-change', this.refreshApprovals)
  },
  methods: {
    listenForChanges() {
      window.addEventListener('focus', this.refreshApprovals)
      window.addEventListener('tianshu:resource-draft-change', this.refreshApprovals)
    },
    refreshApprovals() {
      this.loadSummary()
      this.clearSelection()
      this.loadRequests()
    },
    fetchKeywordOptions({ query, pageNum, pageSize }) {
      return listGovernanceRequests({
        ...this.filters,
        ...this.scopeQuery,
        projectId: this.contextProjectId || undefined,
        keyword: query,
        pageNum,
        pageSize,
      })
    },
    async loadSummary() {
      const sequence = ++this.summarySequence
      try {
        const response = await getGovernanceSummary({
          ...(this.contextProjectId ? { projectId: this.contextProjectId } : {}),
        })
        if (sequence === this.summarySequence) this.summary = response.data || {}
      } catch {
        if (sequence === this.summarySequence) this.summary = {}
      }
    },
    canSelectApproval(row) {
      return this.activeScope === 'PENDING' && approvalActions(row).some(action => action.key === 'approve')
    },
    clearSelection() {
      this.selectedApprovals = []
      if (typeof this.$refs.approvalTable?.clearSelection === 'function') this.$refs.approvalTable.clearSelection()
    },
    onSelectionChange(selection) {
      if (this.selectionSyncing) return
      const currentIds = new Set(this.records.map(row => String(row.id)))
      const selectedIds = new Set(selection.map(row => String(row.id)))
      const previousPages = this.selectedApprovals.filter(row => !currentIds.has(String(row.id)))
      const currentPage = this.records.filter(row => selectedIds.has(String(row.id)) && this.canSelectApproval(row))
      this.selectedApprovals = [...previousPages, ...currentPage]
    },
    async syncSelection() {
      await this.$nextTick()
      if (!this.$refs.approvalTable) return
      this.selectionSyncing = true
      const selectedIds = new Set(this.selectedApprovals.map(row => String(row.id)))
      try {
        if (typeof this.$refs.approvalTable.toggleRowSelection === 'function') {
          this.records.forEach(row => this.$refs.approvalTable.toggleRowSelection(row, selectedIds.has(String(row.id))))
        }
      } finally {
        this.selectionSyncing = false
      }
    },
    requestParams(pageNum = this.pageNum, pageSize = this.pageSize) {
      return {
        ...this.scopeQuery,
        tab: undefined,
        resourceType: this.filters.resourceType || undefined,
        keyword: this.filters.keyword || undefined,
        action: this.filters.action || undefined,
        projectId: this.contextProjectId || undefined,
        pageNum,
        pageSize,
      }
    },
    async selectAllAcrossPages() {
      if (this.loading || this.batchBusy || !this.canSelectAcrossPages) return
      const context = this.contextProjectId
      const fetchPageSize = 500
      this.batchBusy = true
      try {
        const selectedById = new Map(this.selectedApprovals.map(row => [String(row.id), row]))
        const pages = Math.max(1, Math.ceil(this.total / fetchPageSize))
        for (let pageNum = 1; pageNum <= pages; pageNum++) {
          const response = await listGovernanceRequests(this.requestParams(pageNum, fetchPageSize))
          if (this.contextProjectId !== context || this.activeScope !== 'PENDING') return
          for (const row of response.data?.records || []) {
            const mapped = approvalTableRow(row)
            if (this.canSelectApproval(mapped)) selectedById.set(String(mapped.id), mapped)
          }
        }
        this.selectedApprovals = [...selectedById.values()]
        await this.syncSelection()
        this.$message.success(`已选择 ${this.selectedApprovals.length} 项待审批申请`)
      } catch (error) {
        if (this.contextProjectId === context) this.$message.error(error.message || '跨页全选失败')
      } finally { this.batchBusy = false }
    },
    async batchApproveSelected() {
      const approvals = this.selectedApprovals.filter(row => this.canSelectApproval(row))
      if (this.batchBusy || this.loading || !approvals.length) return
      const names = approvals.slice(0, 10).map(row => row.resourceName || row.requestNo || `申请 ${row.id}`).join('\n')
      const suffix = approvals.length > 10 ? `\n等共 ${approvals.length} 项` : ''
      this.batchBusy = true
      try {
        await this.$confirm(`将批量审批通过以下申请？${names ? `\n${names}${suffix}` : ''}`, '批量审批通过')
        const failures = await approveGovernanceRequests(approvals)
        const approved = approvals.length - failures.length
        if (failures.length) {
          this.$message.warning(`已审批通过 ${approved} 项，${failures.length} 项失败`)
        } else {
          this.$message.success(`已批量审批通过 ${approved} 项`)
        }
        this.clearSelection()
        await this.loadSummary()
        await this.loadRequests()
      } catch (error) {
        if (error !== 'cancel' && error !== 'close' && !error?.requestErrorNotified) this.$message.error(error.message || '批量审批失败')
      } finally { this.batchBusy = false }
    },
    async loadRequests({ preserveSelection = false } = {}) {
      const sequence = ++this.requestSequence
      if (this.activeScope === 'TEST_RUNS') return this.$refs.testApprovals?.load()
      this.loading = true
      this.records = []
      this.total = 0
      this.loadError = ''
      if (!preserveSelection) this.clearSelection()
      try {
        const response = await listGovernanceRequests(this.requestParams())
        if (sequence !== this.requestSequence) return
        const page = response.data
        if (!Array.isArray(page?.records) || page.total == null) throw new Error('审批记录分页数据不完整')
        const lastPage = Math.max(1, Math.ceil(Number(page.total || 0) / this.pageSize))
        if (!page.records?.length && this.pageNum > lastPage) {
          this.pageNum = lastPage
          return this.loadRequests()
        }
        const rows = page.records.map(approvalTableRow)
        this.records = rows
        this.total = Number(page.total)
        this.loading = false
        const labeled = await completeApprovalLabels(rows)
        if (sequence === this.requestSequence) {
          this.records = labeled
          await this.syncSelection()
        }
      } catch (error) {
        if (sequence === this.requestSequence) this.loadError = error?.message
          ? '审批列表读取失败：' + error.message : '审批列表读取失败，请重新加载'
      } finally {
        if (sequence === this.requestSequence) this.loading = false
      }
    },
    changeScope() {
      this.pageNum = 1
      this.clearSelection()
      if (['PENDING', 'MY_DRAFT'].includes(this.activeScope)) this.filters.status = ''
      if (
        this.activeScope === 'COMPLETED' &&
        !TERMINAL_STATUS_VALUES.has(this.filters.status)
      ) {
        this.filters.status = ''
      }
      this.loadRequests()
    },
    search() {
      this.pageNum = 1
      this.clearSelection()
      this.loadRequests()
    },
    changePage(page) {
      if (page === this.pageNum) return
      this.pageNum = page
      this.loadRequests({ preserveSelection: true })
    },
    changePageSize(size) {
      if (size === this.pageSize) return
      this.pageSize = size
      this.pageNum = 1
      this.clearSelection()
      this.loadRequests()
    },
    resetFilters() {
      this.filters = {
        keyword: '',
        resourceType: '',
        status: '',
        action: '',
      }
      this.search()
    },
    detailLocation(row) {
      const path = '/approval/' + row.id
      return this.contextProjectId ? { path, query: { projectId: this.contextProjectId } } : path
    },
    openDetail(row) {
      router.push(this.detailLocation(row))
    },
    resourceTypeLabel(type) {
      return {
        VARIABLE: '字段',
        DATA_OBJECT: '数据对象',
        MODEL: '模型',
        PYTHON_ENVIRONMENT: 'Python 环境',
        EXTERNAL_DATASOURCE: '外数源',
        EXTERNAL_API: '外数 API',
        DATABASE: '数据库',
        SFTP: 'SFTP',
        FUNCTION: '函数',
        RULE: '规则',
        RULE_PROJECT_BINDING: '项目规则关联',
        LIST_LIBRARY: '名单库',
        LIST_RECORD_BATCH: '名单内容批次',
        FIELD_VALIDATION: '字段校验',
        BILLING_POLICY: '账单策略',
        BILLING_CONFIG: '计费配置',
        SYSTEM_SETTING: '系统配置',
        EXPERIMENT: '分流', TRANSFER_PLAN: '迁移方案',
        PROJECT: '项目'
      }[type] || type || '资源'
    },
    actionLabel(action) {
      return (ACTION_OPTIONS.find(item => item.value === action) || {}).label || action
    },
    statusLabel(status) {
      return (STATUS_OPTIONS.find(item => item.value === status) || {}).label || status
    },
    statusType(status) {
      return {
        EDITING: 'info',
        PENDING: 'warning',
        APPROVED: 'success',
        REJECTED: 'danger',
        CONFLICT: 'danger',
        CANCELLED: 'info'
      }[status] || 'info'
    },
    formatTime(value) {
      return value ? String(value).replace('T', ' ').slice(0, 19) : '—'
    }
  }
}
</script>

<style scoped>
.scope-count {
  margin-left: 6px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.approval-filters .approval-keyword { width: 252px; max-width: 100%; }
.approval-filters :deep(.el-select) { width: 128px; }
.approval-query-actions :deep(.el-form-item__content) { flex-wrap: nowrap; }
.approval-table :deep(tbody tr) { cursor: pointer; }
.approval-page > .el-pagination { margin-top: 16px; }
.approval-selection-summary { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 10px 0 0; color: var(--tianshu-text-secondary); font-size: 12px; }

@media (max-width: 560px) {
  .approval-filters :deep(.el-form-item__label) {
    width: 7em;
    justify-content: flex-start;
  }
}
</style>
