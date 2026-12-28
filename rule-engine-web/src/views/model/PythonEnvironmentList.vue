<template>
  <div class="management-table-region" :aria-busy="loading">
    <div class="uiue-search-container uiue-filter-toolbar">
      <el-form :inline="true" size="small" @submit.prevent="load">
        <el-form-item label="所属项目">
          <project-resource-select v-model="projectId" :projects="projects" clearable placeholder="全局环境"
            style="width: 180px" aria-label="Python 环境所属项目" />
        </el-form-item>
        <el-form-item label="环境名称"><el-input v-model="query" clearable placeholder="名称或版本" /></el-form-item>
        <el-form-item label="发布状态"><el-select v-model="stateFilter" clearable placeholder="全部状态" style="width: 120px">
          <el-option v-for="(label,key) in stateLabels" :key="key" :label="label" :value="key" />
        </el-select></el-form-item>
      </el-form>
      <div class="uiue-btn-bar"><div class="btn-right">
        <table-column-settings v-model="columns" :columns="allColumns" storage-key="tianshu:table-columns:python-environments" />
        <el-button size="small" @click="load">刷新</el-button>
        <el-button v-if="canBuild" size="small" type="primary" :disabled="busy" @click="openBuild()">构建环境</el-button>
      </div></div>
    </div>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <el-alert v-if="job" class="python-job" :title="jobTitle" :type="jobType" :closable="false">
      <p v-if="job.detail">{{ job.detail }}</p>
      <span>任务 {{ job.jobId }}</span>
      <el-button v-if="jobError" link @click="pollJob">重新获取状态</el-button>
      <el-button v-if="job.state === 'READY' && job.environment" link type="primary"
        @click="openDetail(job.environment)">查看结果版本依赖</el-button>
    </el-alert>
    <el-table :data="pageItems" class="management-table" size="small" border show-overflow-tooltip empty-text="当前范围没有匹配的环境版本">
      <template v-for="key in (columns || allColumns.map(item => item.key))" :key="key">
        <el-table-column v-if="key === 'scope'" label="作用范围" width="90">
          <template #default="{ row }"><el-tag size="small" :class="row.projectId ? 'el-tag--scope-project' : 'el-tag--scope-global'">{{ row.projectId ? '项目级' : '全局' }}</el-tag></template>
        </el-table-column>
        <el-table-column v-else-if="key === 'project'" label="所属项目" min-width="130">
          <template #default="{ row }">{{ projectName(row.projectId) }}</template>
        </el-table-column>
        <el-table-column v-else-if="key === 'device'" label="运行基座" width="90">
          <template #default="{ row }">{{ deviceName(row) }}</template>
        </el-table-column>
        <el-table-column v-else-if="key === 'count'" label="依赖数" width="85">
          <template #default="{ row }"><el-button link type="primary" aria-label="查看依赖管理" @click="openDetail(row)">{{ row.dependencies?.length ?? '—' }}</el-button></template>
        </el-table-column>
        <el-table-column v-else-if="key === 'state'" label="发布状态" width="108">
          <template #default="{ row }"><el-tag size="small" :type="stateOf(row) === 'ACTIVE' ? 'success' : 'info'">{{ stateLabel(row) }}</el-tag></template>
        </el-table-column>
        <el-table-column v-else :prop="key" :label="allColumns.find(item => item.key === key)?.label" min-width="150" />
      </template>
      <el-table-column label="操作" :width="operationColumnWidth(['详情', '克隆', '版本', '发布', '删除'])"
        fixed="right" class-name="table-operation-column" :show-overflow-tooltip="false">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="canBuild" link type="primary" :disabled="busy" @click="openBuild(row)">克隆</el-button>
          <resource-version-manager v-if="row.resourceId" resource-type="PYTHON_ENVIRONMENT" :resource-id="row.resourceId" @changed="load" />
          <el-button v-if="canSubmit(row) && ['BUILT','EDITING'].includes(stateOf(row)) && row.approvalAction !== 'DELETE'" link type="primary"
            :disabled="!!deletingId" :loading="publicationId === row.id" @click="publish(row)">发布</el-button>
          <el-button v-if="canSubmit(row) && stateOf(row) === 'ACTIVE'" link type="warning"
            :loading="publicationId === row.id" @click="publish(row, true)">退役</el-button>
          <el-button v-if="(stateOf(row) === 'PENDING' || row.approvalAction === 'DELETE') && (row.requestId || row.approvalRequestId)" link type="primary"
            @click="$emit('approval', row.requestId || row.approvalRequestId)">查看审批</el-button>
          <el-button v-if="canDelete(row)" link type="danger" class="btn-delete" :loading="deletingId === row.id"
            :disabled="busy || !!publicationId || !!deletingId" @click="removeEnvironment(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" v-model:page-size="pageSize" :page-sizes="[10,20,30,50,100]"
      :total="filtered.length" layout="total,sizes,prev,pager,next" />

    <el-dialog v-model="detailVisible" title="Python 环境详情" width="min(920px, 94vw)"
      class="python-environment-detail" :close-on-click-modal="false" :close-on-press-escape="!submitting"
      :show-close="!submitting" destroy-on-close>
      <el-alert v-if="detailError" type="error" :title="detailError" :closable="false" />
      <div v-else-if="detail" class="uiue-compact-workbench">
        <el-descriptions border :column="detailColumns" size="small">
          <el-descriptions-item label="环境名称">{{ detail.name }}</el-descriptions-item>
          <el-descriptions-item label="解释器">{{ detail.pythonVersion }}</el-descriptions-item>
          <el-descriptions-item label="版本 ID">{{ detail.id }}</el-descriptions-item>
          <el-descriptions-item label="所属项目">{{ projectName(detail.projectId) }}</el-descriptions-item>
          <el-descriptions-item label="发布状态">{{ stateLabel(detail) }}</el-descriptions-item>
          <el-descriptions-item label="包管理器">uv</el-descriptions-item>
          <el-descriptions-item label="运行基座">{{ deviceName(detail) }}</el-descriptions-item>
          <el-descriptions-item label="HSCredit">{{ hscreditVersion(detail) || '未安装' }}</el-descriptions-item>
          <el-descriptions-item label="环境摘要" :span="2"><code>{{ detail.envDigest }}</code></el-descriptions-item>
          <el-descriptions-item label="基座摘要" :span="2"><code>{{ detail.baseProfileDigest }}</code></el-descriptions-item>
        </el-descriptions>
        <python-environment-dependencies :key="detail.id" :environment="detail" :editable="canManage(detail)"
          :disabled="busy" :submitting="submitting" :error="dependencyError"
          @submit="submitDependency" @clear-error="dependencyError = ''">
          <el-alert v-if="job && (busy || job.environment?.id === detail.id || job.dependencyChange?.sourceId === detail.id)"
            :type="jobType" :title="jobTitle" :closable="false">
            <p v-if="job.detail">{{ job.detail }}</p>
            <el-button v-if="jobError" link @click="pollJob">重新获取状态</el-button>
          </el-alert>
          <template #more>
            <el-tab-pane v-if="detail.wheels?.length" label="Wheel 制品" name="wheels" lazy><el-table size="small" :data="detail.wheels" border>
              <el-table-column label="文件名"><template #default="{ row }">{{ row.file || row.filename || row.name }}</template></el-table-column>
              <el-table-column prop="sha256" label="SHA-256" show-overflow-tooltip />
            </el-table></el-tab-pane>
            <el-tab-pane label="关联模型" name="models" lazy>
              <python-environment-models :source-id="detail.id" :project-id="projectId || null" :projects="projects"
                :page-size="pageSize" :get-batch="migrationBatch"
                @model="id => { detailVisible = false; $router.push('/model/' + id) }"
                @approval="id => { detailVisible = false; $emit('approval', id) }" />
            </el-tab-pane>
          </template>
        </python-environment-dependencies>
      </div>
      <span v-else role="status">正在读取环境版本…</span>
      <template #footer><el-button :disabled="submitting" @click="detailVisible = false">关闭</el-button></template>
    </el-dialog>
    <el-dialog v-model="buildVisible" title="构建 Python 环境" width="min(620px, 94vw)" :close-on-click-modal="false"
      class="python-environment-build" :show-close="!submitting" :close-on-press-escape="!submitting">
      <el-form label-width="90px" size="small" :disabled="submitting" @submit.prevent>
        <el-form-item label="所属项目">{{ projectName(projectId) }}</el-form-item>
        <el-form-item label="环境名称" required><el-input v-model="buildName" aria-label="环境名称" /></el-form-item>
        <el-form-item label="运行基座">
          <el-radio-group v-model="profile" aria-label="运行基座" :disabled="profilesLoading">
            <el-radio-button value="cpu">CPU</el-radio-button>
            <el-radio-button value="gpu" :disabled="!gpuAvailable">GPU</el-radio-button>
          </el-radio-group>
          <span class="build-hint">{{ deviceHint }}</span>
        </el-form-item>
        <el-form-item label="内置环境">
          <el-radio-group v-model="preset" aria-label="内置环境">
            <el-radio-button value="light">轻量环境</el-radio-button>
            <el-radio-button value="hscredit" :disabled="!cpu">HSCredit 全量</el-radio-button>
          </el-radio-group>
          <span v-if="preset === 'light'" class="build-hint">仅含 Python 标准库和天枢 SDK。</span>
          <span v-else-if="pinnedHscredit" class="build-hint">
            沿用 {{ pinnedHscredit }}
            <el-button type="primary" link @click="pinnedHscredit = ''">改用最新版</el-button>
          </span>
          <span v-else class="build-hint">构建时安装 hscredit[all] 最新稳定版并锁定版本。</span>
          <span v-if="preset === 'hscredit' && !pinnedHscredit && profile === 'cpu' && builtinHint" class="build-hint">{{ builtinHint }}</span>
        </el-form-item>
        <el-form-item label="直接依赖">
          <code-input v-model="requirements" label="直接依赖" language="plaintext" :height="140" :disabled="profilesLoading"
            placeholder="可选，每行一个额外依赖及版本约束。" />
          <span v-if="duplicateHscredit" class="build-hint">全量环境已包含 hscredit[all]。如需指定版本，请选轻量环境。</span>
        </el-form-item>
      </el-form>
      <el-alert v-if="buildError" type="error" :title="buildError" :closable="false" />
      <template #footer>
        <el-button :disabled="submitting" @click="buildVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" :disabled="!buildReady" @click="submit">开始构建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { computed, nextTick, onActivated, onBeforeUnmount, onDeactivated, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import CodeInput from '@/components/common/CodeInput.vue'
import TableColumnSettings from '@/components/common/TableColumnSettings.vue'
import ResourceVersionManager from '@/components/common/ResourceVersionManager.vue'
import PythonEnvironmentModels from '@/components/model/PythonEnvironmentModels.vue'
import PythonEnvironmentDependencies from '@/components/model/PythonEnvironmentDependencies.vue'
import { buildPythonEnvironment, changePythonDependency, createPythonEnvironmentPublication, getPythonEnvironment, getPythonEnvironmentJob, getPythonProfiles, listPythonEnvironments } from '@/api/pythonModel'
import { deleteResource, submitGovernanceRequest } from '@/api/governance'
import { hasPermission } from '@/security/permissionState'
import { operationColumnWidth } from '@/utils/operationColumnWidth'

const props = defineProps({ projects: { type: Array, default: () => [] }, contextProjectId: { type: [String, Number], default: null }, active: Boolean })
defineEmits(['approval'])
const projectId = ref(props.contextProjectId || '')
const query = ref('')
const stateLabels = { BUILT: '已构建', EDITING: '发布草稿', PENDING: '审批中', ACTIVE: '已发布', RETIRED: '已退役' }
const stateFilter = ref('')
const stateOf = env => env.publicationStatus || env.state
const stateLabel = row => row.approvalAction === 'DELETE' && stateOf(row) === 'EDITING' ? '删除草稿' : stateLabels[stateOf(row)] || '未报告'
const publicationId = ref('')
const deletingId = ref('')
const page = ref(1)
const pageSize = ref(DEFAULT_TABLE_PAGE_SIZE)
const allColumns = [
  { key: 'scope', label: '作用范围' }, { key: 'project', label: '所属项目' }, { key: 'name', label: '环境名称' },
  { key: 'device', label: '运行基座' }, { key: 'id', label: '版本 ID' }, { key: 'pythonVersion', label: 'Python 版本' }, { key: 'count', label: '依赖数' },
  { key: 'state', label: '发布状态' }, { key: 'envDigest', label: '环境摘要' },
]
const columns = ref(null)
const items = ref([])
const loading = ref(false)
const error = ref('')
const projectName = id => id ? props.projects.find(p => String(p.id) === String(id))?.projectName || String(id) : '全局'
const dependencyText = item => typeof item === 'string' ? item : [item.name, item.version].filter(Boolean).join('==')
const deviceName = row => row.profile === 'gpu' ? 'GPU' : 'CPU'
const hscreditVersion = row => row.dependencies?.map(dependencyText).find(line => /^hscredit==/i.test(line))?.slice(10)
const filtered = computed(() => {
  const term = query.value.trim().toLowerCase()
  return items.value.filter(row => (!stateFilter.value || stateOf(row) === stateFilter.value)
    && [row.name, row.id, row.pythonVersion, deviceName(row)].some(value => String(value || '').toLowerCase().includes(term)))
})
const pageItems = computed(() => filtered.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
const canBuild = computed(() => hasPermission('model:python-code') && hasPermission('model:upload', { projectId: projectId.value }))
const canManage = row => hasPermission('model:python-code') && hasPermission('model:upload', { projectId: row.projectId ?? null })
const dependencyError = ref('')
const detailVisible = ref(false)
const detailColumns = ref(2)
const detail = ref(null)
const detailError = ref('')
// 关闭弹窗后仍接收本次逐项回执。仅在当前账户的页面内存保留。
const migrationBatches = new Map()
function migrationBatch(sourceId, project) {
  const key = (project || 'GLOBAL') + '/' + sourceId
  if (!migrationBatches.has(key)) migrationBatches.set(key, reactive({ running: false, rows: [], error: '' }))
  return migrationBatches.get(key)
}
const buildVisible = ref(false)
const buildName = ref('')
const profiles = ref([])
const profilesLoading = ref(false)
const profile = ref('cpu')
const preset = ref('light')
const pinnedHscredit = ref('')
const requirements = ref('')
const lines = computed(() => requirements.value.split(/\r?\n/).map(line => line.trim()).filter(Boolean))
const duplicateHscredit = computed(() => preset.value === 'hscredit' && lines.value.some(line => /^hscredit(?![\w.-])/i.test(line)))
const cpu = computed(() => profiles.value.find(item => item.id === 'cpu'))
const gpu = computed(() => profiles.value.find(item => item.id === 'gpu'))
const gpuAvailable = computed(() => !!cpu.value && gpu.value?.available === true)
const deviceHint = computed(() => {
  if (profilesLoading.value) return '正在检测运行节点…'
  if (!profiles.value.length) return '运行基座不可用，请检查 Python 运行时连接。'
  if (!cpu.value) return '请更新 Python 运行时以使用新基座。'
  if (!gpuAvailable.value) return gpu.value?.reason || '当前运行节点未启用 GPU。'
  return profile.value === 'gpu' ? '使用 NVIDIA CUDA，模型代码需指定 GPU。' : '使用处理器运行模型。'
})
const builtinHint = computed(() => ({
  PENDING: '全局 CPU 全量环境已排队。', RUNNING: '全局 CPU 全量环境正在构建。',
  FAILED: '全局 CPU 全量环境初始化失败，可在此重新构建。',
})[cpu.value?.hscreditState])
const buildReady = computed(() => !!buildName.value.trim() && !profilesLoading.value && !duplicateHscredit.value
  && (profile.value === 'gpu' ? gpuAvailable.value : !!cpu.value || (preset.value === 'light' && profiles.value.some(item => item.id === 'custom'))))
const submitting = ref(false)
const buildError = ref('')
const job = ref(null)
const jobProject = ref(null)
const jobError = ref('')
const busy = computed(() => ['PENDING', 'RUNNING'].includes(job.value?.state))
const jobLabel = computed(() => jobError.value || ({ PENDING: '排队中', RUNNING: '构建中', READY: '已就绪', FAILED: '失败' }[job.value?.state] || job.value?.state || '未知'))
const jobType = computed(() => jobError.value || job.value?.state === 'FAILED' ? 'error' : job.value?.state === 'READY' ? 'success' : 'info')
const jobTitle = computed(() => {
  const change = job.value?.dependencyChange
  if (change?.requirements?.length) return '新增 ' + change.requirements.length + ' 条依赖声明 · ' + jobLabel.value
  const operation = { ADD: '新增', REMOVE: '移除', REINSTALL: '重装', UPGRADE: '升级' }[change?.operation]
  const action = operation ? operation + ' ' + change.packageName : '环境构建'
  return action + ' · ' + jobLabel.value
})
const viewActive = ref(true)
let sequence = 0
let detailSequence = 0
let buildSequence = 0
let pollSequence = 0
let timer
async function load() {
  const request = ++sequence
  loading.value = true
  error.value = ''
  try {
    const result = await listPythonEnvironments(projectId.value, true)
    if (request === sequence) items.value = result.data || []
  } catch (cause) {
    if (request === sequence) { items.value = []; error.value = cause.message || '环境版本加载失败' }
  } finally { if (request === sequence) loading.value = false }
}
async function openDetail(row) {
  const request = ++detailSequence
  detailColumns.value = window.innerWidth < 640 ? 1 : 2
  detailError.value = ''
  dependencyError.value = ''
  const cached = items.value.find(item => item.id === row.id) || row
  detail.value = Array.isArray(cached.dependencies) ? cached : null
  detailVisible.value = true
  if (detail.value) return
  try {
    const result = await getPythonEnvironment(row.id, projectId.value)
    if (request === detailSequence) detail.value = result.data
  } catch (cause) { if (request === detailSequence) detailError.value = cause.message || '环境详情加载失败' }
}
async function openBuild(row) {
  const sequence = ++buildSequence
  buildName.value = row ? row.name + ' 副本' : ''
  // 克隆保留完整的直接依赖及已选版本，不在复制时自动升级。
  const direct = (row?.requirements || row?.dependencies || []).map(dependencyText)
  pinnedHscredit.value = ''
  requirements.value = direct.join('\n')
  buildError.value = ''
  buildVisible.value = true
  profile.value = row?.profile === 'gpu' ? 'gpu' : 'cpu'
  preset.value = 'light'
  profiles.value = []
  profilesLoading.value = true
  try {
    const result = await getPythonProfiles()
    if (sequence !== buildSequence) return
    profiles.value = result.data || []
    const pinned = direct.find(line => /^hscredit\[all\]==[\w.+-]+$/i.test(line))
    if (cpu.value && pinned) {
      pinnedHscredit.value = pinned
      preset.value = 'hscredit'
      requirements.value = direct.filter(line => line !== pinned).join('\n')
    }
  } catch (cause) {
    if (sequence === buildSequence) buildError.value = cause.message || '无法读取运行基座，请重新打开窗口。'
  } finally { if (sequence === buildSequence) profilesLoading.value = false }
}
function canSubmit(row) {
  return hasPermission('model:python-code') && hasPermission({ allOf: ['model:submit','approval:submit'], projectId: row.projectId })
}
function canDelete(row) {
  return !!row.resourceId && hasPermission('model:python-code') && hasPermission('model:delete', { projectId: row.projectId })
    && (stateOf(row) === 'BUILT' || (stateOf(row) === 'RETIRED' && canSubmit(row)))
}
async function removeEnvironment(row) {
  if (deletingId.value || publicationId.value || busy.value || !canDelete(row)) return
  const retired = stateOf(row) === 'RETIRED'
  const title = retired ? '提交环境删除审批' : '删除 Python 环境'
  const target = projectName(row.projectId) + '的「' + row.name + '」（版本 ' + row.id.slice(0, 12) + '…）'
  try {
    await ElMessageBox.confirm((retired ? '提交删除申请，审批通过后移除' : '确认删除') + target + '？仅移除此版本，保留共享制品。',
      title, { type: 'warning', confirmButtonText: retired ? '提交审批' : '确认删除', cancelButtonText: '取消' })
  } catch { return }
  deletingId.value = row.id
  error.value = ''
  try {
    const { data } = await deleteResource('PYTHON_ENVIRONMENT', row.resourceId)
    if (data.deleted) {
      if (job.value?.environment?.id === row.id) { stopPolling(); job.value = null }
      if (detail.value?.id === row.id) { detailSequence++; detailVisible.value = false; detail.value = null }
      ElMessage.success('环境版本已删除')
    } else {
      await submitGovernanceRequest(data.approvalRequestId, '删除 Python 环境版本')
      ElMessage.success('环境删除申请已提交审批')
    }
    await load()
    page.value = Math.min(page.value, Math.max(1, Math.ceil(filtered.value.length / pageSize.value)))
  } catch (cause) { error.value = cause.message || '环境版本删除失败' }
  finally { deletingId.value = '' }
}
async function publish(row, retire = false) {
  if (publicationId.value || !canSubmit(row)) return
  const title = retire ? '提交环境退役审批' : '提交环境发布审批'
  try { await ElMessageBox.confirm(retire ? '退役后，新模型将无法绑定 ' + row.name + ' 的此版本。已有冻结引用仍按原版本运行。' : '将环境 ' + row.name + ' 的此版本提交审批？',
    title, { confirmButtonText: '提交审批', cancelButtonText: '取消', type: retire ? 'warning' : 'info' }) }
  catch { return }
  publicationId.value = row.id
  try {
    const result = await createPythonEnvironmentPublication(row.id, row.projectId, retire)
    if (result.data?.status === 'EDITING') await submitGovernanceRequest(result.data.id, title, result.data.snapshotDigest)
    ElMessage.success(result.data?.status === 'APPROVED' ? '此环境审批已完成' : '环境版本已提交审批')
  } catch (cause) { error.value = cause.message || '环境发布失败'; return }
  finally { publicationId.value = '' }
  await load()
}
function stopPolling() { clearTimeout(timer); pollSequence++ }
async function submitDependency(change) {
  const source = detail.value
  if (!source || !canManage(source) || submitting.value || busy.value) return
  const owner = source.projectId ?? null
  submitting.value = true
  dependencyError.value = ''
  try {
    const result = await changePythonDependency(source.id, { ...change, projectId: owner })
    if (detail.value?.id !== source.id) return
    stopPolling()
    jobProject.value = owner
    jobError.value = ''
    await updateJob(result.data)
  } catch (cause) {
    dependencyError.value = cause.message || '依赖变更提交失败'
  } finally { submitting.value = false }
}
async function updateJob(result) {
  job.value = result
  if (result.state !== 'READY') { schedulePoll(); return }
  if (result.environment && result.dependencyChange && result.dependencyChange.sourceId === detail.value?.id) {
    detail.value = { ...result.environment, state: result.environment.state || 'BUILT' }
  }
  await load()
  if (result.environment && detail.value?.id === result.environment.id) {
    detail.value = items.value.find(item => item.id === result.environment.id) || detail.value
  }
}
function schedulePoll() {
  clearTimeout(timer)
  if (viewActive.value && props.active && ['PENDING','RUNNING'].includes(job.value?.state)) timer = setTimeout(pollJob, 2000)
}
async function pollJob() {
  if (!job.value || !viewActive.value || !props.active) return
  const request = ++pollSequence
  jobError.value = ''
  try {
    const result = await getPythonEnvironmentJob(job.value.jobId, jobProject.value)
    if (request !== pollSequence) return
    await updateJob(result.data)
  } catch (cause) { if (request === pollSequence) jobError.value = cause.message || '任务状态读取失败' }
}
async function submit() {
  if (submitting.value || busy.value || !canBuild.value || !buildReady.value) return
  const scope = projectId.value
  submitting.value = true
  buildError.value = ''
  try {
    const result = await buildPythonEnvironment({ name: buildName.value.trim(), projectId: scope || null,
      profile: cpu.value ? profile.value : 'custom',
      requirements: preset.value === 'hscredit' ? [pinnedHscredit.value || 'hscredit[all]', ...lines.value] : lines.value })
    if (scope !== projectId.value) return
    stopPolling()
    jobProject.value = scope
    jobError.value = ''
    buildVisible.value = false
    await updateJob(result.data)
  } catch (cause) { buildError.value = cause.message || '环境构建提交失败' }
  finally { submitting.value = false }
}
watch([query, stateFilter, pageSize], () => { page.value = 1 })
watch(projectId, () => {
  stopPolling(); detailSequence++; job.value = null; detailVisible.value = false; buildVisible.value = false
  detail.value = null; jobProject.value = null
  items.value = []; page.value = 1; load()
})
watch(() => props.active, active => {
  if (active) { load(); schedulePoll() } else stopPolling()
}, { immediate: true })
onDeactivated(() => { viewActive.value = false; stopPolling() })
onActivated(() => { viewActive.value = true; schedulePoll() })
onBeforeUnmount(() => { viewActive.value = false; sequence++; detailSequence++; stopPolling() })
async function showEnvironment(id, project) {
  projectId.value = project || ''
  await nextTick()
  await openDetail({ id })
}
defineExpose({ showEnvironment })
</script>

<style scoped>
.python-job, .el-pagination { margin-block: 12px; }
.build-hint { width: 100%; margin-top: 4px; color: var(--el-text-color-secondary); line-height: 1.5; overflow-wrap: anywhere; }
:global(.el-dialog.python-environment-build) { height: min(600px, 92dvh); }
:global(.python-environment-build .el-dialog__body) { scrollbar-gutter: stable; }
.python-environment-build :deep(.el-radio-group) { row-gap: 4px; }
.python-environment-build :deep(.el-form-item__content) { min-width: 0; }
.uiue-compact-workbench code { overflow-wrap: anywhere; }
:global(.el-dialog.python-environment-detail) { height: min(760px, 92dvh); }
:global(.python-environment-detail .el-dialog__body) { scrollbar-gutter: stable; }
.uiue-compact-workbench :deep(.el-descriptions__table) { table-layout: fixed; }
.uiue-compact-workbench :deep(.el-descriptions__label) { width: 104px; }
.uiue-compact-workbench :deep(.el-descriptions__content) { overflow-wrap: anywhere; word-break: break-all; }
.uiue-compact-workbench :deep(.el-descriptions__cell) { line-height: 1.5; }
@media (max-width: 640px) {
  .uiue-compact-workbench :deep(.el-descriptions__label) { width: 72px; }
}
</style>
