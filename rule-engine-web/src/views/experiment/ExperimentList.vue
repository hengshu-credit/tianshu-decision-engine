<template>
  <div class="uiue-list-page experiment-page uiue-compact-workbench management-list-page">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form :inline="true" size="small" @keyup.enter="handleQuery">
        <el-form-item label="项目编码">
          <project-filter-select
            v-model:value="query.projectCode"
            field="projectCode"
            placeholder="输入项目编码"
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="项目名称">
          <project-filter-select
            v-model:value="query.projectName"
            field="projectName"
            placeholder="输入项目名称"
            style="width: 150px"
          />
        </el-form-item>
        <el-form-item label="状态">
          <el-select
            v-model="query.status"
            clearable
            placeholder="全部"
            style="width: 110px"
          >
            <el-option label="启用" :value="1" />
            <el-option label="停用" :value="0" />
          </el-select>
        </el-form-item>
        <el-form-item label="关键字">
          <remote-filter-select
            v-model:value="query.keyword"
            :fetch-options="fetchKeywordOptions"
            :option-fields="['experimentCode', 'experimentName']"
            allow-free-input
            placeholder="编码或名称"
            style="width: 180px"
          />
        </el-form-item>
        <el-form-item style="grid-column: 1 / -1">
          <el-button type="primary" @click="handleQuery">查询</el-button>
          <el-button @click="resetQuery">重置</el-button>
          <page-help>
            <guidance-group guide-id="experiment.intro" label="分流实验说明" :items="experimentGuidance" />
          </page-help>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings v-model="tableColumnOrders.experimentColumns" :columns="experimentColumns" storage-key="tianshu:table-columns:experiment-list" />
          <governance-workspace-toolbar resource-type="EXPERIMENT" />
          <route-button
            v-permission="'experiment:create'"
            size="small"
            type="primary"
            :icon="ElIconPlus"
            :to="createLocation()" :navigate="handleCreate"
            >新建实验</route-button
          >
        </div>
      </div>
    </div>

    <el-table class="management-table" show-overflow-tooltip :data="experiments" border size="small" :aria-busy="loading">
      <template v-for="columnKey in (tableColumnOrders.experimentColumns || experimentColumns.map(column => column.key))" :key="columnKey">
      <el-table-column v-if="columnKey === 'experimentCode'"
        prop="experimentCode"
        label="实验编码"
        min-width="150"
        show-overflow-tooltip
      />
      <el-table-column v-if="columnKey === 'experimentName'"
        prop="experimentName"
        label="实验名称"
        min-width="160"
        show-overflow-tooltip
      />
      <el-table-column v-if="columnKey === 'projectCode'"
        prop="projectCode"
        label="项目编码"
        min-width="120"
        show-overflow-tooltip
      >
        <template #default="{ row }">{{ row.projectCode || (row.projectId > 0 ? '项目 #' + row.projectId : '全局') }}</template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'champion'" label="冠军挑战" width="110" align="center">
        <template v-slot="{ row }">{{
          routeModeLabel(row.routingMode)
        }}</template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'testRouting'" label="测试分流" width="110" align="center">
        <template v-slot="{ row }">{{
          routeModeLabel(row.testRoutingMode || 'CONDITION')
        }}</template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'production'" label="生产组" min-width="190">
        <template v-slot="{ row }">
          <el-tag
            v-for="g in productionGroups(row)"
            :key="g.groupCode"
            size="small"
            :type="g.groupType === 'CHAMPION' ? 'success' : 'warning'"
            class="group-tag"
          >
            {{ g.groupName || g.groupCode
            }}<span v-if="row.routingMode === 'RATIO'">
              {{ g.trafficRatio || 0 }}%</span
            >
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'test'" label="测试组" min-width="160">
        <template v-slot="{ row }">
          <el-tag
            v-for="g in testGroups(row)"
            :key="g.groupCode"
            size="small"
            type="info"
            class="group-tag"
          >
            {{ g.groupName || g.groupCode
            }}<span v-if="(row.testRoutingMode || 'CONDITION') === 'RATIO'">
              {{ g.trafficRatio || 0 }}%</span
            >
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column v-if="columnKey === 'status'" label="状态" width="160" align="center">
        <template v-slot="{ row }">
          <governance-resource-status resource-type="EXPERIMENT" :resource-id="row.id" :status="row.status"><el-tag size="small" :type="row.status === 1 ? 'success' : 'info'">{{
            row.status === 1 ? '启用' : '停用'
          }}</el-tag></governance-resource-status>
        </template>
      </el-table-column>
      </template>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['详情', '验证执行', '版本', '发布', '删除'])" align="center" fixed="right">
        <template v-slot="{ row }">
          <route-button
            v-permission="{ code: 'experiment:edit', projectId: row.projectId, scope: row.scope }"
            link
            data-action="detail"
            size="small"
            type="primary"
            :to="'/experiment/detail/' + row.id"
            >详情</route-button
          >
          <el-button
            v-permission="{ allOf: ['experiment:edit', 'rule:view'], projectId: row.projectId, scope: row.scope }"
            link
            data-action="execute"
            size="small"
            type="success"
            @click="handleTest(row)"
            >验证执行</el-button
          >
          <governance-publish-action resource-type="EXPERIMENT" :resource-id="row.id" />
          <el-button v-permission="{ code: 'experiment:delete', projectId: row.projectId, scope: row.scope }"
            link
            data-action="delete"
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
      :page-sizes="[10, 20, 30, 50, 100]"
      @current-change="
        (p) => {
          query.pageNum = p
          loadExperiments()
        }
      "
      @size-change="
        (s) => {
          query.pageSize = s
          query.pageNum = 1
          loadExperiments()
        }
      "
    />
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import PageHelp from '@/components/common/PageHelp.vue'
import GuidanceGroup from '@/components/common/GuidanceGroup.vue'
import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import { markRaw } from 'vue'
import { Plus as ElIconPlus } from '@element-plus/icons-vue'

