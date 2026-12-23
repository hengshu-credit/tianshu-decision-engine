<template>
  <span v-if="canView" class="governance-workspace-entry">
    <el-button size="small" :disabled="busy" @click="open">草稿与审批</el-button>
    <resource-workspace-drawer v-model="visible" title="草稿与审批" size="min(960px, 100vw)" fit-tables>
      <div class="uiue-search-container uiue-filter-toolbar">
        <el-form inline size="small" :disabled="busy" @submit.prevent="search">
          <el-form-item label="查看范围"><el-select v-model="viewScope" aria-label="查看范围" @change="selectFirstAvailable">
            <el-option label="我的申请" value="MINE" /><el-option v-if="canReview" label="全部可见申请" value="ALL" />
          </el-select></el-form-item>
          <el-form-item label="审批状态"><el-select popper-class="filter-select-options" v-model="status" aria-label="审批状态" @change="search">
            <el-option v-for="item in statuses" :key="item.value" :label="item.label" :title="item.label" :value="item.value" />
            <el-option label="已通过" value="APPROVED" />
          </el-select></el-form-item>
        </el-form>
        <div class="uiue-action-group">
          <el-button v-if="hasSelectableDrafts || selectedDrafts.length" type="primary" size="small" :disabled="busy || loading || !selectedDrafts.length" @click="publishSelected">
            批量提交审批{{ selectedDrafts.length ? '（' + selectedDrafts.length + '）' : '' }}
          </el-button>
          <el-button size="small" :disabled="busy" :loading="loading" @click="load()">刷新</el-button>
        </div>
      </div>
      <p class="workspace-help">保存草稿后仍可编辑；发布审批通过后才生效。新增内容待审批时须先驳回才能删除。</p>
      <route-button v-if="lastSubmitted && canReview" link type="primary" :to="'/approval/' + lastSubmitted.id" :navigate="() => review(lastSubmitted)">查看「{{ title(lastSubmitted) }}」的发布审批</route-button>
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <el-alert v-if="batchFailures.length" :title="batchSummary" type="warning" show-icon @close="batchFailures = []">
        <ul class="submission-failures"><li v-for="{ draft, reason } in batchFailures" :key="draft.id">{{ title(draft) }}：{{ reason }}</li></ul>
      </el-alert>
      <el-table ref="workspaceTable" class="workspace-table" :aria-busy="loading" :data="rows" row-key="id" :empty-text="loading ? '正在读取…' : '当前范围没有草稿或审批申请'" @selection-change="onSelectionChange">
        <el-table-column v-if="showSelectionColumn" type="selection" :selectable="canSelectDraft" width="44" />
        <el-table-column label="内容" min-width="200" show-overflow-tooltip><template #default="{ row }">{{ title(row) }}</template></el-table-column>
        <el-table-column label="变更" width="90"><template #default="{ row }">{{ actionLabel(row.action) }}</template></el-table-column>
        <el-table-column label="状态" width="110"><template #default="{ row }"><el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag></template></el-table-column>
        <el-table-column prop="applicant" label="申请人" min-width="100" show-overflow-tooltip />
        <el-table-column prop="reviewComment" label="审批意见" min-width="150" show-overflow-tooltip />
        <el-table-column prop="updateTime" label="更新时间" min-width="170" />
        <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['发布', '查看详情', '删除草稿', '撤回'])" fixed="right"><template #default="{ row }">
          <el-button v-if="row.status === 'EDITING' && canPublish(row)" :data-request-id="row.id" link type="success" :disabled="busy" @click="publish(row)">{{ submitLabel(row) }}</el-button>
          <el-button v-if="resourceType === 'BILLING_POLICY' && viewScope === 'MINE' && row.status === 'EDITING' && canEdit(row)" link type="primary" :disabled="busy" @click="visible = false; $emit('edit-billing', row)">编辑</el-button>
          <route-button v-if="canReview" :data-review-id="row.id" link type="primary" :disabled="busy" :to="'/approval/' + row.id" :navigate="() => review(row)">查看详情</route-button>
          <el-button v-if="viewScope === 'MINE' && row.status === 'EDITING' && row.action === 'CREATE' && canEdit(row)" link type="danger" :disabled="busy" @click="discard(row)">删除草稿</el-button>
          <el-button v-if="viewScope === 'MINE' && row.status === 'PENDING' && !isNewContentRequest(row) && canEdit(row)" link :disabled="busy" @click="withdraw(row)">撤回</el-button>
          <span v-if="row.status === 'PENDING' && isNewContentRequest(row)" class="workspace-help">驳回后可删除</span>
        </template></el-table-column>
      </el-table>
      <div v-if="selectedDrafts.length" class="workspace-selection-summary">
        <span>已选择 {{ selectedDrafts.length }} 项</span>
        <el-button v-if="canSelectAcrossPages" link type="primary" size="small" :disabled="busy || loading" @click="selectAllAcrossPages">
          选择全部 {{ total }} 项
        </el-button>
        <el-button link size="small" :disabled="busy" @click="clearSelection">清除选择</el-button>
      </div>
      <el-pagination :current-page="page" :page-size="tablePageSize" :page-sizes="[10, 20, 30, 50, 100, 200, 500]" :total="total" :disabled="busy" :pager-count="5" layout="total, sizes, prev, pager, next" @update:current-page="changePage" @update:page-size="changePageSize" />
    </resource-workspace-drawer>
  </span>
