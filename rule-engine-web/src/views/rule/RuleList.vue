<template>
  <div class="uiue-list-page management-list-page">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form :inline="true" size="small" @keyup.enter="handleQuery">
        <el-form-item label="作用范围" prop="scope">
          <el-select
            v-model="queryParams.scope"
            clearable
            filterable
            placeholder="全部"
            style="width: 100px"
          >
            <el-option label="全局" value="GLOBAL" />
            <el-option label="项目" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="!contextProjectId" label="项目编码">
          <project-filter-select
            v-model:value="queryParams.projectCode"
            field="projectCode"
            placeholder="输入筛选"
            style="width: 140px"
          />
        </el-form-item>
        <el-form-item v-if="!contextProjectId" label="项目名称">
          <project-filter-select
            v-model:value="queryParams.projectName"
            field="projectName"
            placeholder="输入筛选"
            style="width: 140px"
          />
        </el-form-item>
        <el-form-item label="发布状态">
          <el-select
            v-model="queryParams.status"
            clearable
            filterable
            placeholder="全部"
            style="width: 100px"
          >
            <el-option label="未发布" :value="0" />
            <el-option label="已发布" :value="1" />
            <el-option label="已下线" :value="2" />
          </el-select>
        </el-form-item>
        <el-form-item label="模型类型">
          <el-select
            v-model="queryParams.modelType"
            clearable
            filterable
            placeholder="全部"
            style="width: 120px"
          >
            <el-option label="决策表" value="TABLE" />
            <el-option label="决策树" value="TREE" />
            <el-option label="决策流" value="FLOW" />
            <el-option label="规则集" value="RULE_SET" />
            <el-option label="交叉表" value="CROSS" />
            <el-option label="评分卡" value="SCORE" />
            <el-option label="复杂交叉表" value="CROSS_ADV" />
            <el-option label="复杂评分卡" value="SCORE_ADV" />
            <el-option label="QL脚本" value="SCRIPT" />
          </el-select>
        </el-form-item>
        <el-form-item label="规则编码">
          <remote-filter-select
            v-model:value="queryParams.ruleCode"
            :fetch-options="fetchRuleCodeOptions"
            option-label-key="ruleCode"
            option-value-key="ruleCode"
            allow-free-input
            placeholder="规则编码"
            style="width: 140px"
          />
        </el-form-item>
        <el-form-item label="规则名称">
          <remote-filter-select
            v-model:value="queryParams.ruleName"
            :fetch-options="fetchRuleNameOptions"
            option-label-key="ruleName"
            option-value-key="ruleName"
            allow-free-input
            placeholder="规则名称"
            style="width: 140px"
          />
        </el-form-item>
        <el-form-item label="发布版本">
          <el-input
            v-model="queryParams.publishedVersion"
            clearable
            placeholder="发布版本"
            style="width: 100px"
          />
        </el-form-item>
        <el-form-item>
          <el-button
            size="small"
            type="primary"
            :icon="ElIconSearch"
            @click="handleQuery"
            >查询</el-button
          >
          <el-button @click="resetQuery">重置</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings
            v-model="ruleColumnOrder"
            :columns="ruleColumns"
            storage-key="tianshu:table-columns:rule-list"
          />
          <governance-workspace-toolbar resource-type="RULE" />
          <el-button
            v-permission="'rule:create'"
            type="primary"
            size="small"
            :icon="ElIconPlus"
            @click="handleCreate"
            >新建规则</el-button
          >
        </div>
      </div>
    </div>
    <el-alert v-if="listError" type="error" :closable="false" :title="listError">
      <el-button link @click="loadData">重新加载规则</el-button>
    </el-alert>
    <el-table class="management-table" show-overflow-tooltip
      :data="tableData"
      border
      size="small"
      :aria-busy="loading"
      :empty-text="listError ? '规则加载失败' : loading ? '正在加载规则' : '暂无符合条件的规则'"
      style="width: 100%"
    >
      <el-table-column
        v-for="column in visibleRuleColumns"
        :key="column.key"
        :prop="column.key"
        :label="column.label"
        :min-width="column.minWidth"
        :align="column.align"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <el-tag
            v-if="column.key === 'scope'"
            :class="row.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'"
            size="small"
          >
            {{ row.scope === 'GLOBAL' ? '全局' : '项目级' }}
          </el-tag>
          <el-tag v-else-if="column.key === 'modelType'" size="small">
            {{ modelTypeLabel(row.modelType) }}
          </el-tag>
          <governance-resource-status v-else-if="column.key === 'status'" resource-type="RULE" :resource-id="row.id" :status="effectiveStatus(row)">
            <el-tag :type="statusTagType(effectiveStatus(row))" size="small">{{ statusLabel(effectiveStatus(row)) }}</el-tag>
          </governance-resource-status>
          <span v-else-if="column.key === 'publishedVersion'">
            {{ publishedVersionLabel(row) }}
          </span>
          <span v-else>{{ ruleCellValue(row, column.key) }}</span>
        </template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情', '设计', '版本', '发布', contextProjectId ? '移出项目' : '删除'])" align="center" fixed="right">
        <template v-slot="{ row }">
          <div class="table-operation-group">
            <route-button
              link
              data-action="detail"
              size="small"
              type="primary"
              :to="detailLocation(row)"
              :navigate="() => handleDetail(row)"
              >详情</route-button
            >
            <route-button
              link
              data-action="inspect"
              size="small"
              type="info"
              data-testid="view-rule"
              :to="ruleDesignerLocation(row)"
              :navigate="() => handleView(row)"
              >设计</route-button
            >
            <governance-publish-action resource-type="RULE" :model-type="row.modelType" :resource-id="row.id" />
            <el-button
              v-permission="{ code: 'rule:delete', projectId: contextProjectId || row.projectId, scope: contextProjectId ? 'PROJECT' : row.scope }"
              link
              data-action="delete"
              size="small"
              type="danger"
              class="btn-delete"
              @click="handleDelete(row)"
              >{{ isProjectBinding(row) ? '移出项目' : '删除' }}</el-button
            >
          </div>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      style="margin-top: 16px; text-align: right"
      :current-page="queryParams.pageNum"
      :page-size="queryParams.pageSize"
      :total="total"
      layout="total,sizes,prev,pager,next"
      :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
      @current-change="
        (p) => {
          queryParams.pageNum = p
          loadData()
        }
      "
      @size-change="
        (s) => {
          queryParams.pageSize = s
          queryParams.pageNum = 1
          loadData()
        }
      "
    />

    <!-- 新建规则弹窗 -->
    <el-dialog
      title="新建规则"
      v-model="dialogVisible"
      width="500px"
      :close-on-click-modal="false"
      :show-close="!creating"
      :close-on-press-escape="!creating"
      :before-close="closeCreate"
    >
      <el-form
        ref="formRef"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="form"
        :disabled="creating"
        :rules="rules"
        label-width="100px"
        size="small"
      >
        <el-form-item label="作用范围" prop="scope">
          <el-select
            v-model="form.scope"
            placeholder="选择作用范围"
            style="width: 100%"
            @change="onRuleScopeChange"
          >
            <el-option label="🌐 全局（所有项目可用）" value="GLOBAL" />
            <el-option label="📁 项目级" value="PROJECT" />
          </el-select>
        </el-form-item>
        <el-form-item
          v-if="form.scope === 'PROJECT'"
          label="项目名称"
          prop="projectId"
        >
          <project-resource-select
            v-model="form.projectId"
            placeholder="搜索项目名称或编码"
            style="width: 100%"
            clearable
          />
        </el-form-item>
        <el-form-item label="规则编码" prop="ruleCode"
          ><el-input
            v-model="form.ruleCode"
            placeholder="英文标识，如 riskCheckRule"
        /></el-form-item>
        <el-form-item label="规则名称" prop="ruleName"
          ><el-input
            v-model="form.ruleName"
            placeholder="中文名称，如 风控规则"
        /></el-form-item>
        <el-form-item label="模型类型" prop="modelType">
          <el-select v-model="form.modelType" style="width: 100%">
            <el-option label="决策表" value="TABLE" />
            <el-option label="决策树" value="TREE" />
            <el-option label="决策流" value="FLOW" />
            <el-option label="规则集" value="RULE_SET" />
            <el-option label="交叉表" value="CROSS" />
            <el-option label="评分卡" value="SCORE" />
            <el-option label="复杂交叉表" value="CROSS_ADV" />
            <el-option label="复杂评分卡" value="SCORE_ADV" />
            <el-option label="QL脚本" value="SCRIPT" />
          </el-select>
          <rule-model-type-help :disabled="creating" v-model:model-type="form.modelType" />
        </el-form-item>
        <el-form-item label="描述"
          ><el-input
            v-model="form.description"
            type="textarea"
            :rows="3"
            placeholder="规则功能描述"
        /></el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="creating" @click="closeCreate()"
            >取消</el-button
          >
          <el-button v-permission="'rule:create'" size="small" :disabled="creating" @click="handleSubmit(false)"
            >仅创建</el-button
          >
          <el-button v-permission="'rule:create'" size="small" type="primary" :loading="creating" :disabled="creating" @click="handleSubmit(true)">创建并继续配置</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { reservedCodeRule } from '@/utils/reservedContentCode'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import { markRaw } from 'vue'
