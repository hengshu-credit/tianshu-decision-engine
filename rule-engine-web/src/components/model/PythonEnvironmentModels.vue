<template>
  <section class="environment-models" aria-label="环境关联模型" :aria-busy="loading || migrating">
    <div class="model-actions">
      <span>关联版本 {{ total }} 个</span>
      <el-button size="small" :disabled="loading || migrating" @click="load">刷新</el-button>
    </div>
    <el-alert v-if="error || batch.error" type="error" :title="error || batch.error" :closable="false" />
    <el-table ref="table" :data="rows" :row-key="rowKey" size="small" border max-height="350" show-overflow-tooltip
      empty-text="当前范围没有关联模型" @selection-change="changeSelection">
      <el-table-column v-if="codePermission" type="selection" width="42" :selectable="selectable" reserve-selection />
      <el-table-column label="模型" min-width="155"><template #default="{ row }">
        <route-button link type="primary" :to="'/model/' + row.modelId" :navigate="() => $emit('model', row.modelId)">{{ row.modelName || row.modelCode }}</route-button>
        <small v-if="row.modelName">{{ row.modelCode }}</small>
      </template></el-table-column>
      <el-table-column label="所属项目" min-width="100"><template #default="{ row }">{{ ownerLabel(row) }}</template></el-table-column>
      <el-table-column label="模型版本" min-width="90"><template #default="{ row }">{{ row.version }}
        <small v-if="row.businessVersion != null && String(row.businessVersion) !== String(row.version)">业务版本 {{ row.businessVersion }}</small>
      </template></el-table-column>
      <el-table-column label="版本状态" width="92"><template #default="{ row }">
        <el-tag size="small" :type="row.current ? 'success' : 'info'">{{ row.current ? '现行版本' : '历史版本' }}</el-tag>
      </template></el-table-column>
      <el-table-column label="执行摘要" prop="executionDigest" min-width="150" />
    </el-table>
    <el-pagination v-if="total > pageSize" :current-page="page" :page-size="pageSize" :total="total" layout="total,prev,pager,next"
      :disabled="migrating" @current-change="changePage" />
    <template v-if="codePermission">
      <div class="model-actions migration-actions">
        <el-select v-model="targetId" size="small" filterable clearable :loading="targetsLoading"
          :disabled="migrating || !selected.length" placeholder="选择已发布的目标环境" aria-label="目标环境版本">
          <el-option v-for="env in availableTargets" :key="env.id" :value="env.id"
            :label="[env.name, env.pythonVersion, env.id].filter(Boolean).join(' · ')" />
        </el-select>
        <span role="status">{{ migrating ? '正在校验目标环境并生成草稿…' : '已选 ' + selected.length + ' 个模型' }}</span>
        <el-button size="small" type="primary" :loading="migrating" :disabled="!canSubmit" @click="migrate">生成迁移草稿</el-button>
      </div>
      <p v-if="targetsError" class="target-error" role="alert">{{ targetsError }}
        <el-button link size="small" @click="loadTargets">重新加载目标环境</el-button>
      </p>
      <p v-else-if="selected.length && !targetsLoading && !availableTargets.length" class="hint">当前选择没有可用的其他已发布环境。</p>
      <p v-else class="hint">每批最多选择 50 个现行模型。草稿使用目标环境重新校验，逐个审批后生效。</p>
    </template>
    <template v-if="results.length">
      <h4>迁移结果</h4>
      <el-table :data="results" row-key="modelId" size="small" border max-height="280">
        <el-table-column label="模型" min-width="110"><template #default="{ row }">{{ row.modelName || row.modelCode }}</template></el-table-column>
        <el-table-column label="结果" width="110"><template #default="{ row }">
          <el-tag :type="statuses[row.status].type" size="small">{{ statuses[row.status].label }}</el-tag>
        </template></el-table-column>
        <el-table-column label="说明" min-width="165"><template #default="{ row }">
          <route-button v-if="row.draftId && hasPermission('approval:view', row)" size="small" link type="primary" :to="'/approval/' + row.draftId" :navigate="() => $emit('approval', row.draftId)">查看草稿 #{{ row.draftId }}</route-button>
          <span v-else-if="row.draftId">草稿 #{{ row.draftId }}</span>
          <span v-if="row.message">{{ row.message }}</span>
        </template></el-table-column>
      </el-table>
    </template>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { createEnvironmentMigrationDrafts, listPythonEnvironmentModels, listPythonEnvironments } from '@/api/pythonModel'
import { hasPermission } from '@/security/permissionState'

const props = defineProps({ sourceId: { type: String, required: true }, projectId: { type: [Number,String], default: null },
  projects: { type: Array, default: () => [] }, pageSize: { type: Number, required: true }, getBatch: { type: Function, default: null } })
