<template>
  <div class="uiue-list-page" :class="{ 'management-list-page': activeProjectTab === 'rules' }">
    <div class="uiue-detail-header">
      <div class="uiue-detail-header__title">
        <el-button
          size="small"
          :icon="ElIconBack"
          class="uiue-detail-back"
          aria-label="返回"
          title="返回项目列表"
          @click="$router.push('/project')"
        />
        <h2 style="margin: 0">
          {{ project ? project.projectName : '加载中...' }}
        </h2>
      </div>
    </div>

    <el-tabs v-model="activeProjectTab" class="project-detail-tabs management-table-region">
      <el-tab-pane label="项目工作台" name="workbench">
        <project-workbench-overview
          :project-id="pid"
          :workbench="workbench"
          :loading="workbenchLoading"
          :error="workbenchError"
          @action="openWorkbenchAction"
        />
      </el-tab-pane>
      <el-tab-pane label="项目规则" name="rules" class="management-table-region">

    <dismissible-guidance guide-id="project.rules" label="项目规则说明">管理项目自有规则以及当前项目引用的全局规则。</dismissible-guidance>

    <!-- 筛选条件 -->
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form :inline="true" size="small" @keyup.enter="handleQuery">
        <el-form-item label="作用范围">
          <el-select v-model="qp.scope" clearable style="width: 120px">
            <el-option label="项目级" value="PROJECT" />
            <el-option label="全局" value="GLOBAL" />
          </el-select>
        </el-form-item>
        <el-form-item label="模型类型">
          <el-select v-model="qp.modelType" clearable style="width: 140px">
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
            v-model:value="qp.ruleCode"
            :fetch-options="fetchRuleCodeOptions"
            option-label-key="ruleCode"
            option-value-key="ruleCode"
            allow-free-input
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="规则名称">
          <remote-filter-select
            v-model:value="qp.ruleName"
            :fetch-options="fetchRuleNameOptions"
            option-label-key="ruleName"
            option-value-key="ruleName"
            allow-free-input
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="createTimeRange"
            type="daterange"
            range-separator="~"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            value-format="YYYY-MM-DD"
            style="width: 240px"
          />
        </el-form-item>
        <el-form-item label="更新时间">
          <el-date-picker
            v-model="updateTimeRange"
            type="daterange"
            range-separator="~"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            value-format="YYYY-MM-DD"
            style="width: 240px"
          />
        </el-form-item>
        <el-form-item
          ><el-button type="primary" @click="handleQuery">查询</el-button
          ><el-button @click="resetQuery">重置</el-button></el-form-item
        >
      </el-form>
      <!-- 操作按钮栏 -->
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <governance-workspace-toolbar resource-type="RULE" :project-id="$route.params.id" />
          <el-button
            v-permission="'rule:edit'"
            type="primary"
            size="small"
            :icon="ElIconPlus"
            @click="openAddRuleDialog"
            >关联全局规则</el-button
          >
          <el-button
            v-permission="'rule:create'"
            type="primary"
            size="small"
            :icon="ElIconDocumentAdd"
            @click="openCreateRule"
            >新建规则</el-button
          >
        </div>
      </div>
    </div>

    <!-- 规则列表 -->
    <el-alert v-if="listError" type="error" :closable="false" :title="listError">
      <el-button link @click="load">重新加载项目规则</el-button>
    </el-alert>
    <el-table class="management-table" show-overflow-tooltip
      :data="list"
      border
      size="small"
      :aria-busy="loading"
      style="width: 100%"
    >
      <el-table-column
        prop="ruleCode"
        label="规则编码"
        min-width="150"
        show-overflow-tooltip
      />
      <el-table-column
        prop="ruleName"
        label="规则名称"
        min-width="180"
        show-overflow-tooltip
      />
      <el-table-column
        prop="modelType"
        label="模型类型"
        min-width="90"
        align="center"
      >
        <template v-slot="{ row }"
          ><el-tag size="small">{{ mtl(row.modelType) }}</el-tag></template
        >
      </el-table-column>
      <el-table-column
        prop="scope"
        label="作用范围"
        min-width="90"
        align="center"
      >
        <template v-slot="{ row }">
          <el-tag
            :class="row.scope === 'GLOBAL' ? 'el-tag--scope-global' : 'el-tag--scope-project'"
            size="small"
          >
            {{ row.scope === 'GLOBAL' ? '全局' : '项目级' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="status" label="发布状态" min-width="160" align="center">
        <template v-slot="{ row }"
          ><governance-resource-status resource-type="RULE" :resource-id="row.definitionId || row.id" :status="row.status"><el-tag
            :type="{ 0: 'info', 1: 'success', 2: 'warning' }[row.status]"
            size="small"
            >{{ ['未发布', '已发布', '已下线'][row.status] }}</el-tag
          ></governance-resource-status></template
        >
      </el-table-column>
      <el-table-column
        prop="currentVersion"
        label="设计版本"
        min-width="80"
        align="center"
      />
      <el-table-column
        prop="publishedVersion"
        label="发布版本"
        min-width="80"
        align="center"
      />
      <el-table-column
        prop="createTime"
        label="创建时间"
        min-width="160"
        align="center"
      >
        <template v-slot="{ row }">{{
          row.createTime ? formatDateTime(row.createTime) : '-'
        }}</template>
      </el-table-column>
      <el-table-column
        prop="updateTime"
        label="修改时间"
        min-width="160"
        align="center"
      >
        <template v-slot="{ row }">{{
          row.updateTime ? formatDateTime(row.updateTime) : '-'
        }}</template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情', '查看', '版本', '发布', '移出项目', '删除'])" align="center" fixed="right">
        <template v-slot="{ row }">
          <div class="table-operation-group">
            <el-button
              link
              data-action="detail"
              size="small"
              type="primary"
              @click="detail(row)"
              >详情</el-button
            >
            <el-button
              link
              data-action="inspect"
              size="small"
              type="info"
              data-testid="view-rule"
              @click="viewRule(row)"
              >查看</el-button
            >
            <governance-publish-action resource-type="RULE" :resource-id="row.definitionId || row.id" />
            <el-button
              v-permission="{ code: 'rule:delete', projectId: pid, scope: 'PROJECT' }"
              link
              data-action="delete"
              size="small"
              type="danger"
              class="btn-delete"
              @click="del(row)"
              >{{ row.scope === 'GLOBAL' ? '移出项目' : '删除' }}</el-button
            >
          </div>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      style="margin-top: 16px; text-align: right"
      :current-page="qp.pageNum"
      :page-size="qp.pageSize"
      :total="total"
      layout="total,sizes,prev,pager,next"
      :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
      @current-change="
        (p) => {
          qp.pageNum = p
          load()
        }
      "
      @size-change="
        (s) => {
          qp.pageSize = s
          qp.pageNum = 1
          load()
        }
      "
    />
      </el-tab-pane>
    </el-tabs>

    <!-- 新建规则对话框 -->
    <el-dialog title="新建规则" v-model="dlgVis" width="500px" :close-on-click-modal="false" :show-close="!creating" :close-on-press-escape="!creating" :before-close="done => closeConfigurationDialog('dlgVis', done)">
      <el-form
        ref="f"
        :model="fm"
        :disabled="creating"
        :rules="{
          ruleCode: [reservedCodeRule, { required: true, whitespace: true, message: '请输入规则编码', trigger: 'blur' }],
          ruleName: [{ required: true, whitespace: true, message: '请输入规则名称', trigger: 'blur' }],
          modelType: [{ required: true, message: '请选择模型类型', trigger: 'change' }],
        }"
        label-width="100px"
        size="small"
      >
        <el-form-item label="规则编码" prop="ruleCode"
          ><el-input v-model="fm.ruleCode" placeholder="英文标识，如 riskCheckRule"
        /></el-form-item>
        <el-form-item label="规则名称" prop="ruleName"
          ><el-input v-model="fm.ruleName" placeholder="中文名称，如 风控规则"
        /></el-form-item>
        <el-form-item label="模型类型" prop="modelType">
          <el-select v-model="fm.modelType" style="width: 100%">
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
          <rule-model-type-help :disabled="creating" v-model:model-type="fm.modelType" />
        </el-form-item>
        <el-form-item label="描述"
          ><el-input v-model="fm.description" type="textarea" :rows="2"
        /></el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="creating" @click="closeConfigurationDialog('dlgVis')">取消</el-button
          ><el-button
            v-permission="'rule:create'"
            size="small"
            :disabled="creating"
            @click="submit(false)"
            >仅创建</el-button
          >
          <el-button v-permission="'rule:create'" size="small" type="primary" :loading="creating" :disabled="creating" @click="submit(true)">创建并继续配置</el-button>
        </div>
      </template>
    </el-dialog>

    <!-- 添加全局规则对话框 -->
    <el-dialog title="添加全局规则" v-model="addRuleDlgVis" width="800px">
      <div style="margin-bottom: 12px">
        <el-form :inline="true" size="small" @submit.prevent="queryGlobalRules">
          <el-form-item label="模型类型">
            <el-select
              v-model="globalQp.modelType"
              clearable
              style="width: 140px"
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
            <el-input
              v-model="globalQp.ruleCode"
              clearable
              style="width: 150px"
            />
          </el-form-item>
          <el-form-item label="规则名称">
            <el-input
              v-model="globalQp.ruleName"
              clearable
              style="width: 150px"
            />
          </el-form-item>
          <el-form-item
            ><el-button type="primary" size="small" native-type="submit"
              >查询</el-button
            ><el-button size="small" @click="resetGlobalQuery"
              >重置</el-button
            ></el-form-item
          >
        </el-form>
      </div>
      <el-alert v-if="globalError" type="error" :closable="false" :title="globalError">
        <el-button link @click="loadGlobalRules">重新加载全局规则</el-button>
      </el-alert>
      <el-table show-overflow-tooltip
        :data="globalRuleList"
        border
        size="small"
        :aria-busy="globalLoading"
        style="width: 100%"
        max-height="400"
      >
        <el-table-column
          prop="ruleCode"
          label="规则编码"
          min-width="150"
          show-overflow-tooltip
        />
        <el-table-column
          prop="ruleName"
          label="规则名称"
          min-width="180"
          show-overflow-tooltip
        />
        <el-table-column
          prop="modelType"
          label="模型类型"
          min-width="90"
          align="center"
        >
          <template v-slot="{ row }"
            ><el-tag size="small">{{ mtl(row.modelType) }}</el-tag></template
          >
        </el-table-column>
        <el-table-column
          prop="status"
          label="状态"
          min-width="160"
          align="center"
        >
          <template v-slot="{ row }"
            ><el-tag
              :type="{ 0: 'info', 1: 'success', 2: 'warning' }[row.status]"
              size="small"
              >{{ ['未发布', '已发布', '已下线'][row.status] }}</el-tag
            ></template
          >
        </el-table-column>
        <el-table-column fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['添加'])" align="center">
          <template v-slot="{ row }">
            <el-button
              v-permission="'rule:edit'"
              link
              size="small"
              type="success"
              :disabled="globalLoading"
              @click="addGlobalToProject(row)"
              >添加</el-button
            >
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        style="margin-top: 12px; text-align: right"
        :current-page="globalQp.pageNum"
        :page-size="globalQp.pageSize"
        :total="globalTotal"
        layout="total,sizes,prev,pager,next"
        :page-sizes="[10, 20, 30, 50]"
        @current-change="
          (p) => {
            globalQp.pageNum = p
            loadGlobalRules()
          }
        "
        @size-change="
          (s) => {
            globalQp.pageSize = s
            globalQp.pageNum = 1
            loadGlobalRules()
          }
        "
      />
    </el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { pageTabState } from '@/mixins/pageTabState'
