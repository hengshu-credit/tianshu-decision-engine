<template>
  <div class="uiue-list-page management-list-page">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form v-if="canViewProjects" :inline="true" size="small" @keyup.enter="handleQuery">
        <el-form-item label="项目编码">
          <project-filter-select
            v-model:value="qp.projectCode"
            field="projectCode"
            placeholder="输入筛选"
            style="width: 160px"
          />
        </el-form-item>
        <el-form-item label="项目名称">
          <project-filter-select
            v-model:value="qp.projectName"
            field="projectName"
            placeholder="输入筛选"
            style="width: 160px"
          />
        </el-form-item>
        <el-form-item label="启用状态">
          <el-select
            v-model="qp.status"
            clearable
            filterable
            placeholder="全部"
            style="width: 100px"
            @change="handleQuery"
          >
            <el-option label="启用" :value="1" />
            <el-option label="停用" :value="0" />
          </el-select>
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="createTimeRange"
            type="daterange"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            value-format="YYYY-MM-DD"
            style="width: 240px"
            @change="onCreateTimeChange"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="handleQuery">查询</el-button>
          <el-button @click="resetQuery">重置</el-button>
        </el-form-item>
      </el-form>
      <div class="uiue-btn-bar">
        <div class="btn-right">
          <table-column-settings
            v-if="canViewProjects"
            v-model="projectColumnOrder"
            :columns="projectColumns"
            storage-key="tianshu:table-columns:project-list"
          />
          <governance-workspace-toolbar v-if="canViewProjects" resource-type="PROJECT" />
          <institution-auth-action />
          <el-button
            v-if="canViewProjects && canCreateProject"
            v-permission="'project:create'"
            type="primary"
            size="small"
            :icon="ElIconPlus"
            @click="handleCreate"
            >新建项目</el-button
          >
        </div>
      </div>
    </div>
    <el-table v-if="canViewProjects" class="management-table" show-overflow-tooltip
      :data="tableData"
      border
      size="small"
      :aria-busy="loading"
      style="width: 100%"
    >
      <el-table-column
        v-for="column in visibleProjectColumns"
        :key="column.key"
        :prop="column.key"
        :label="column.label"
        :min-width="column.minWidth"
        :align="column.align"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <governance-resource-status v-if="column.key === 'status'" resource-type="PROJECT" :resource-id="row.id" :status="row.status"><el-tag

            :type="row.status === 1 ? 'success' : 'info'"
            size="small"
          >
            {{ row.status === 1 ? '启用' : '停用' }}
          </el-tag></governance-resource-status>
          <span v-else>{{ projectCellValue(row, column.key) }}</span>
        </template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作" :width="operationColumnWidth(['进入', '编辑', '版本', '发布', '鉴权', 'API', '删除'])" align="center" fixed="right">
        <template v-slot="{ row }">
          <div class="table-operation-group project-action-links">
            <route-button
              link
              data-action="detail"
              size="small"
              type="success"
              :to="'/project/' + row.id"
              >进入</route-button
            >
            <el-button v-permission="{ code: 'project:edit', projectId: row.id, scope: 'PROJECT' }" link data-action="edit" size="small" type="primary" @click="editWorkspace('PROJECT', row, handleEdit)"
              >编辑</el-button
            >
            <governance-publish-action resource-type="PROJECT" :resource-id="row.id" />
            <el-button v-permission="{ code: 'project-auth:view', projectId: row.id, scope: 'PROJECT' }" link data-action="configure" size="small" type="warning" @click="handleAuth(row)"
              >鉴权</el-button
            >
            <el-button link data-action="docs" size="small" type="info" @click="handleExportDoc(row)"
              >API</el-button
            >
            <el-button
              v-permission="{ code: 'project:delete', projectId: row.id, scope: 'PROJECT' }"
              link
              data-action="delete"
              size="small"
              type="danger"
              class="btn-delete"
              @click="handleDelete(row)"
              >删除</el-button
            >
          </div>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      v-if="canViewProjects"
      style="margin-top: 16px; text-align: right"
      :current-page="qp.pageNum"
      :page-size="qp.pageSize"
      :total="total"
      layout="total,sizes,prev,pager,next"
      :page-sizes="[10, 20, 30, 50, 100, 200, 500]"
      @current-change="
        (p) => {
          qp.pageNum = p
          loadData()
        }
      "
      @size-change="
        (s) => {
          qp.pageSize = s
          qp.pageNum = 1
          loadData()
        }
      "
    />
    <el-dialog
      :title="form.id ? '编辑项目' : '新建项目'"
      v-model="dialogVisible"
      width="500px"
      :close-on-click-modal="false"
      :close-on-press-escape="!submitting"
      :show-close="!submitting"
      :before-close="done => closeConfigurationDialog('dialogVisible', done)"
    >
      <el-form
        ref="form"
        class="configuration-form"
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        :model="form"
        :rules="rules"
        :disabled="submitting"
        label-width="100px"
        size="small"
      >
        <el-form-item label="项目编码" prop="projectCode"
          ><el-input v-model="form.projectCode" placeholder="如 retail_credit" :disabled="!!form.id && !repairProjectCode"
        /></el-form-item>
        <el-form-item label="项目名称" prop="projectName"
          ><el-input v-model="form.projectName" placeholder="如 零售信贷"
        /></el-form-item>
        <el-form-item label="描述"
          ><el-input v-model="form.description" type="textarea" :rows="3" placeholder="选填，说明项目用途和适用场景"
        /></el-form-item>
        <el-form-item label="状态"
          ><el-switch
            v-model="form.status"
            :active-value="1"
            :inactive-value="0"
            active-text="启用"
            inactive-text="停用"
        /></el-form-item>
      </el-form>
      <template v-slot:footer>
        <div>
          <el-button size="small" :disabled="submitting" @click="closeConfigurationDialog('dialogVisible')"
            >取消</el-button
          >
          <el-button v-permission="(form.id ? 'project:edit' : 'project:create')" size="small" type="primary" :loading="submitting" :disabled="submitting" @click="handleSubmit"
            >确定</el-button
          >
        </div>
      </template>
    </el-dialog>
    <project-auth-dialog
      v-model:visible="authDialogVisible"
      :project="currentAuthProject"
    />
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { reservedCodeRule, reservedCodeError } from '@/utils/reservedContentCode'
import configurationDialogsMixin from '@/mixins/configurationDialogsMixin'
import { DEFAULT_BRAND, loadSystemBrand } from '@/system/systemBrand'
import { getCurrentUser, hasPermission } from '@/security/permissionState'
import { PLATFORM_SUCCESS_CODE } from '@/utils/platformResponse'

