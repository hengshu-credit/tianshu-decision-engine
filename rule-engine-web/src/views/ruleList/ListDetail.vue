<template>
  <div class="uiue-list-page list-detail-page">
    <div class="detail-header uiue-detail-header">
      <div class="uiue-detail-header__title">
        <route-button size="small" class="uiue-detail-back" aria-label="返回" title="返回名单列表" to="/list"><app-icon name="Back" /></route-button>
        <div>
        <div class="detail-title">{{ library.listName || '名单详情' }}</div>
        <div class="detail-meta">
          {{ library.listCode || '-' }} · {{ listTypeLabel(library.listType) }}
        </div>
        </div>
      </div>
      <page-help>
        <guidance-group
          guide-id="list-detail.steps"
          label="名单内容变更流程"
          :items="[
            { key: 'edit', label: '填写或导入', detail: '准备新增、修改或删除的记录' },
            { key: 'submit', label: '提交审批', detail: '核对变更内容并提交审批' },
            { key: 'approve', label: '审批通过后生效', detail: '生效后可查看有效记录与变更日志' },
          ]"
        >
          <template #header>
            <strong>名单内容变更流程</strong>
            <p class="change-guide">审批通过前，当前有效记录和变更日志都不会改变。系统会自动跳过重复数据，提示错误行。导出的 Excel 包含记录 ID，修改或删除时可保留该列。</p>
          </template>
        </guidance-group>
      </page-help>
    </div>

    <div
      v-if="batchFeedback && !dialogVisible"
      class="batch-feedback"
      :class="{ 'is-error': batchFeedback.hasErrors }"
      role="alert"
    >
      <div class="batch-feedback-title">{{ batchFeedback.title }}</div>
      <div class="batch-feedback-summary">{{ batchFeedback.summary }}</div>
      <ul v-if="batchFeedback.errors.length" class="batch-feedback-errors">
        <li v-for="(error, index) in batchFeedback.errors.slice((batchFeedback.page - 1) * tablePageSize, batchFeedback.page * tablePageSize)" :key="index">
          {{ error }}
        </li>
      </ul>
      <el-pagination v-if="batchFeedback.errors.length > tablePageSize" v-model:current-page="batchFeedback.page" :page-size="tablePageSize" :total="batchFeedback.errors.length" layout="total, prev, pager, next" small />
      <el-button link type="primary" @click="batchFeedback = null">关闭提示</el-button>
    </div>

    <input ref="fileInput" type="file" accept=".xlsx" class="hidden-file" @change="handleFileChange" />
    <el-tabs v-model="activeTab">
      <el-tab-pane label="名单内容" name="records">
        <div class="uiue-search-container uiue-filter-toolbar" data-testid="record-filter-toolbar">
          <el-form :inline="true" size="small" @submit.prevent @keyup.enter="handleQuery">
            <el-form-item label="内容类型">
              <el-select
                popper-class="filter-select-options"
                v-model="query.itemType"
                clearable
                placeholder="全部"
                style="width: 120px"
              >
                <el-option
                  v-for="opt in itemTypeOptions"
                  :key="opt.value"
                  :label="opt.label"
                  :title="opt.label"
                  :value="opt.value"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="状态">
              <el-select
                v-model="query.status"
                clearable
                placeholder="全部"
                style="width: 100px"
              >
                <el-option label="启用" :value="1" />
                <el-option label="停用" :value="0" />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-checkbox v-model="query.effectiveOnly"
                >仅有效期内</el-checkbox
              >
            </el-form-item>
            <el-form-item label="关键字">
              <remote-filter-select
                v-model:value="query.keyword"
                :fetch-options="fetchKeywordOptions"
                :option-fields="['itemContent', 'reason', 'remark']"
                allow-free-input
                :placeholder="keywordPlaceholder(query.itemType)"
                style="width: 180px"
              />
            </el-form-item>
            <el-form-item>
              <el-button size="small" type="primary" @click="handleQuery">查询</el-button>
              <el-button size="small" @click="resetQuery">重置</el-button>
            </el-form-item>
          </el-form>
          <div class="uiue-btn-bar">
            <div class="btn-right">
              <el-button size="small" :icon="ElIconDownload" @click="downloadTemplate">模板</el-button>
              <el-button v-permission="'list:upload'" size="small" :icon="ElIconUpload2" @click="$refs.fileInput.click()">导入并审批</el-button>
              <el-button v-permission="'list:export'" size="small" :icon="ElIconDownload" @click="exportData">导出</el-button>
              <el-button
                v-permission="'list:create'"
                type="primary"
                size="small"
                :icon="ElIconPlus"
                @click="handleCreate"
                >新增变更</el-button
              >
            </div>
          </div>
        </div>
        <el-table show-overflow-tooltip
          :data="records"
          border
          size="small"
          :aria-busy="loading"
          style="width: 100%"
        >
          <el-table-column
            prop="itemContent"
            label="名单内容"
            min-width="180"
            show-overflow-tooltip
          />
          <el-table-column label="内容类型" width="100" align="center">
            <template v-slot="{ row }"
              ><el-tag size="small">{{
                itemTypeLabel(row.itemType)
              }}</el-tag></template
            >
          </el-table-column>
          <el-table-column label="有效期" min-width="230" show-overflow-tooltip>
            <template v-slot="{ row }"
              >{{ formatTime(row.effectiveTime) || '立即' }} 至
              {{ formatTime(row.expireTime) || '长期' }}</template
            >
          </el-table-column>
          <el-table-column
            prop="reason"
            label="插入原因"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column
            prop="remark"
            label="备注"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column
            prop="lastOperation"
            label="操作"
            width="80"
            align="center"
          />
          <el-table-column prop="createTime" label="插入时间" min-width="160" />
          <el-table-column label="状态" width="70" align="center">
            <template v-slot="{ row }"
              ><el-tag
                :type="row.status === 1 ? 'success' : 'info'"
                size="small"
                >{{ row.status === 1 ? '启用' : '停用' }}</el-tag
              ></template
            >
          </el-table-column>
          <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="执行操作" :width="operationColumnWidth(['修改', '追踪', '删除'])" align="center">
            <template v-slot="{ row }">
              <el-button
                v-permission="'list:edit'"
                link
                size="small"
                type="warning"
                @click="handleEdit(row)"
                >修改</el-button
              >
              <el-button
                link
                size="small"
                type="primary"
                @click="handleTrace(row)"
                >追踪</el-button
              >
              <el-button
                v-permission="'list:delete'"
                link
                size="small"
                type="danger"
                class="btn-delete"
                @click="handleDelete(row)"
                >删除</el-button
              >
            </template>
          </el-table-column>
        </el-table>
        <el-pagination
          :current-page="query.pageNum"
          :page-size="query.pageSize"
          :total="total"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
          @current-change="
            (p) => {
              query.pageNum = p
              loadRecords()
            }
          "
          @size-change="
            (s) => {
              query.pageSize = s
              query.pageNum = 1
              loadRecords()
            }
          "
        />
      </el-tab-pane>
      <el-tab-pane label="变更日志" name="logs">
        <div class="uiue-search-container uiue-filter-toolbar" data-testid="log-filter-toolbar">
          <el-form :inline="true" size="small" @submit.prevent @keyup.enter="handleLogQuery">
            <el-form-item label="内容类型">
              <el-select popper-class="filter-select-options" v-model="logQuery.itemType" :disabled="Boolean(traceRecord)" clearable placeholder="全部" style="width: 120px">
                <el-option v-for="opt in itemTypeOptions" :key="opt.value" :label="opt.label" :title="opt.label" :value="opt.value" />
              </el-select>
            </el-form-item>
            <el-form-item label="执行操作">
              <el-select v-model="logQuery.operation" clearable placeholder="全部" style="width: 100px">
                <el-option label="新增" value="ADD" />
                <el-option label="修改" value="UPDATE" />
                <el-option label="删除" value="DELETE" />
              </el-select>
            </el-form-item>
            <el-form-item label="关键字">
              <remote-filter-select
                v-model:value="logQuery.keyword"
                :fetch-options="fetchLogKeywordOptions"
                :option-fields="['itemContent', 'reason', 'remark']"
                allow-free-input
                :placeholder="keywordPlaceholder(logQuery.itemType)"
                style="width: 180px"
              />
            </el-form-item>
            <el-form-item label="操作时间" class="list-log-time-filter">
              <el-date-picker v-model="logTimeRange" type="datetimerange" value-format="YYYY-MM-DD HH:mm:ss"
                range-separator="至" start-placeholder="开始时间" end-placeholder="结束时间" style="width: 100%" />
            </el-form-item>
            <el-form-item>
              <el-button size="small" type="primary" @click="handleLogQuery">查询</el-button>
              <el-button size="small" @click="resetLogQuery">重置</el-button>
              <el-button v-if="traceRecord" size="small" @click="clearTrace">查看全部日志</el-button>
            </el-form-item>
          </el-form>
          <div class="uiue-btn-bar">
            <div class="btn-right">
              <el-button size="small" :icon="ElIconDownload" @click="downloadTemplate">模板</el-button>
              <el-button v-permission="'list:upload'" size="small" :icon="ElIconUpload2" @click="$refs.fileInput.click()">导入并审批</el-button>
              <el-button v-permission="'list:export'" size="small" :icon="ElIconDownload" @click="exportData">导出</el-button>
            </div>
          </div>
        </div>
        <div v-if="traceRecord" class="trace-title">正在追踪：{{ traceRecord.itemContent }}</div>
        <el-table show-overflow-tooltip
          :data="logs"
          border
          size="small"
          :aria-busy="logLoading"
          style="width: 100%"
        >
          <el-table-column
            prop="itemContent"
            label="名单内容"
            min-width="180"
            show-overflow-tooltip
          />
          <el-table-column label="内容类型" width="100" align="center">
            <template v-slot="{ row }">{{
              itemTypeLabel(row.itemType)
            }}</template>
          </el-table-column>
          <el-table-column prop="operation" label="执行操作" width="90" />
          <el-table-column prop="ruleCode" label="来源规则" min-width="150" show-overflow-tooltip>
            <template v-slot="{ row }">{{ row.ruleCode || '-' }}</template>
          </el-table-column>
          <el-table-column label="执行来源" min-width="245">
            <template #default="{ row }">{{ actionSourceLabel(row) }}</template>
          </el-table-column>
          <el-table-column prop="rootTraceId" label="根追踪 ID" min-width="180" />
          <el-table-column prop="ruleVersion" label="规则版本" width="90" />
          <el-table-column label="有效期" min-width="230" show-overflow-tooltip>
            <template v-slot="{ row }">{{ formatPeriod(row) }}</template>
          </el-table-column>
          <el-table-column
            prop="changeContent"
            label="变更内容"
            min-width="260"
            show-overflow-tooltip
          />
          <el-table-column
            prop="reason"
            label="原因"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column
            prop="remark"
            label="备注"
            min-width="150"
            show-overflow-tooltip
          />
          <el-table-column prop="createTime" label="操作时间" min-width="160" />
        </el-table>
        <el-pagination
          :current-page="logQuery.pageNum"
          :page-size="logQuery.pageSize"
          :total="logTotal"
          layout="total,sizes,prev,pager,next"
          :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
          @current-change="onLogPageChange"
          @size-change="onLogSizeChange"
        />
      </el-tab-pane>
    </el-tabs>

    <el-dialog
      :title="form.id ? '修改名单记录并审批' : '新增名单记录并审批'"
      v-model="dialogVisible"
      width="640px"
      append-to-body
    >
      <div
        v-if="batchFeedback"
        class="batch-feedback is-error"
        role="alert"
      >
        <div class="batch-feedback-title">{{ batchFeedback.title }}</div>
        <div class="batch-feedback-summary">{{ batchFeedback.summary }}</div>
        <ul v-if="batchFeedback.errors.length" class="batch-feedback-errors">
          <li v-for="(error, index) in batchFeedback.errors" :key="index">
            {{ error }}
          </li>
        </ul>
      </div>
      <el-form
        ref="form"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="form"
        :rules="rules"
        label-width="100px"
        size="small"
      >
        <el-form-item label="名单内容" prop="itemContent">
          <el-input
            v-model="form.itemContent"
            placeholder="手机号、身份证、IP、设备号等"
          />
        </el-form-item>
        <el-form-item label="内容类型" prop="itemType">
          <el-select v-model="form.itemType" style="width: 180px">
            <el-option
              v-for="opt in itemTypeOptions"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
          <el-switch
            v-model="form.status"
            :active-value="1"
            :inactive-value="0"
            active-text="启用"
            inactive-text="停用"
            style="margin-left: 16px"
          />
        </el-form-item>
        <el-form-item label="有效期">
          <el-date-picker
            v-model="validRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="生效时间"
            end-placeholder="失效时间"
            value-format="YYYY-MM-DDTHH:mm:ss"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="插入原因">
          <el-input v-model="form.reason" />
        </el-form-item>
        <el-form-item label="插入备注">
          <el-input v-model="form.remark" type="textarea" :rows="3" />
        </el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button v-permission="(form.id ? 'list:edit' : 'list:create')" type="primary" @click="submit"
            >生成审批草稿</el-button
          >
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import PageHelp from '@/components/common/PageHelp.vue'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import { markRaw } from 'vue'
import {
  Download as ElIconDownload,
  Upload as ElIconUpload2,
  Plus as ElIconPlus,
} from '@element-plus/icons-vue'
import {
  getLibrary,
  listRecords,
  stageRecordChange,
  listRecordLogs,
  importRecords,
  listTemplateUrl,
  listExportUrl,
} from '@/api/ruleList'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