import { reservedCodeRule } from '@/utils/reservedContentCode'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import workspaceTabTitleMixin from '@/mixins/workspaceTabTitleMixin'
import configurationDialogsMixin from '@/mixins/configurationDialogsMixin'
import { markRaw } from 'vue'
import {
  Back as ElIconBack,
  Plus as ElIconPlus,
  DocumentAdd as ElIconDocumentAdd,
} from '@element-plus/icons-vue'
import {
  createDefinition,
  listProjectDefinitions,
  createProjectBinding,
  deleteDefinition,
} from '@/api/definition'
import { getProject, getProjectWorkbench, retryRuleWarmup } from '@/api/project'
import request from '@/api/request'
import { restorePageState, savePageState } from '@/utils/pageStateCache'
import ProjectWorkbenchOverview from '@/components/ProjectWorkbenchOverview.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import { ruleDesignerLocation } from '@/utils/ruleDesignerNavigation'
import { removeProjectRuleBinding } from '@/utils/projectRuleBinding'
import RuleModelTypeHelp from '@/components/rule/RuleModelTypeHelp.vue'
import { canUseWorkbenchAction, workbenchActionRoute } from '@/utils/workbenchActions'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
export default {
  name: 'ProjectDetail',
  mixins: [pageTabState('activeProjectTab', ['workbench', 'rules']), workspaceTabTitleMixin(vm => vm.project?.projectName),
    configurationDialogsMixin([{ visible: 'dlgVis', draft: vm => vm.fm, busy: vm => vm.creating }])],
  components: { DismissibleGuidance, GovernanceWorkspaceToolbar, GovernancePublishAction, GovernanceResourceStatus, ProjectWorkbenchOverview, RuleModelTypeHelp, RemoteFilterSelect },
  data() {
    return {
      pid: null,
      project: null,
      activeProjectTab: 'workbench',
      workbench: null,
      workbenchLoading: false,
      workbenchError: '',
      workbenchRequestId: 0,
      loading: false,
      listError: '',
      listRequestId: 0,
      list: [],
      total: 0,
      qp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        scope: '',
        modelType: '',
        ruleCode: '',
        ruleName: '',
        createBeginTime: '',
        createEndTime: '',
        updateBeginTime: '',
        updateEndTime: '',
      },
      createTimeRange: null,
      updateTimeRange: null,
      dlgVis: false,
      creating: false,
      fm: { ruleCode: '', ruleName: '', modelType: '', description: '' },
      // 添加全局规则相关
      addRuleDlgVis: false,
      globalLoading: false,
      globalRequestId: 0,
      globalError: '',
      globalRuleList: [],
      globalTotal: 0,
      globalQp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        modelType: '',
        ruleCode: '',
        ruleName: '',
      },
      ElIconBack: markRaw(ElIconBack),
      ElIconPlus: markRaw(ElIconPlus),
      ElIconDocumentAdd: markRaw(ElIconDocumentAdd),
    }
  },
  created() {
    this.pid = this.$route.params.id
    this.restoreCachedState()
    this.loadProject()
    this.loadWorkbench()
    this.load()
  },
  computed: {
    reservedCodeRule() { return reservedCodeRule },
  },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    async loadProject() {
      try {
        const response = await getProject(this.pid)
        this.project = response.data
        if (this.project) {
          this.$store.commit('SET_CURRENT_PROJECT', this.project)
        }
      } catch (e) {
        this.$message.error(e.message || '加载项目信息失败')
      }
    },
    async loadWorkbench() {
      const requestId = ++this.workbenchRequestId
      this.workbenchLoading = true
      this.workbenchError = ''
      this.workbench = null
      try {
        const response = await getProjectWorkbench(this.pid)
        if (requestId !== this.workbenchRequestId) return
        this.workbench = response.data
      } catch (e) {
        if (requestId !== this.workbenchRequestId) return
        this.workbenchError = e.message || '请稍后重试'
      } finally {
        if (requestId === this.workbenchRequestId) this.workbenchLoading = false
      }
    },
    async openWorkbenchAction(item) {
      if (!item || !item.actionCode) return
      if (!canUseWorkbenchAction(item.actionCode, this.pid)) {
        this.$message.warning('当前账号没有对应模块的访问权限，请联系项目管理员')
        return
      }
      if (item.actionCode === 'REFRESH_WORKBENCH') {
        this.loadWorkbench()
        return
      }
      if (item.actionCode === 'CREATE_RULE') {
        this.activeProjectTab = 'rules'
        this.openCreateRule()
        return
      }
      const uncoveredId = this.workbench?.metrics?.firstUncoveredRuleId
      if (item.actionCode === 'CONFIGURE_TEST_CASES' && uncoveredId) {
        return this.$router.push({ name: 'RuleDetail', params: { id: String(uncoveredId) },
          query: { projectId: this.pid, focus: 'api-scenarios' } })
      }
      if (item.actionCode === 'RETRY_WARMUP') {
        try {
          await retryRuleWarmup()
          this.$message.success('规则预热已重新开始，请稍后刷新状态')
          await this.loadWorkbench()
        } catch (error) {
          this.$message.error(error.message || '规则预热重试失败')
        }
        return
      }
      const path = workbenchActionRoute(item.actionCode)
      if (!path) return
      this.$router.push({
        path,
        query: { projectId: this.pid, ...(item.actionCode === 'VIEW_LOGS' && item.traceId ? { traceId: item.traceId } : {}) },
      })
    },
    cacheKey() {
      return 'ProjectDetail:' + this.pid
    },
    restoreCachedState() {
      const state = restorePageState(this.cacheKey())
      if (state.qp) this.qp = { ...this.qp, ...state.qp }
      if (state.globalQp)
        this.globalQp = { ...this.globalQp, ...state.globalQp }
      if (state.createTimeRange) this.createTimeRange = state.createTimeRange
      if (state.updateTimeRange) this.updateTimeRange = state.updateTimeRange
    },
    saveCachedState() {
      savePageState(this.cacheKey(), {
        qp: this.qp,
        globalQp: this.globalQp,
        createTimeRange: this.createTimeRange,
        updateTimeRange: this.updateTimeRange,
      })
    },
    async load() {
      const requestId = ++this.listRequestId
      this.loading = true
      this.listError = ''
      try {
        // 处理时间范围参数
        if (this.createTimeRange && this.createTimeRange.length === 2) {
          this.qp.createBeginTime = this.createTimeRange[0]
          this.qp.createEndTime = this.createTimeRange[1]
        } else {
          this.qp.createBeginTime = ''
          this.qp.createEndTime = ''
        }
        if (this.updateTimeRange && this.updateTimeRange.length === 2) {
          this.qp.updateBeginTime = this.updateTimeRange[0]
          this.qp.updateEndTime = this.updateTimeRange[1]
        } else {
          this.qp.updateBeginTime = ''
          this.qp.updateEndTime = ''
        }
        this.saveCachedState()
        const r = await request({
          url: '/rule/definition/project-list/' + this.pid,
          method: 'get',
          params: { ...this.qp, includeFields: false },
        })
        if (requestId !== this.listRequestId) return
        this.list = r.data.records
        this.total = r.data.total
      } catch (error) {
        if (requestId !== this.listRequestId) return
        this.list = []
        this.total = 0
        this.listError = error.message || '项目规则加载失败'
      } finally {
        if (requestId === this.listRequestId) this.loading = false
      }
    },
    handleQuery() {
      this.qp.pageNum = 1
      this.load()
    },
    resetQuery() {
      this.qp = {
        pageNum: 1,
        pageSize: this.qp.pageSize,
        scope: '',
        modelType: '',
        ruleCode: '',
        ruleName: '',
        createBeginTime: '',
        createEndTime: '',
        updateBeginTime: '',
        updateEndTime: '',
      }
      this.createTimeRange = null
      this.updateTimeRange = null
      this.saveCachedState()
      this.load()
    },
    mtl(t) {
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
        }[t] || t
      )
    },
    formatDateTime(dateTime) {
      if (!dateTime) return ''
      const date = new Date(dateTime)
      const y = date.getFullYear()
      const m = String(date.getMonth() + 1).padStart(2, '0')
      const d = String(date.getDate()).padStart(2, '0')
      const h = String(date.getHours()).padStart(2, '0')
      const min = String(date.getMinutes()).padStart(2, '0')
      const s = String(date.getSeconds()).padStart(2, '0')
      return `${y}-${m}-${d} ${h}:${min}:${s}`
    },
    viewRule(r) {
      const location = ruleDesignerLocation(r)
      if (!location) {
        this.$message.error(`规则模型类型 ${r.modelType || '-'} 暂无可用设计器`)
        return
      }
      this.$router.push(location)
    },
    detail(r) {
      this.$router.push({
        name: 'RuleDetail',
        params: { id: r.definitionId || r.id },
      })
    },
    pub(r) {
      this.$router.push({
        name: 'RuleDetail',
        params: { id: r.id },
        query: { focus: 'lifecycle' },
      })
    },
    unpub(r) {
      this.$router.push({
        name: 'RuleDetail',
        params: { id: r.id },
        query: { focus: 'lifecycle', action: 'offline' },
      })
    },
    async del(r) {
      if (r.scope === 'GLOBAL') return removeProjectRuleBinding(this, r, this.pid)
      await this.$confirm(
        `确定删除项目规则“${r.ruleName}”吗？未审批通过且从未发布的新增规则将直接删除，其他规则将生成删除审批草稿。`
      )
      const response = await deleteDefinition(r.id)
      if (response.data?.deleted) {
        this.$message.success('规则已删除，无需审批')
        await this.load()
        return
      }
      this.$message.success('已生成规则删除审批草稿')
      if (response.data?.approvalRequestId) {
        this.$router.push('/approval/' + response.data.approvalRequestId)
      }
    },
    openCreateRule() {
      if (this.creating || this.dlgVis) return
      this.fm = { ruleCode: '', ruleName: '', modelType: 'TABLE', description: '' }
      this.dlgVis = true
      this.$nextTick(() => this.$refs.f?.clearValidate?.())
    },
    async submit(continueEditing = false) {
      if (this.creating) return
      this.creating = true
      try {
        const v = await new Promise(resolve => this.$refs.f.validate(resolve))
        if (!v) return
        const response = await createDefinition({ ...this.fm, projectId: this.pid })
        this.$message.success('创建成功')
        this.dlgVis = false
        const refresh = Promise.all([this.load(), this.loadWorkbench()])
        const created = response && response.data
        if (continueEditing && created && created.id) {
          await this.$router.push({ ...ruleDesignerLocation({ ...this.fm, id: created.id }),
            query: { projectId: String(this.pid) } })
        } else if (continueEditing) {
          this.$message.warning('规则已创建，请从项目规则列表进入详情继续配置')
        }
        await refresh
      } catch (e) {
        if (!e || !e.requestErrorNotified) this.$message.error(this.dlgVis ? ((e && e.message) || '创建失败，请重试') : '规则已创建，请从项目规则列表重新进入详情')
      } finally {
        this.creating = false
      }
    },
    fetchRuleCodeOptions({ query, pageNum, pageSize }) {
      return listProjectDefinitions(this.pid, { ...this.qp, includeFields: false, ruleCode: query, pageNum, pageSize })
    },
    fetchRuleNameOptions({ query, pageNum, pageSize }) {
      return listProjectDefinitions(this.pid, { ...this.qp, includeFields: false, ruleName: query, pageNum, pageSize })
    },
    // 打开添加全局规则对话框
    openAddRuleDialog() {
      this.addRuleDlgVis = true
      this.globalQp = {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        modelType: '',
        ruleCode: '',
        ruleName: '',
      }
      this.loadGlobalRules()
    },
    queryGlobalRules() {
      this.globalQp.pageNum = 1
      return this.loadGlobalRules()
    },
    async loadGlobalRules() {
      const requestId = ++this.globalRequestId
      this.globalLoading = true
      this.globalError = ''
      try {
        this.saveCachedState()
        const r = await request({
          url: '/rule/definition/global-list',
          method: 'get',
          params: { ...this.globalQp },
        })
        if (requestId !== this.globalRequestId) return
        this.globalRuleList = r.data.records || []
        this.globalTotal = r.data.total
      } catch (error) {
        if (requestId !== this.globalRequestId) return
        this.globalRuleList = []
        this.globalTotal = 0
        this.globalError = error?.message || '全局规则加载失败'
      } finally {
        if (requestId === this.globalRequestId) this.globalLoading = false
      }
    },
    resetGlobalQuery() {
      this.globalQp = {
        pageNum: 1,
        pageSize: this.globalQp.pageSize,
        modelType: '',
        ruleCode: '',
        ruleName: '',
      }
      this.saveCachedState()
      this.loadGlobalRules()
    },
    // 将全局规则添加到项目
    async addGlobalToProject(rule) {
      try {
        const response = await createProjectBinding(rule.id, this.pid)
        this.$message.success('已生成加入项目审批草稿')
        if (response.data && response.data.id) {
          this.$router.push('/approval/' + response.data.id)
        }
      } catch (e) {
        this.$message.error(e.message || '添加失败')
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.project-detail-tabs {
  :deep(.el-tabs__content) {
    overflow: visible;
  }
}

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