defineEmits(['model','approval'])
const statuses = {
  CREATED: { label: '已生成草稿', type: 'success' }, CONFLICT: { label: '冲突', type: 'warning' },
  FAILED: { label: '校验失败', type: 'danger' }, DENIED: { label: '未获授权', type: 'danger' }, UNKNOWN: { label: '结果未确认', type: 'info' },
}
const page = ref(1), total = ref(0), rows = ref([]), selected = ref([]), table = ref(null)
const loading = ref(false), error = ref(''), targets = ref([]), targetsError = ref(''), targetsLoading = ref(false), targetId = ref('')
const localBatch = ref({ running: false, rows: [], error: '' })
const batch = computed(() => props.getBatch?.(props.sourceId, props.projectId) || localBatch.value)
const migrating = computed(() => batch.value.running)
const results = computed(() => batch.value.rows.filter(row => hasPermission('model:view', row)))
let readSequence = 0, targetSequence = 0, scopeSequence = 0
const owner = row => row.scope === 'GLOBAL' || row.projectId == null || String(row.projectId) === '0' ? null : String(row.projectId)
const ownerLabel = row => props.projects.find(item => String(item.id) === owner(row))?.projectName || owner(row) || '全局'
const codePermission = computed(() => hasPermission('model:python-code'))
const permitted = row => row.current === true && row.modelId != null && Boolean(row.executionDigest) && codePermission.value
  && hasPermission({ allOf: ['model:view','model:edit','model:replace'], projectId: row.projectId, scope: row.scope })
const selectable = row => !migrating.value && permitted(row)
const rowKey = row => [row.modelId, row.version, row.executionDigest, row.current].join('/')
const targetScope = computed(() => {
  const scopes = new Set(selected.value.map(owner))
  return scopes.size === 1 ? owner(selected.value[0]) : null
})
const availableTargets = computed(() => targets.value.filter(env => env.id !== props.sourceId && (env.publicationStatus || env.state) === 'ACTIVE'
  && (owner(env) == null || owner(env) === targetScope.value)))
const canSubmit = computed(() => !migrating.value && !targetsLoading.value && selected.value.length > 0 && selected.value.length <= 50
  && selected.value.every(permitted) && availableTargets.value.some(env => env.id === targetId.value))

async function load() {
  const seq = ++readSequence
  loading.value = true; error.value = ''
  try {
    const { data } = await listPythonEnvironmentModels(props.sourceId, { pageNum: page.value, pageSize: props.pageSize, projectId: props.projectId || undefined })
    if (seq !== readSequence) return
    rows.value = data.records; total.value = data.total
  } catch (cause) {
    if (seq === readSequence) { rows.value = []; total.value = 0; error.value = cause.message || '关联模型读取失败' }
  } finally { if (seq === readSequence) loading.value = false }
}
function changePage(value) { if (!migrating.value) { page.value = value; load() } }
function changeSelection(values) {
  if (migrating.value) return
  selected.value = [...new Map(values.filter(permitted).map(row => [String(row.modelId), row])).values()]
}
async function loadTargets() {
  const seq = ++targetSequence
  targetId.value = ''; targets.value = []; targetsError.value = ''; targetsLoading.value = Boolean(selected.value.length)
  if (!selected.value.length) return
  try {
    const { data } = await listPythonEnvironments(targetScope.value)
    if (seq === targetSequence) targets.value = data || []
  } catch (cause) { if (seq === targetSequence) targetsError.value = cause.message || '目标环境读取失败' }
  finally { if (seq === targetSequence) targetsLoading.value = false }
}
function receipt(model, item) {
  if (!item || !Object.hasOwn(statuses,item.status) || item.status === 'CREATED' && !item.draftId) return {
    ...model, status: 'UNKNOWN', message: '未收到此修订的有效回执，请到模型的草稿与审批核对。',
  }
  return { ...model, status: item.status, message: item.message, ...(item.status === 'CREATED' && { draftId: item.draftId }) }
}
async function migrate() {
  if (!canSubmit.value) return
  const seq = scopeSequence, models = [...selected.value], job = batch.value
  job.running = true; job.rows = []; job.error = ''
  try {
    const { data } = await createEnvironmentMigrationDrafts(props.sourceId, { targetEnvironmentVersionId: targetId.value,
      models: models.map(row => ({ modelId: row.modelId, version: row.version, executionDigest: row.executionDigest })) })
    const responses = new Map((data?.items || []).map(item => [[item.modelId,item.executionDigest].join('/'), item]))
    job.rows = models.map(row => receipt(row, responses.get([row.modelId,row.executionDigest].join('/'))))
  } catch (cause) {
    job.error = cause.message || '迁移请求返回失败'
    job.rows = models.map(row => receipt(row, null))
  } finally {
    job.running = false
    if (seq === scopeSequence) { table.value?.clearSelection?.(); selected.value = [] }
  }
}
watch(() => selected.value.length ? targetScope.value || 'GLOBAL' : '', loadTargets)
watch(() => [props.sourceId, props.projectId, props.pageSize], () => {
  scopeSequence++; targetSequence++; page.value = 1; selected.value = []
  if (!props.getBatch) localBatch.value = { running: false, rows: [], error: '' }
  table.value?.clearSelection?.(); load()
}, { immediate: true })
onBeforeUnmount(() => { scopeSequence++; readSequence++; targetSequence++ })
</script>

<style scoped>
.environment-models { display: grid; gap: 10px; min-width: 0; }
.model-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.model-actions > span, .hint, small { color: var(--tianshu-text-secondary); }
.migration-actions .el-select { flex: 1 1 240px; min-width: 0; }
.environment-models small { display: block; }
.environment-models h4, .environment-models p { margin: 0; }
.target-error { color: var(--tianshu-danger-text); }
</style>