import GovernancePublishAction from '@/components/GovernancePublishAction.vue'
import GovernanceWorkspaceToolbar from '@/components/GovernanceWorkspaceToolbar.vue'
import GovernanceResourceStatus from '@/components/GovernanceResourceStatus.vue'
import governanceWorkspaceMixin from '@/mixins/governanceWorkspaceMixin'
import { completeResourceChange } from '@/utils/governanceWorkspace'
import { markRaw } from 'vue'
import { Plus as ElIconPlus } from '@element-plus/icons-vue'
import {
  listProjects,
  createProject,
  updateProject,
  deleteProject,
  exportApiDoc,
} from '@/api/project'
import {
  clearPageState,
  restorePageState,
  savePageState,
} from '@/utils/pageStateCache'
import { generateApiDocHtml } from '@/utils/apiDoc'
import { loadApiDocFont } from '@/utils/apiDoc/font'
import { readLocalTheme } from '@/theme/themeRuntime'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { operationColumnWidth as getOperationColumnWidth } from '@/utils/operationColumnWidth'
import ProjectAuthDialog from './ProjectAuthDialog.vue'
import InstitutionAuthAction from '@/components/InstitutionAuthAction.vue'
export default {
  mixins: [governanceWorkspaceMixin, configurationDialogsMixin([{ visible: 'dialogVisible', draft: vm => vm.form, busy: vm => vm.submitting }])],
  data() {
    return {
      repairProjectCode: false,
      loading: false,
      tableData: [],
      total: 0,
      qp: {
        pageNum: 1,
        pageSize: DEFAULT_TABLE_PAGE_SIZE,
        projectCode: '',
        projectName: '',
        status: '',
        createBeginTime: '',
        createEndTime: '',
      },
      createTimeRange: [],
      allProjectCodes: [],
      allProjectNames: [],
      filteredProjectCodes: [],
      filteredProjectNames: [],
      projectColumns: [
        { key: 'projectCode', label: '项目编码', minWidth: 140, required: true },
        { key: 'projectName', label: '项目名称', minWidth: 180 },
        { key: 'description', label: '描述', minWidth: 200 },
        { key: 'status', label: '发布状态', minWidth: 160, align: 'center' },
        { key: 'createTime', label: '创建时间', minWidth: 160 },
      ],
      projectColumnOrder: [
        'projectCode',
        'projectName',
        'description',
        'status',
        'createTime',
      ],
      dialogVisible: false,
      submitting: false,
      authDialogVisible: false,
      currentAuthProject: {},
      form: {
        id: null,
        projectCode: '',
        projectName: '',
        description: '',
        status: 1,
      },
      rules: {
        projectCode: [
          reservedCodeRule,
          { required: true, message: '请输入项目编码', trigger: 'blur' },
        ],
        projectName: [
          { required: true, message: '请输入项目名称', trigger: 'blur' },
        ],
      },
      ElIconPlus: markRaw(ElIconPlus),
    }
  },
  computed: {
    canViewProjects() { return hasPermission('project:view') },
    canCreateProject() {
      const user = getCurrentUser()
      return !user || (user.projectAccessMode !== 'SELECTED' && user.defaultPermissions.includes('project:create'))
    },
    visibleProjectColumns() {
      return this.projectColumnOrder
        .map(key => this.projectColumns.find(column => column.key === key))
        .filter(Boolean)
    },
  },
  name: 'ProjectList',
  components: { GovernancePublishAction, GovernanceWorkspaceToolbar,
    GovernanceResourceStatus, ProjectFilterSelect, ProjectAuthDialog, TableColumnSettings, InstitutionAuthAction },
  created() {
    this.restoreCachedState()
    if (this.canViewProjects) this.loadData()
  },
  methods: {
    operationColumnWidth(labels) {
      return getOperationColumnWidth(labels)
    },
    restoreCachedState() {
      const state = restorePageState('ProjectList')
      if (state.qp) this.qp = { ...this.qp, ...state.qp }
      if (state.createTimeRange) this.createTimeRange = state.createTimeRange
    },
    saveCachedState() {
      savePageState('ProjectList', {
        qp: this.qp,
        createTimeRange: this.createTimeRange,
      })
    },
    async loadData() {
      this.loading = true
      try {
        this.saveCachedState()
        const params = { ...this.qp }
        if (!params.projectCode) delete params.projectCode
        if (!params.projectName) delete params.projectName
        if (!params.status && params.status !== 0) delete params.status
        if (!params.createBeginTime) delete params.createBeginTime
        if (!params.createEndTime) delete params.createEndTime
        const res = await listProjects(params)
        this.tableData = res.data.records || []
        this.total = res.data.total || 0
        const codeSet = new Set(),
          nameSet = new Set()
        this.tableData.forEach((r) => {
          if (r.projectCode) codeSet.add(r.projectCode)
          if (r.projectName) nameSet.add(r.projectName)
        })
        this.allProjectCodes = Array.from(codeSet)
        this.allProjectNames = Array.from(nameSet)
        this.filteredProjectCodes = this.allProjectCodes.slice(0, 20)
        this.filteredProjectNames = this.allProjectNames.slice(0, 20)
      } finally {
        this.loading = false
      }
    },
    queryProjectCode(query) {
      const q = (query || '').toLowerCase()
      this.filteredProjectCodes = q
        ? this.allProjectCodes
            .filter((v) => v && v.toLowerCase().includes(q))
            .slice(0, 20)
        : this.allProjectCodes.slice(0, 20)
    },
    queryProjectName(query) {
      const q = (query || '').toLowerCase()
      this.filteredProjectNames = q
        ? this.allProjectNames
            .filter((v) => v && v.toLowerCase().includes(q))
            .slice(0, 20)
        : this.allProjectNames.slice(0, 20)
    },
    handleQuery() {
      this.qp.pageNum = 1
      this.loadData()
    },
    resetQuery() {
      this.qp = {
        pageNum: 1,
        pageSize: this.qp.pageSize,
        projectCode: '',
        projectName: '',
        status: '',
        createBeginTime: '',
        createEndTime: '',
      }
      this.createTimeRange = []
      clearPageState('ProjectList')
      this.handleQuery()
    },
    projectCellValue(row, key) {
      const value = row && row[key]
      return value === null || value === undefined || value === '' ? '—' : value
    },
    onCreateTimeChange(val) {
      this.qp.createBeginTime = val ? val[0] : ''
      this.qp.createEndTime = val ? val[1] : ''
      this.saveCachedState()
    },
    handleCreate() {
      this.form = {
        id: null,
        projectCode: '',
        projectName: '',
        description: '',
        status: 1,
      }
      this.dialogVisible = true
    },
    handleEdit(row) {
      this.repairProjectCode = Boolean(reservedCodeError(row.projectCode))
      this.form = { ...row }
      this.dialogVisible = true
    },
    async handleSubmit() {
      if (this.submitting) return
      if (this.finishUnchangedEdit('dialogVisible', this.form.id)) return
      this.submitting = true
      try {
        const valid = await new Promise(resolve => this.$refs.form.validate(resolve))
        if (!valid) return
        if (this.form.id) {
          const res = await updateProject(this.form)
          this.dialogVisible = false
          await completeResourceChange(this, res, () => this.loadData())
        } else {
          const res = await createProject(this.form)
          if (res.code === PLATFORM_SUCCESS_CODE && res.data) {
            this.dialogVisible = false
            await completeResourceChange(this, res, () => this.loadData())
          }
        }
      } finally {
        this.submitting = false
      }
    },
    handleDelete(row) {
      this.$confirm('确定删除项目「' + row.projectName + '」?', '确认', {
        type: 'warning',
      })
        .then(async () => {
          const res = await deleteProject(row.id)
          await completeResourceChange(this, res, () => this.loadData())
        })
        .catch(() => {})
    },
    handleAuth(row) {
      this.currentAuthProject = row
      this.authDialogVisible = true
    },
    async loadApiDocLogo(logoUrl) {
      if (/^https?:\/\//.test(logoUrl)) return logoUrl
      if (logoUrl.startsWith('/api/auth/console/brand/assets/')) {
        const image = await fetch(logoUrl)
        if (!image.ok) throw new Error('加载系统 Logo 失败')
        const blob = await image.blob()
        return new Promise((resolve, reject) => { const reader = new FileReader(); reader.onload = () => resolve(reader.result); reader.onerror = reject; reader.readAsDataURL(blob) })
      }
      if (logoUrl !== DEFAULT_BRAND.logoUrl && logoUrl.startsWith('/')) return new URL(logoUrl, window.location.origin).href
      const response = await fetch(`${import.meta.env.BASE_URL || './'}images/hengshucredit_animated.svg`)
      if (!response.ok) throw new Error('加载 hengshucredit Logo 失败')
      return response.text()
    },
    getApiDocTheme() {
      return readLocalTheme(
        typeof window !== 'undefined' ? window.localStorage : null
      )
    },
    async handleExportDoc(row) {
      let objectUrl = ''
      try {
        const [res, brand] = await Promise.all([exportApiDoc(row.id), loadSystemBrand(true)])
        if (res.code === PLATFORM_SUCCESS_CODE && res.data) {
          const doc = res.data
          const { systemName, subtitle, logoUrl, font: savedFont } = brand
          const [logoSvg, font] = await Promise.all([this.loadApiDocLogo(logoUrl), loadApiDocFont(savedFont)])
          const html = generateApiDocHtml(doc, {
            logoSvg, font,
            brand: { systemName, subtitle },
            theme: this.getApiDocTheme(),
          })
          const blob = new Blob([html], { type: 'text/html;charset=utf-8' })
          objectUrl = URL.createObjectURL(blob)
          const a = document.createElement('a')
          a.href = objectUrl
          a.download = `${doc.project.projectCode}-API文档.html`
          document.body.appendChild(a)
          a.click()
          document.body.removeChild(a)
          if (savedFont?.source === 'UPLOAD' && !font.uploadedData) this.$message.warning('当前上传字体暂时无法读取，文档已使用内嵌的天枢默认字体。')
        }
      } catch (e) {
        this.$message.error('导出文档失败')
      } finally {
        if (objectUrl) URL.revokeObjectURL(objectUrl)
      }
    },
  },
}
</script>

<style lang="scss" scoped>
.project-action-links {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
  white-space: nowrap;

  :deep(.el-button + .el-button) {
    margin-left: 0;
  }
}
</style>