import { Search as ElIconSearch, Plus as ElIconPlus } from '@element-plus/icons-vue'
import {
  listDefinitions,
  listProjectDefinitions,
  createDefinition,
  deleteDefinition,
} from '@/api/definition'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import configurationDraftMixin from '@/mixins/configurationDraftMixin'
import {
  clearPageState,
  restorePageState,
  savePageState,
} from '@/utils/pageStateCache'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { projectPageStateKey, routeProjectId } from '@/utils/projectContext'
import { ruleDesignerLocation } from '@/utils/ruleDesignerNavigation'
import { removeProjectRuleBinding } from '@/utils/projectRuleBinding'
import RuleModelTypeHelp from '@/components/rule/RuleModelTypeHelp.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

const creationDraft = configurationDraftMixin(vm => ({ form: vm.dialogVisible ? vm.form : null }))

export default {
  mixins: [creationDraft],
  data() {
    return {
      loading: false,
      listError: '',
      loadRequestId: 0,
      tableData: [],
      total: 0,
      contextProjectId: null,
      ruleColumns: [
        { key: 'scope', label: '作用范围', minWidth: 90, align: 'center', required: true },
        { key: 'projectName', label: '项目名称', minWidth: 130 },
        { key: 'ruleCode', label: '规则编码', minWidth: 150 },
        { key: 'ruleName', label: '规则名称', minWidth: 140 },
        { key: 'modelType', label: '模型类型', minWidth: 90, align: 'center' },
        { key: 'status', label: '发布状态', minWidth: 160, align: 'center' },
        { key: 'currentVersion', label: '设计版本', minWidth: 80, align: 'center' },
        { key: 'publishedVersion', label: '发布版本', minWidth: 80, align: 'center' },
        { key: 'description', label: '描述', minWidth: 140 },
        { key: 'updateTime', label: '更新时间', minWidth: 160 },
      ],
      ruleColumnOrder: [
        'scope',
        'projectName',
        'ruleCode',
        'ruleName',
        'modelType',
        'status',
        'currentVersion',
        'publishedVersion',
        'description',
        'updateTime',
      ],
      queryParams: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        scope: '',
        projectCode: '',
        projectName: '',
        modelType: '',
        status: '',
        ruleCode: '',
        ruleName: '',
        publishedVersion: '',
      },
      dialogVisible: false,
      creating: false,
      form: {
        scope: '',
        projectId: null,
        ruleCode: '',
        ruleName: '',
        modelType: 'TABLE',
        description: '',
        status: 0,
      },
      rules: {
        scope: [
          { required: true, message: '请选择作用范围', trigger: 'change' },
        ],
        projectId: [{ required: true, message: '请选择项目', trigger: 'change' }],
        ruleCode: [
          reservedCodeRule,
          { required: true, whitespace: true, message: '请输入规则编码', trigger: 'blur' },
        ],
        ruleName: [
          { required: true, whitespace: true, message: '请输入规则名称', trigger: 'blur' },
        ],
        modelType: [
          { required: true, message: '请选择模型类型', trigger: 'change' },
        ],
      },
      ElIconSearch: markRaw(ElIconSearch),
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  computed: {
    visibleRuleColumns() {
      return this.ruleColumnOrder
        .map(key => this.ruleColumns.find(column => column.key === key))
        .filter(Boolean)
    },
  },
  name: 'RuleList',
  components: { GovernanceResourceStatus, GovernancePublishAction, GovernanceWorkspaceToolbar,
    ProjectResourceSelect,
    RemoteFilterSelect,
    ProjectFilterSelect,
    RuleModelTypeHelp,
    TableColumnSettings,
  },
  created() {
    this.contextProjectId = routeProjectId(
      this.$route,
      this.$store && this.$store.state.currentProject
    )
    this.restoreCachedState()
    if (this.contextProjectId) {
      this.queryParams.projectId = this.contextProjectId
    }
    this.loadData()
  },
  beforeUnmount() { this.loadRequestId++ },
  methods: {
    confirmConfigurationLeave() {
      if (this.creating && this.dialogVisible) {
        this.$message.warning('正在创建规则，请完成后再离开或刷新')
        return Promise.resolve(false)
      }
      return creationDraft.methods.confirmConfigurationLeave.call(this)
    },
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    restoreCachedState() {
      const state = restorePageState(projectPageStateKey('RuleList', this.contextProjectId))
      if (state.queryParams)
        this.queryParams = { ...this.queryParams, ...state.queryParams }
    },
    saveCachedState() {
      savePageState(projectPageStateKey('RuleList', this.contextProjectId), { queryParams: this.queryParams })
    },
    queryRules(overrides = {}) {
      const params = { ...this.queryParams, ...overrides }
      if (this.contextProjectId) {
        delete params.projectCode
        delete params.projectName
        delete params.projectId
        params.includeFields = false
      }
      for (const key of Object.keys(params)) {
        if (params[key] === '' || params[key] == null) delete params[key]
      }
      return this.contextProjectId
        ? listProjectDefinitions(this.contextProjectId, params)
        : listDefinitions(params)
    },
    fetchRuleCodeOptions({ query, pageNum, pageSize }) {
      return this.queryRules({ pageNum, pageSize, ruleCode: query || '' })
    },
    fetchRuleNameOptions({ query, pageNum, pageSize }) {
      return this.queryRules({ pageNum, pageSize, ruleName: query || '' })
    },
    async loadData() {
      const requestId = ++this.loadRequestId
      this.loading = true
      this.listError = ''
      try {
        this.saveCachedState()
        const res = await this.queryRules()
        if (requestId !== this.loadRequestId) return

        const records = Array.isArray(res.data) ? res.data : res.data?.records
        if (!Array.isArray(records)) throw new Error('规则列表数据不完整，请重新加载')
        this.tableData = records
        this.total = res.data.total ?? records.length
      } catch (e) {
        if (requestId !== this.loadRequestId) return
        this.listError = e?.message || '规则加载失败'
        this.tableData = []
        this.total = 0
      } finally {
        if (requestId === this.loadRequestId) this.loading = false
      }
    },
    handleQuery() {
      this.queryParams.pageNum = 1
      this.loadData()
    },
    resetQuery() {
      this.queryParams = {
        pageNum: 1,
        pageSize: this.queryParams.pageSize,
        scope: '',
        projectCode: '',
        projectName: '',
        modelType: '',
        status: '',
        ruleCode: '',
        ruleName: '',
        publishedVersion: '',
        ...(this.contextProjectId
          ? { projectId: this.contextProjectId }
          : {}),
      }
      clearPageState(projectPageStateKey('RuleList', this.contextProjectId))
      this.loadData()
    },
    ruleCellValue(row, key) {
      const value = row && row[key]
      return value === null || value === undefined || value === '' ? '—' : value
    },
    onRuleScopeChange(val) {
      if (val === 'GLOBAL') {
        this.form.projectId = null
      }
    },
    handleCreate() {
      if (this.creating || this.dialogVisible) return
      this.form = {
        scope: this.contextProjectId ? 'PROJECT' : '',
        projectId: this.contextProjectId,
        ruleCode: '',
        ruleName: '',
        modelType: 'TABLE',
        description: '',
        status: 0,
      }
      this.dialogVisible = true
      this.markConfigurationSaved()
      this.$nextTick(() => {
        if (this.$refs.formRef) this.$refs.formRef.clearValidate()
      })
    },
    async closeCreate(done) {
      if (this.creating || !(await this.confirmConfigurationLeave())) return
      this.dialogVisible = false
      this.markConfigurationSaved()
      if (typeof done === 'function') done()
    },
    async handleSubmit(continueEditing = false) {
      if (this.creating) return
      this.creating = true
      try {
        const valid = await new Promise(resolve => this.$refs.formRef.validate(resolve))
        if (!valid) return
        if (!this.form.scope) {
          this.$message.warning('请选择作用范围')
          return
        }
        if (this.form.scope === 'PROJECT' && !this.form.projectId) {
          this.$message.warning('请选择项目')
          return
        }
        const response = await createDefinition({ ...this.form })
        this.$message.success('创建成功')
        this.dialogVisible = false
        this.markConfigurationSaved()
        const refresh = this.loadData()
        const created = response && response.data
        if (continueEditing && created && created.id) {
          await this.$router.push({ ...ruleDesignerLocation({ ...this.form, id: created.id }),
            query: this.form.projectId ? { projectId: String(this.form.projectId) } : {} })
        } else if (continueEditing) {
          this.$message.warning('规则已创建，请从列表进入详情继续配置')
        }
        await refresh
      } catch (e) {
        if (!e || !e.requestErrorNotified) this.$message.error(this.dialogVisible ? ((e && e.message) || '创建失败，请重试') : '规则已创建，请从列表重新进入详情')
      } finally {
        this.creating = false
      }
    },
    ruleDesignerLocation,
    handleView(row) {
      const location = ruleDesignerLocation(row)
      if (!location) {
        this.$message.error(`规则模型类型 ${row.modelType || '-'} 暂无可用设计器`)
        return
      }
      this.$router.push(location)
    },
    detailLocation(row) { return '/rule/' + (row.definitionId || row.id) },
    handleDetail(row) { this.$router.push(this.detailLocation(row)) },
    isProjectBinding(row) {
      return Boolean(this.contextProjectId) && row.scope === 'GLOBAL'
    },
    handleDelete(row) {
      if (this.isProjectBinding(row)) return removeProjectRuleBinding(this, row, this.contextProjectId)
      const impact = row.scope === 'GLOBAL' ? '删除全局规则会影响所有引用该规则的项目。' : ''
      return this.$confirm(impact + '确定删除规则「' + row.ruleName + '」？未审批通过且从未发布的新增规则将直接删除，其他规则将生成删除审批草稿。', '确认', {
        type: 'warning',
      })
        .then(async () => {
          const response = await deleteDefinition(row.id)
          if (response.data?.deleted) {
            this.$message.success('规则已删除，无需审批')
            await this.loadData()
            return
          }
          this.$message.success('删除审批草稿已创建')
          if (response.data?.approvalRequestId) {
            this.$router.push(`/approval/${response.data.approvalRequestId}`)
          }
        })
        .catch(() => {})
    },
    fieldTagsLabel(val) {
      if (!val) return '—'
      try {
        const arr = JSON.parse(val)
        if (Array.isArray(arr) && arr.length) return arr.join(', ')
      } catch (_) {
        /* ignore */
      }
      return val || '—'
    },
    modelTypeLabel(type) {
      return (
        {
          TABLE: '决策表',
          TREE: '决策树',
          FLOW: '决策流',
          RULE_SET: '规则集',
          CROSS: '交叉表',
          SCORE: '评分卡',
          CROSS_ADV: '复杂交叉表',
          SCORE_ADV: '复杂评分卡',
          SCRIPT: 'QL脚本',
        }[type] || type
      )
    },
    statusLabel(status) {
      return { 0: '未发布', 1: '已发布', 2: '已下线' }[status] || status
    },
    statusTagType(status) {
      return { 0: 'info', 1: 'success', 2: 'warning' }[status] || 'info'
    },
    effectiveStatus(row) {
      if (row && row.status === 2) return 2
      if (
        row &&
        row.status === 1 &&
        row.publishedVersion !== null &&
        row.publishedVersion !== undefined
      )
        return 1
      return 0
    },
    isPublished(row) {
      return this.effectiveStatus(row) === 1
    },
    publishedVersionLabel(row) {
      return row &&
        row.publishedVersion !== null &&
        row.publishedVersion !== undefined
        ? row.publishedVersion
        : '-'
    },
  },
}
</script>

<style lang="scss" scoped>
.table-operation-group {
  display: flex;
  align-items: center;
  justify-content: center;
  white-space: nowrap;

  :deep(.el-button + .el-button) {
    margin-left: 4px;
  }
}
</style>
