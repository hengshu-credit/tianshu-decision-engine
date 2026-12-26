<template>
  <div class="uiue-list-page management-list-page sftp-log-page">
    <page-help tabs>
      <dismissible-guidance guide-id="sftp-log.intro" label="SFTP 查询日志提示" heading="SFTP 查询日志">
        记录变量或规则触发的 SFTP 文件读取、远端地址和 trace_id。预览会重新从对应数据源读取文件，页面不会保存文件副本。
      </dismissible-guidance>
    </page-help>
    <sftp-tabs active="logs" />
    <div class="uiue-search-container uiue-filter-toolbar"><el-form :inline="true" size="small" @keyup.enter="handleQuery"><el-form-item label="项目编码"><project-filter-select v-model:value="query.projectCode" field="projectCode" placeholder="项目编码" style="width: 150px" /></el-form-item><el-form-item label="Trace ID"><el-input v-model="query.traceId" clearable placeholder="规则或模块 trace_id" style="width: 230px" /></el-form-item><el-form-item label="结果"><el-select v-model="query.success" clearable placeholder="全部" style="width: 100px"><el-option label="成功" :value="1" /><el-option label="失败" :value="0" /></el-select></el-form-item><el-form-item><el-button type="primary" @click="handleQuery">查询</el-button><el-button @click="reset">重置</el-button></el-form-item></el-form><div class="uiue-btn-bar"><div class="btn-right"><table-column-settings v-model="logColumnOrder" :columns="logColumns" storage-key="tianshu:table-columns:sftp-logs" /><el-button size="small" @click="load">刷新</el-button></div></div></div>
    <el-alert v-if="loadError" type="error" :closable="false" show-icon :title="loadError"><el-button link type="primary" :disabled="loading" @click="load">重新加载</el-button></el-alert>
    <el-table class="management-table" :data="rows" border size="small" :aria-busy="loading" show-overflow-tooltip>
      <el-table-column v-for="column in visibleLogColumns" :key="column.key" :prop="column.key" :label="column.label" :min-width="column.minWidth">
        <template #default="{ row }">
          <template v-if="column.key === 'actionType'">{{ actionLabel(row.actionType) }}</template>
          <content-reference v-else-if="column.key === 'targetName'" mode="trace" :value="{ refType: row.actionType === 'SFTP_VARIABLE_READ' ? 'VARIABLE' : 'SFTP', refId: row.actionType === 'SFTP_VARIABLE_READ' ? undefined : row.targetRefId, code: row.targetCode, label: row.targetName, valueType: row.valueType, version: row.targetVersion }" />
          <code v-else-if="column.key === 'remotePath'">{{ remotePath(row) || '—' }}</code>
          <template v-else-if="column.key === 'cache'">{{ cacheSummary(row) }}</template>
          <template v-else-if="column.key === 'retryCount'">{{ responseValue(row, 'retryCount') ?? '—' }}</template>
          <el-tag v-else-if="column.key === 'success'" size="small" :type="row.success === 1 ? 'success' : 'danger'">{{ row.success === 1 ? '成功' : '失败' }}</el-tag>
          <template v-else>{{ row[column.key] || '—' }}</template>
        </template>
      </el-table-column>
      <el-table-column class-name="table-operation-column" :show-overflow-tooltip="false" label="操作"
        :width="operationColumnWidth(['预览', '目录'])" fixed="right" align="left">
        <template #default="{ row }">
          <el-button v-if="canPreview(row)" v-permission="{ code: downloadPermission(row), projectId: row.projectId }"
            data-action="inspect" link type="primary" size="small" @click="preview(row)">预览</el-button>
          <span v-else>—</span>
          <el-button v-if="canLocate(row)" v-permission="{ code: downloadPermission(row), projectId: row.projectId }"
            data-action="detail" link type="primary" size="small" title="打开所在目录" :disabled="locating" @click="locate(row)">目录</el-button>
        </template>
      </el-table-column>
    </el-table>
    <sftp-dialog ref="directory" title="SFTP 文件所在目录" :picker="false" v-bind="fileLocation" />
    <el-pagination style="margin-top: 12px; text-align: right" :current-page="query.pageNum" :page-size="query.pageSize" :total="total" layout="total,sizes,prev,pager,next" :page-sizes="[10, 20, 30, 50]" @current-change="p => { query.pageNum = p; load() }" @size-change="s => { query.pageSize = s; query.pageNum = 1; load() }" />
    <el-dialog v-model="previewVisible" title="SFTP 文件预览" width="900px" destroy-on-close><div v-if="previewLoading" class="preview-state">正在从 SFTP 读取文件…</div><el-alert v-else-if="previewError" type="error" :title="previewError" :closable="false" show-icon /><template v-else-if="previewUrl"><img v-if="previewKind === 'image'" :src="previewUrl" class="preview-image" alt="SFTP 文件预览" /><iframe v-else-if="previewKind === 'pdf'" :src="previewUrl" class="preview-frame" title="PDF 文件预览" /><pre v-else-if="previewText" class="preview-text">{{ previewText }}</pre><div v-else class="preview-state">当前文件类型不支持内嵌预览。</div><a :href="previewUrl" download="sftp-file">下载文件</a></template><div v-else class="preview-state">暂无可预览内容。</div></el-dialog>
  </div>