import { deleteExperiment, listExperiments } from '@/api/experiment'
import { experimentTestLocation } from './experimentTestLocation'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import RemoteFilterSelect from '@/components/RemoteFilterSelect.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { routeProjectId } from '@/utils/projectContext'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'

export default {
  data() {
    return {
      experimentGuidance: [
        { key: 'overview', label: '分流实验说明', detail: '配置冠军挑战和测试组空跑，执行结果会返回实验标签并写入实验明细日志。' },
        { key: 'traffic', label: '生产分流与空跑', detail: '冠军组和挑战组参与生产分流；测试组在生产组执行后空跑，可按条件命中、互斥执行，并可控制是否调用 API 外数。' },
      ],
      tableColumnOrders: { experimentColumns: null },
      experimentColumns: [
        { key: 'experimentCode', label: '实验编码' },
        { key: 'experimentName', label: '实验名称' },
        { key: 'projectCode', label: '项目编码' },
        { key: 'champion', label: '冠军挑战' },
        { key: 'testRouting', label: '测试分流' },
        { key: 'production', label: '生产组' },
        { key: 'test', label: '测试组' },
        { key: 'status', label: '状态' },
      ],
      loading: false,
      experiments: [],
      total: 0,
      contextProjectId: null,
      query: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        projectId: '',
        projectCode: '',
        projectName: '',
        status: '',
        keyword: '',
      },
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  name: 'ExperimentList',
  components: { PageHelp, GuidanceGroup, GovernancePublishAction, GovernanceWorkspaceToolbar,
    GovernanceResourceStatus,
    TableColumnSettings,
    ProjectFilterSelect,
    RemoteFilterSelect,
  },
  created() {
    this.contextProjectId = routeProjectId(
      this.$route,
      this.$store && this.$store.state.currentProject
    )
    if (this.contextProjectId) this.query.projectId = this.contextProjectId
    this.loadExperiments()
  },
  methods: {
    operationColumnWidth(labels) { return getOperationColumnWidth(labels) },
    async loadExperiments() {
      this.loading = true
      try {
        const res = await listExperiments(this.cleanParams({ ...this.query }))
        this.experiments = (res.data && res.data.records) || []
        this.total = (res.data && res.data.total) || 0
      } finally {
        this.loading = false
      }
    },
    fetchKeywordOptions({ query, pageNum, pageSize }) {
      return listExperiments(this.cleanParams({
        ...this.query,
        keyword: query,
        pageNum,
        pageSize,
      }))
    },
    handleQuery() {
      this.query.pageNum = 1
      this.loadExperiments()
    },
    resetQuery() {
      this.query = {
        pageNum: 1,
        pageSize: this.query.pageSize,
        projectId: this.contextProjectId || '',
        projectCode: '',
        projectName: '',
        status: '',
        keyword: '',
      }
      this.loadExperiments()
    },
    createLocation() {
      return {
        path: '/experiment/new',
        query: this.contextProjectId
          ? { projectId: this.contextProjectId }
          : {},
      }
    },
    handleCreate() { this.$router.push(this.createLocation()) },
    async handleDelete(row) {
      await this.$confirm('确定删除实验 ' + row.experimentName + '？', '确认', {
        type: 'warning',
      })
      const response = await deleteExperiment(row.id)
      await completeResourceChange(this, response, () => this.loadExperiments())
    },
    handleTest(row, versionSelection) {
      return this.$router.push(experimentTestLocation(row, versionSelection?.versionMode === 'FIXED' ? versionSelection.versionId : null))
    },
    productionGroups(row) {
      return (row.groups || []).filter(
        (g) => g.groupType === 'CHAMPION' || g.groupType === 'CHALLENGER'
      )
    },
    testGroups(row) {
      return (row.groups || []).filter((g) => g.groupType === 'TEST')
    },
    routeModeLabel(mode) {
      return mode === 'RATIO' ? '随机分流' : '条件分流'
    },
    cleanParams(params) {
      Object.keys(params).forEach((k) => {
        if (params[k] === '' || params[k] === null || params[k] === undefined)
          delete params[k]
      })
      return params
    },
  },
}
</script>

<style lang="scss" scoped>
.experiment-page {
  .uiue-filter-toolbar .page-help { margin-inline-start: 8px; }

  .group-tag {
    margin-right: 4px;
    margin-bottom: 4px;
  }

  .section-title {
    margin: 16px 0 8px;
    font-size: 14px;
    font-weight: 700;
    color: var(--tianshu-text-primary);
  }

  .group-table {
    margin-bottom: 8px;
  }

  .table-actions {
    display: flex;
    gap: 8px;
    margin-bottom: 8px;
  }

  .fallback-cell {
    min-height: 34px;
    display: flex;
    align-items: center;
    padding: 0 10px;
    color: var(--tianshu-text-secondary);
    background: var(--tianshu-bg-muted);
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
  }

  :deep(.group-table .cg) {
    padding: 8px;
    border: 1px solid var(--tianshu-border-subtle);
    border-radius: 4px;
    background: var(--tianshu-bg-surface);
  }

}
</style>