</template>
<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { fieldViews } from '@/security/builtinPermissions'
import ResourceWorkspaceDrawer from './common/ResourceWorkspaceDrawer.vue'
import { listWorkspaceDrafts, listGovernanceRequests, submitGovernanceRequest, submitGovernanceDrafts, cancelGovernanceRequest, deleteResource } from '@/api/governance'
import { billingRequestAllowed } from '@/security/billingPermissions'
import { hasPermission } from '@/security/permissionState'
import { resourceActionPermission, resourceViewPermission } from '@/security/pickerAccess'
import { publicationConfirmation, submissionArgs } from '@/utils/versionPublication'
import { isNewContentRequest } from '@/utils/governanceWorkspace'
import { parseMetadataResponse } from '@/utils/metadataResponse'
import { routeProjectId, routeSupportsProjectContext } from '@/utils/projectContext'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

const statuses = [
  { value: 'EDITING', label: '草稿' },
  { value: 'PENDING', label: '审批中' },
  { value: 'CONFLICT', label: '审批冲突' },
  { value: 'REJECTED', label: '已驳回' },
  { value: 'CANCELLED', label: '已取消' },
  { value: 'ALL', label: '全部状态' },
]
export default {
  name: 'GovernanceWorkspaceToolbar',
  emits: ['edit-billing'],
  components: { ResourceWorkspaceDrawer },
  props: { resourceType: { type: String, default: '' }, projectId: { type: [String, Number], default: null } },
  data: () => ({ tablePageSize: DEFAULT_TABLE_PAGE_SIZE, visible: false, loading: false, busy: false, status: 'EDITING', viewScope: 'MINE', page: 1, total: 0, rows: [], lastSubmitted: null, error: '', sequence: 0, statuses, selectedDrafts: [], selectionSyncing: false, batchFailures: [], batchSummary: '' }),
  computed: {
    tab() { return this.resourceType ? '' : 'FIELD' },
    canView() { return hasPermission(this.resourceType ? resourceViewPermission(this.resourceType) : fieldViews) },
    canReview() { return hasPermission('approval:view') },
    contextProjectId() {
      const currentProject = routeSupportsProjectContext(this.$route?.path) ? this.$store?.state?.currentProject : null
      return this.projectId || routeProjectId(this.$route, currentProject) || undefined
    },
    contextKey() { return `${this.resourceType}:${this.tab}:${this.contextProjectId || ''}` },
    hasSelectableDrafts() { return this.rows.some(this.canSelectDraft) },
    showSelectionColumn() { return this.viewScope === 'MINE' && (this.hasSelectableDrafts || this.selectedDrafts.length > 0) },
    canSelectAcrossPages() { return this.selectedDrafts.length > 0 && this.total > this.rows.length && this.selectedDrafts.length < this.total },
  },
  watch: { contextKey() { this.sequence++; this.visible = false; this.rows = []; this.lastSubmitted = null; this.loading = false } },
  mounted() { window.addEventListener('tianshu:resource-draft-change', this.refreshIfOpen) },
  beforeUnmount() { this.sequence++; window.removeEventListener('tianshu:resource-draft-change', this.refreshIfOpen) },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    isNewContentRequest,
    canEdit(row) {
      if (row.resourceType === 'BILLING_POLICY') return billingRequestAllowed(row) && hasPermission(row.action === 'CREATE' ? 'billing:create' : 'billing:edit', row)
      return hasPermission(resourceActionPermission(row.resourceType, 'edit')) },
    canPublish(row) { return this.viewScope === 'MINE' && this.canEdit(row) && hasPermission('approval:submit',row) && hasPermission(resourceActionPermission(row.resourceType, 'submit'),row) },
    canSelectDraft(row) { return row.status === 'EDITING' && this.canPublish(row) },
    statusLabel(status) { return status === 'APPROVED' ? '已通过' : statuses.find(item => item.value === status)?.label || status },
    statusType(status) { return { APPROVED: 'success', PENDING: 'warning', REJECTED: 'danger', CONFLICT: 'danger' }[status] || 'info' },
    actionLabel(action) { return { CREATE: '新增', UPDATE: '修改', RESTORE: '恢复版本', ENABLE: '启用', DISABLE: '停用', DELETE: '删除' }[action] || action },
    submitLabel(row) { return row.action === 'DELETE' ? '提交删除审批' : row.action === 'DISABLE' ? '提交停用审批' : '发布' },
    refreshIfOpen() { if (this.visible && !this.busy) this.load() },
    open() { this.visible = true; return this.selectFirstAvailable() },
    selectFirstAvailable() {
      this.page = 1
      this.batchFailures = []
      return this.load(statuses.map(item => item.value))
    },
    changePage(page) {
      if (page === this.page) return
      this.page = page
      return this.load([this.status], { preserveSelection: true })
    },
    changePageSize(size) {
      if (size === this.tablePageSize) return
      this.tablePageSize = size
      this.page = 1
      this.batchFailures = []
      this.clearSelection()
      return this.load()
    },
    search() { this.page = 1; this.batchFailures = []; this.clearSelection(); return this.load() },
    clearSelection() {
      this.selectedDrafts = []
      if (typeof this.$refs.workspaceTable?.clearSelection === 'function') this.$refs.workspaceTable.clearSelection()
    },
    onSelectionChange(selection) {
      if (this.selectionSyncing) return
      const currentIds = new Set(this.rows.map(row => String(row.id)))
      const selectedIds = new Set(selection.map(row => String(row.id)))
      const previousPages = this.selectedDrafts.filter(row => !currentIds.has(String(row.id)))
      const currentPage = this.rows.filter(row => selectedIds.has(String(row.id)) && this.canSelectDraft(row))
      this.selectedDrafts = [...previousPages, ...currentPage]
    },
    async syncSelection() {
      await this.$nextTick()
      if (!this.$refs.workspaceTable) return
      this.selectionSyncing = true
      const selectedIds = new Set(this.selectedDrafts.map(row => String(row.id)))
      try {
        if (typeof this.$refs.workspaceTable.toggleRowSelection === 'function') {
          this.rows.forEach(row => this.$refs.workspaceTable.toggleRowSelection(row, selectedIds.has(String(row.id))))
        }
      } finally {
        this.selectionSyncing = false
      }
    },
    async selectAllAcrossPages() {
      if (this.busy || this.loading || !this.canSelectAcrossPages) return
      const context = this.contextKey
      const status = this.status
      const fetchPageSize = 500
      this.busy = true
      try {
        const params = { ...(this.resourceType ? { resourceType: this.resourceType } : { tab: this.tab }), projectId: this.contextProjectId, pageSize: fetchPageSize }
        const fetch = this.viewScope === 'ALL' && this.canReview ? listGovernanceRequests : listWorkspaceDrafts
        const selectedById = new Map(this.selectedDrafts.map(row => [String(row.id), row]))
        const pages = Math.max(1, Math.ceil(this.total / fetchPageSize))
        for (let pageNum = 1; pageNum <= pages; pageNum++) {
          const response = this.viewScope === 'ALL' && this.canReview
            ? await fetch({ ...params, taskScope: 'ALL', status: status === 'ALL' ? undefined : status, pageNum })
            : await fetch({ ...params, status, pageNum })
          if (this.contextKey !== context || !this.visible) return
          for (const row of response.data?.records || []) {
            if (this.canSelectDraft(row)) selectedById.set(String(row.id), row)
          }
        }
        this.selectedDrafts = [...selectedById.values()]
        await this.syncSelection()
        this.$message.success(`已选择 ${this.selectedDrafts.length} 项草稿`)
      } catch (error) {
        if (this.contextKey === context) this.$message.error(error.message || '跨页全选失败')
      } finally { this.busy = false }
    },
    async load(candidates = [this.status], { preserveSelection = false } = {}) {
      const sequence = ++this.sequence
      this.loading = true; this.error = ''
      this.rows = []
      if (!preserveSelection) this.clearSelection()
      try {
        const params = { ...(this.resourceType ? { resourceType: this.resourceType } : { tab: this.tab }), projectId: this.contextProjectId, pageNum: this.page, pageSize: this.tablePageSize }
        for (const status of candidates) {
          const response = this.viewScope === 'ALL' && this.canReview
            ? await listGovernanceRequests({ ...params, taskScope: 'ALL', status: status === 'ALL' ? undefined : status })
            : await listWorkspaceDrafts({ ...params, status })
          if (sequence !== this.sequence) return
          const rows = response.data?.records || []
          if (rows.length || candidates.length === 1 || status === 'ALL') {
            this.status = status
            this.rows = rows
            this.total = response.data?.total || 0
            await this.syncSelection()
            break
          }
        }
      } catch (error) { if (sequence === this.sequence) this.error = error.message || '草稿与审批读取失败，请重试' }
      finally { if (sequence === this.sequence) this.loading = false }
    },
    title(row) {
      let value = {}
      try { value = parseMetadataResponse(row.draftSnapshotJson || '{}') } catch { /* Preserve the request number for older incomplete records. */ }
      const keys = { RULE: 'ruleName', PROJECT: 'projectName', VARIABLE: 'varLabel', DATA_OBJECT: 'objectLabel', MODEL: 'modelName', FUNCTION: 'funcName', EXTERNAL_API: 'apiName', EXTERNAL_DATASOURCE: 'datasourceName', DATABASE: 'datasourceName', SFTP: 'datasourceName', EXPERIMENT: 'experimentName', LIST_LIBRARY: 'listName', FIELD_VALIDATION: 'validationName', BILLING_CONFIG: 'billingName', BILLING_POLICY: 'name' }
      return value[keys[row.resourceType]] || row.requestNo
    },
    review(row) { this.visible = false; this.$router.push('/approval/' + row.id) },
    async publishSelected() {
      const drafts = this.selectedDrafts.filter(row => this.canSelectDraft(row))
      if (this.busy || this.loading || !drafts.length) return
      const context = this.contextKey
      this.busy = true
      try {
        const choice = publicationConfirmation(`将 ${drafts.length} 份草稿提交审批？审批通过后才会发布。`, drafts,
          row => `「${this.title(row)}」（${this.actionLabel(row.action)}）`)
        await this.$confirm(choice.message, '批量提交审批', { customClass: 'batch-draft-confirm' })
        if (this.contextKey !== context || !this.visible) return
        const failures = await submitGovernanceDrafts(drafts, choice.options)
        if (this.contextKey !== context || !this.visible) return
        const submitted = drafts.length - failures.length
        if (failures.length) {
          this.batchSummary = `已提交 ${submitted} 份，${failures.length} 份提交失败`
          this.batchFailures = failures
          await this.load()
        } else {
          this.$message.success(`已提交 ${submitted} 份草稿进入审批`)
          await this.selectFirstAvailable()
        }
      } catch (error) {
        if (error !== 'cancel' && error !== 'close') this.$message.error(error.message || '批量提交失败')
      } finally { this.busy = false }
    },
    async publish(row) {
      if (this.busy || !this.canPublish(row)) return
      this.busy = true
      try {
        const choice = publicationConfirmation(`${this.submitLabel(row)}「${this.title(row)}」？审批通过后才会发布。`, [row])
        await this.$confirm(choice.message, '提交发布审批')
        await submitGovernanceRequest(...submissionArgs(row, '提交发布审批', choice.options(row)))
        this.lastSubmitted = row
        this.$message.success('已提交审批'); await this.load()
      } catch (error) { if (error !== 'cancel' && error !== 'close' && !error?.requestErrorNotified) this.$message.error(error.message || '提交失败') }
      finally { this.busy = false }
    },
    async discard(row) {
      try {
        await this.$confirm(`删除「${this.title(row)}」的未发布草稿？`, '删除草稿')
        this.busy = true
        if (row.resourceType !== 'BILLING_POLICY' && String(row.resourceId || '').match(/^[1-9]\d*$/)) {
          const response = await deleteResource(row.resourceType, row.resourceId)
          if (!response.data?.deleted) { this.$message.success('已生成删除审批草稿'); await this.load(); return }
        } else await cancelGovernanceRequest(row.id, '删除未发布草稿')
        this.$message.success('草稿已删除，无需审批'); await this.load()
      } catch (error) { if (error !== 'cancel' && error !== 'close' && !error?.requestErrorNotified) this.$message.error(error.message || '删除失败') }
      finally { this.busy = false }
    },
    async withdraw(row) {
      this.busy = true
      try { await cancelGovernanceRequest(row.id, '撤回发布申请'); await this.load() }
      catch (error) { if (!error?.requestErrorNotified) this.$message.error(error.message || '撤回失败') }
      finally { this.busy = false }
    },
  },
}
</script>
<style scoped>
.governance-workspace-entry { display: inline-flex; vertical-align: middle; }
.workspace-help { color: var(--tianshu-text-secondary); font-size: 12px; line-height: 1.6; }
.el-form { display: flex; flex-wrap: wrap; gap: 8px; }
.el-select { width: 160px; }
.el-pagination { margin-top: 16px; }
.workspace-selection-summary { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 10px 0 0; color: var(--tianshu-text-secondary); font-size: 12px; }
.submission-failures { margin: 4px 0; padding-left: 20px; max-height: 8em; overflow: auto; }
:global(.batch-draft-confirm .el-message-box__message) { max-height: 50vh; overflow: auto; white-space: pre-line; overflow-wrap: anywhere; }
</style>