function emptyRecordQuery(pageSize = DEFAULT_TABLE_PAGE_SIZE) {
  return { pageNum: 1, pageSize, itemType: '', status: '', keyword: '', effectiveOnly: false }
}

function emptyLogQuery(pageSize = DEFAULT_TABLE_PAGE_SIZE) {
  return { pageNum: 1, pageSize, itemType: '', operation: '', keyword: '' }
}

export default {
  components: { GuidanceGroup, PageHelp, RemoteFilterSelect },
  data() {
    return {
      tablePageSize: DEFAULT_TABLE_PAGE_SIZE,
      listId: this.$route.params.id,
      library: {},
      activeTab: 'records',
      loading: false,
      logLoading: false,
      records: [],
      logs: [],
      batchFeedback: null,
      traceRecord: null,
      total: 0,
      logTotal: 0,
      query: emptyRecordQuery(),
      logQuery: emptyLogQuery(),
      logTimeRange: [],
      dialogVisible: false,
      validRange: [],
      form: this.emptyForm(),
      itemTypeOptions: [
        { label: '手机号', value: 'MOBILE' },
        { label: '身份证', value: 'ID_CARD' },
        { label: '地址', value: 'ADDRESS' },
        { label: 'IP', value: 'IP' },
        { label: '设备号', value: 'DEVICE' },
        { label: '姓名', value: 'NAME' },
        { label: 'GPS', value: 'GPS' },
        { label: '邮箱', value: 'EMAIL' },
        { label: '银行卡', value: 'BANK_CARD' },
        { label: '其他', value: 'OTHER' },
      ],
      rules: {
        itemContent: [
          { required: true, message: '请输入名单内容', trigger: 'blur' },
        ],
        itemType: [
          { required: true, message: '请选择内容类型', trigger: 'change' },
        ],
      },
      ElIconDownload: markRaw(ElIconDownload),
      ElIconUpload2: markRaw(ElIconUpload2),
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  name: 'ListDetail',
  mixins: [pageTabState('activeTab', ['records', 'logs']), workspaceTabTitleMixin(vm => vm.library.listName)],
  created() {
    this.loadLibrary()
    this.loadRecords()
    this.loadLogs()
  },
  watch: {
    '$route.params.id'(id) {
      if (String(id || '') === String(this.listId || '')) return
      this.listId = id
      this.library = {}
      this.records = []
      this.logs = []
      this.traceRecord = null
      this.batchFeedback = null
      this.logTotal = 0
      this.query = emptyRecordQuery(this.query.pageSize)
      this.logQuery = emptyLogQuery(this.logQuery.pageSize)
      this.logTimeRange = []
      this.activeTab = 'records'
      this.dialogVisible = false
      this.form = this.emptyForm()
      this.validRange = []
      this.loadLibrary()
      this.loadRecords()
      this.loadLogs()
    },
  },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    keywordPlaceholder(itemType) {
      return `${itemType ? this.itemTypeLabel(itemType) : '内容'}/原因/备注`
    },
    fetchKeywordOptions({ query, pageNum, pageSize }) {
      const params = { ...this.query, keyword: query, pageNum, pageSize }
      if (params.status === '') delete params.status
      return listRecords(this.listId, params)
    },
    fetchLogKeywordOptions({ query, pageNum, pageSize }) {
      return listRecordLogs(this.listId, this.buildLogParams({ keyword: query, pageNum, pageSize }))
    },
    buildLogParams(overrides = {}) {
      const params = { ...this.logQuery, ...overrides }
      if (this.traceRecord) {
        params.itemType = this.traceRecord.itemType
        params.itemContent = this.traceRecord.itemContent
      }
      if (this.logTimeRange && this.logTimeRange.length === 2) {
        params.startTime = this.logTimeRange[0]
        params.endTime = this.logTimeRange[1]
      }
      ;['itemType', 'operation', 'keyword'].forEach(field => {
        if (!params[field]) delete params[field]
      })
      return params
    },
    emptyForm() {
      return {
        id: null,
        itemContent: '',
        itemType: 'MOBILE',
        effectiveTime: '',
        expireTime: '',
        reason: '',
        remark: '',
        lastOperation: 'ADD',
        status: 1,
      }
    },
    async loadLibrary() {
      const res = await getLibrary(this.listId)
      this.library = res.data || {}
    },
    async loadRecords() {
      this.loading = true
      try {
        const params = { ...this.query }
        if (params.status === '') delete params.status
        const res = await listRecords(this.listId, params)
        this.records = (res.data && res.data.records) || []
        this.total = (res.data && res.data.total) || 0
      } finally {
        this.loading = false
      }
    },
    async loadLogs() {
      this.logLoading = true
      try {
        const res = await listRecordLogs(this.listId, this.buildLogParams())
        this.logs = (res.data && res.data.records) || []
        this.logTotal = (res.data && res.data.total) || 0
      } finally {
        this.logLoading = false
      }
    },
    handleQuery() {
      this.query.pageNum = 1
      this.loadRecords()
    },
    resetQuery() {
      this.query = emptyRecordQuery(this.query.pageSize)
      this.loadRecords()
    },
    handleLogQuery() {
      this.logQuery.pageNum = 1
      this.loadLogs()
    },
    resetLogQuery() {
      this.logQuery = emptyLogQuery(this.logQuery.pageSize)
      if (this.traceRecord) this.logQuery.itemType = this.traceRecord.itemType
      this.logTimeRange = []
      this.loadLogs()
    },
    handleCreate() {
      this.batchFeedback = null
      this.form = this.emptyForm()
      this.validRange = []
      this.dialogVisible = true
    },
    handleEdit(row) {
      this.batchFeedback = null
      this.form = { ...this.emptyForm(), ...row, lastOperation: 'UPDATE' }
      this.validRange =
        row.effectiveTime || row.expireTime
          ? [
              this.normalizeDateTime(row.effectiveTime),
              this.normalizeDateTime(row.expireTime),
            ]
          : []
      this.dialogVisible = true
    },
    handleTrace(row) {
      if (!row || !row.itemType || !String(row.itemContent || '').trim()) return
      this.traceRecord = row
      this.activeTab = 'logs'
      this.resetLogQuery()
    },
    clearTrace() {
      this.traceRecord = null
      this.resetLogQuery()
    },
    onLogPageChange(page) {
      this.logQuery.pageNum = page
      this.loadLogs()
    },
    onLogSizeChange(size) {
      this.logQuery.pageSize = size
      this.logQuery.pageNum = 1
      this.loadLogs()
    },
    submit() {
      this.$refs.form.validate(async (valid) => {
        if (!valid) return
        const payload = { ...this.form }
        payload.effectiveTime =
          this.validRange && this.validRange[0]
            ? this.normalizeDateTime(this.validRange[0])
            : null
        payload.expireTime =
          this.validRange && this.validRange[1]
            ? this.normalizeDateTime(this.validRange[1])
            : null
        const operation = payload.id ? 'UPDATE' : 'ADD'
        const response = await stageRecordChange(
          this.listId,
          operation,
          payload
        )
        if (this.handleBatchResult(response.data || {}, '名单记录变更')) {
          this.dialogVisible = false
        }
      })
    },
    handleDelete(row) {
      this.$confirm(
        `将为名单内容「${row.itemContent}」生成删除审批。审批通过前，该记录仍保持当前状态。`,
        '发起删除审批',
        { type: 'warning' }
      )
        .then(async () => {
          const response = await stageRecordChange(
            this.listId,
            'DELETE',
            row
          )
          this.handleBatchResult(response.data || {}, '删除变更')
        })
        .catch(() => {})
    },
    async handleFileChange(event) {
      const file = event.target.files && event.target.files[0]
      event.target.value = ''
      if (!file) return
      const res = await importRecords(this.listId, file)
      const data = res.data || {}
      this.handleBatchResult(data, 'Excel 导入')
    },
    handleBatchResult(data, sourceLabel) {
      const validCount = (data.addCount || 0) +
        (data.updateCount || 0) + (data.deleteCount || 0)
      const summary = `共 ${data.totalCount || 0} 条，待变更 ${validCount} 条，` +
        `重复 ${data.duplicateCount || 0} 条，错误 ${data.invalidCount || 0} 条`
      if (data.submittable && data.approvalRequestId) {
        this.batchFeedback = null
        this.$message.success(
          `${sourceLabel}已生成审批草稿；${summary}`
        )
        this.$router.push('/approval/' + data.approvalRequestId)
        return true
      }
      const errors = data.errors || []
      const hasErrors = (data.invalidCount || 0) > 0 || errors.length > 0
      const allDuplicate = !hasErrors && validCount === 0 && data.duplicateCount > 0
      this.batchFeedback = {
        submittable: false,
        hasErrors,
        title: `${sourceLabel}${allDuplicate ? '无需变更' : '未提交审批'}`,
        summary,
        errors,
        page: 1,
      }
      if (allDuplicate) this.$message.info('所有记录均已存在，无需重复提交')
      else this.$message.warning(hasErrors ? '请按页面提示修正错误后重新提交' : '没有可提交的变更，请检查表格内容')
      return false
    },
    downloadTemplate() {
      window.open(listTemplateUrl, '_blank')
    },
    exportData() {
      window.open(listExportUrl(this.listId), '_blank')
    },
    formatTime(value) {
      return value ? String(value).replace('T', ' ') : ''
    },
    actionSourceLabel(row) {
      if (!row.taskId) return row.operator || '—'
      const source = typeof row.actionSource === 'string' ? JSON.parse(row.actionSource) : row.actionSource
      const group = { TEST: '测试组', CHAMPION: '冠军组', CHALLENGER: '挑战组' }
      const parts = [source?.id ? `规则 #${source.id}` : '规则动作']
      if (source?.groupId) parts.push(`实验 #${source.experimentId} · ${group[source.groupType] || '实验组'} #${source.groupId}`)
      if (source?.outcome) parts.push(source.outcome === 'SUCCESS' ? '根规则成功' : '根规则失败')
      if (source?.traceId && source.traceId !== row.rootTraceId) parts.push(`触发追踪 ${source.traceId}`)
      return parts.join(' · ')
    },
    formatPeriod(row) {
      if (!row) return '立即 至 长期'
      const start = this.formatTime(row.effectiveTime) || '立即'
      const end = this.formatTime(row.expireTime) || '长期'
      return `${start} 至 ${end}`
    },
    normalizeDateTime(value) {
      if (!value) return ''
      return String(value).trim().replace(' ', 'T')
    },
    itemTypeLabel(type) {
      const opt = this.itemTypeOptions.find((item) => item.value === type)
      return opt ? opt.label : type
    },
    listTypeLabel(type) {
      return (
        { BLACK: '黑名单', GREY: '灰名单', WHITE: '白名单', OTHER: '其他' }[
          type
        ] ||
        type ||
        '-'
      )
    },
  },
}
</script>

<style scoped>
.change-guide { margin: 4px 0 12px; }
.list-detail-page :deep(.uiue-filter-toolbar .el-form-item) {
  margin-right: 16px;
}
.list-detail-page :deep(.list-log-time-filter) {
  width: 396px;
  max-width: calc(100% - 16px);
}
.list-detail-page :deep(.list-log-time-filter .el-form-item__content) {
  min-width: 0;
}
.detail-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
  padding: 12px 14px;
  background: var(--tianshu-bg-surface);
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
}
.detail-title {
  font-size: 16px;
  font-weight: 600;
  color: var(--tianshu-text-primary);
  line-height: 1.4;
}
.detail-meta {
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  margin-top: 2px;
}
.detail-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.hidden-file {
  display: none;
}
.batch-feedback {
  margin-bottom: 12px;
  padding: 12px 14px;
  border: 1px solid var(--tianshu-success-border);
  border-radius: 6px;
  background: var(--tianshu-success-bg);
}
.batch-feedback.is-error {
  border-color: var(--tianshu-warning-border);
  background: var(--tianshu-warning-bg);
}
.batch-feedback-title {
  color: var(--tianshu-warning-text);
  font-size: 13px;
  font-weight: 600;
}
.batch-feedback-summary {
  margin-top: 4px;
  color: var(--tianshu-text-secondary);
  font-size: 12px;
}
.batch-feedback-errors {
  margin: 8px 0 4px;
  padding-left: 20px;
  color: var(--tianshu-warning-text);
  font-size: 12px;
  line-height: 1.7;
}
.trace-title {
  margin-bottom: 12px;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
}
</style>