</template>

<script>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { operationColumnWidth } from '@/utils/operationColumnWidth'
import PageHelp from '@/components/common/PageHelp.vue'
import DismissibleGuidance from '@/components/common/DismissibleGuidance.vue'
import ContentReference from '@/components/common/ContentReference.vue'
import SftpTabs from './SftpTabs.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import { listRuntimeLogs } from '@/api/runtimeLog'
import { getSftpDatasource, previewSftpLog } from '@/api/sftp'
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import { getCurrentUser } from '@/security/permissionState'
import { validPath } from '@/components/sftp/fileDisplay'
import ProjectFilterSelect from '@/components/ProjectFilterSelect.vue'
import { routeProjectId } from '@/utils/projectContext'

export default {
  name: 'SftpQueryLog',
  components: { SftpDialog, SftpTabs, PageHelp, DismissibleGuidance, ProjectFilterSelect, ContentReference, TableColumnSettings },
  data() { return { fileLocation: {}, locating: false, logColumns: [
    { key: 'actionType', label: '触发动作', minWidth: 170 }, { key: 'targetName', label: '触发变量/数据源', minWidth: 150 },
    { key: 'remotePath', label: '文件路径', minWidth: 260 }, { key: 'requestUrl', label: '文件链接地址', minWidth: 260 },
    { key: 'cache', label: '缓存/来源', minWidth: 150 }, { key: 'retryCount', label: '重试', minWidth: 70 },
    { key: 'traceId', label: 'SFTP trace_id', minWidth: 190, required: true }, { key: 'ruleTraceId', label: '规则 trace_id', minWidth: 190 },
    { key: 'success', label: '结果', minWidth: 80 }, { key: 'errorMessage', label: '异常', minWidth: 220 }, { key: 'createTime', label: '触发时间', minWidth: 170 },
  ], logColumnOrder: ['actionType', 'targetName', 'remotePath', 'requestUrl', 'cache', 'retryCount', 'traceId', 'ruleTraceId', 'success', 'errorMessage', 'createTime'], query: { pageNum: 1, pageSize: DEFAULT_TABLE_PAGE_SIZE, moduleType: 'SFTP', projectCode: '', traceId: '', success: null }, rows: [], total: 0, loading: false, loadError: '', listRequestId: 0, previewVisible: false, previewLoading: false, previewError: '', previewRequestId: 0, previewController: null, previewUrl: '', previewKind: '', previewText: '' } },
  computed: {
    visibleLogColumns() { return this.logColumnOrder.map(key => this.logColumns.find(column => column.key === key)).filter(Boolean) },
  },
  mounted() { this.query.projectId = routeProjectId(this.$route, this.$store?.state?.currentProject); this.load() },
  watch: { previewVisible: { flush: 'sync', handler(visible) { if (!visible) this.releasePreview() } } },
  beforeUnmount() { this.listRequestId++; this.releasePreview() },
  methods: {
    operationColumnWidth,
    async load() {
      const requestId = ++this.listRequestId
      this.loading = true
      this.loadError = ''
      try {
        const res = await listRuntimeLogs({ ...this.query })
        if (requestId !== this.listRequestId) return
        this.rows = res.data?.records || []
        this.total = res.data?.total || 0
      } catch (error) {
        if (requestId !== this.listRequestId) return
        this.rows = []
        this.total = 0
        this.loadError = error.message || 'SFTP 查询日志读取失败，请重新加载'
      } finally {
        if (requestId === this.listRequestId) this.loading = false
      }
    },
    handleQuery() { this.query.pageNum = 1; return this.load() },
    reset() { this.query = { ...this.query, pageNum: 1, projectCode: '', traceId: '', success: null }; this.load() },
    actionLabel(value) { return { SFTP_VARIABLE_READ: '变量读取', QUERY: '文件查询', SFTP_QUERY: '文件查询', TEST_CONNECTION: '连接测试', TEST_CONNECTION_DRAFT: '草稿连接测试' }[value] || value || 'SFTP 调用' },
    canPreview(row) {
      if (row.success !== 1 || !['QUERY', 'SFTP_QUERY', 'SFTP_VARIABLE_READ'].includes(row.actionType)) return false
      return Boolean(this.remotePath(row)) && (row.targetRefId != null || this.isBuiltinRead(row))
    },
    isBuiltinRead(row) {
      try { return row.actionType === 'SFTP_VARIABLE_READ' && JSON.parse(row.requestBody || '{}')?.engineSftp === true }
      catch { return false }
    },
    downloadPermission(row) {
      return this.isBuiltinRead(row) ? 'builtin-sftp:download' : 'sftp:download'
    },
    canLocate(row) {
      if (!this.canPreview(row)) return false
      return !this.isBuiltinRead(row) || Boolean(row.projectId && this.remotePath(row).startsWith('u' + getCurrentUser()?.userId + '/'))
    },
    async locate(row) {
      const internal = this.isBuiltinRead(row)
      const source = internal ? 'ENGINE' : row.targetRefId
      this.locating = true
      try {
        const base = internal ? 'u' + getCurrentUser().userId : (await getSftpDatasource(source)).data.basePath || ''
        const prefix = base.trim().replace(/\/+$/, '') + '/'
        const path = this.remotePath(row)
        const relative = path.startsWith(prefix) ? path.slice(prefix.length) : path
        if (!validPath(relative) || (path.startsWith('/') && !base.trim())) {
          this.$message.warning('无法在当前数据源根目录下定位该路径')
          return
        }
        this.fileLocation = { source, projectId: internal ? row.projectId : null, initialPath: relative.split('/').slice(0, -1).join('/') }
        await this.$nextTick()
        this.$refs.directory?.open()
      } catch { /* 数据源已删除或不可访问，请求已提示。 */ }
      finally { this.locating = false }
    },
    remotePath(row) {
      try {
        const path = JSON.parse(row.requestBody || '{}')?.remotePath
        return typeof path === 'string' && path.trim() ? path : ''
      } catch { return '' }
    },
    responseValue(row, key) { try { return JSON.parse(row.responseBody || '{}')[key] } catch (e) { return null } },
    cacheSummary(row) { const status = this.responseValue(row, 'cacheStatus'); const origin = this.responseValue(row, 'dataOrigin'); return [status, origin].filter(Boolean).join(' / ') || '—' },
    async preview(row) {
      this.releasePreview()
      const requestId = this.previewRequestId
      this.previewController = new AbortController()
      this.previewVisible = true
      this.previewLoading = true
      try {
        const response = await previewSftpLog(row.id, { signal: this.previewController.signal })
        if (requestId !== this.previewRequestId) return
        const blob = response.data
        const type = String(blob.type || '').toLowerCase()
        const kind = type.startsWith('image/') ? 'image' : type.includes('pdf') ? 'pdf' : ''
        const text = !kind && (type.startsWith('text/') || type.includes('json') || type.includes('xml')) ? await blob.text() : ''
        if (requestId !== this.previewRequestId) return
        this.previewUrl = URL.createObjectURL(blob)
        this.previewKind = kind
        this.previewText = text
      } catch (error) {
        if (requestId === this.previewRequestId) this.previewError = error.message || '文件读取失败，请重新预览'
      } finally {
        if (requestId === this.previewRequestId) this.previewLoading = false
      }
    },
    releasePreview() {
      this.previewRequestId++
      this.previewController?.abort()
      this.previewController = null
      if (this.previewUrl) URL.revokeObjectURL(this.previewUrl)
      this.previewUrl = ''; this.previewText = ''; this.previewKind = ''; this.previewError = ''; this.previewLoading = false
    },
  },
}
</script>

<style scoped>
.preview-state { min-height: 180px; display: flex; align-items: center; justify-content: center; color: var(--tianshu-text-tertiary); }
.preview-image { display: block; max-width: 100%; max-height: 65vh; margin: 0 auto; object-fit: contain; }
.preview-frame { width: 100%; height: 68vh; border: 0; }
.preview-text { max-height: 65vh; overflow: auto; padding: 12px; white-space: pre-wrap; background: var(--tianshu-bg-page); }
</style>
