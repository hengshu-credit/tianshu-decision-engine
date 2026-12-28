<template>
  <test-directory-table v-model:filters="filters" :columns="columns" :rows="rows" :loading="loading" :error="error" :suggestions="suggestions"
    storage-key="tianshu:table-columns:test-cases" placeholder="用例、资源名称或编码" empty-text="暂无测试用例" :action-width="200"
    :create-label="editableKinds.length ? '新增用例' : ''" @search="search" @reset="reset" @refresh="load" @create="create">
    <template #toolbar-actions><slot name="toolbar-actions" /></template>
    <template #filters>
      <el-form-item label="用例类型"><el-select v-model="filters.type" clearable placeholder="全部" style="width: 115px">
        <el-option v-for="(label,key) in kinds" :key="key" :value="key" :label="label" />
      </el-select></el-form-item>
    </template>
    <template #actions="{ row }">
      <el-button v-if="(row.source==='CASE' || row.source==='DEFAULT') && row.type==='RULE'" link type="primary" @click="$emit('apply',row)">载入测试</el-button>
      <el-button v-if="row.source!=='CASE'" link type="primary" @click="inspect(row)">{{ editableRow(row) && row.source !== 'MODEL_VERSION' ? '编辑样例' : '查看样例' }}</el-button>
      <template v-else>
        <el-button link type="primary" @click="dialog.open(row)">{{ editableRow(row) ? '编辑' : '详情' }}</el-button>
        <template v-if="row.type !== 'RULE' && editableRow(row)">
          <el-button link type="primary" @click="dialog.open(row, true)">复制</el-button>
          <el-button link type="danger" @click="dialog.remove(row)">删除</el-button>
        </template>
      </template>
    </template>
    <el-pagination v-if="total>DEFAULT_TABLE_PAGE_SIZE" v-model:current-page="page" :total="total" :page-size="DEFAULT_TABLE_PAGE_SIZE" layout="prev, pager, next, total" @current-change="load" />
    <el-dialog v-model="inspecting" :title="sampleRow?.name || '测试样例'" width="min(800px, 95vw)" append-to-body destroy-on-close :before-close="closeSample" :close-on-click-modal="false">
      <template v-if="sampleRow">
        <p>{{ kinds[sampleRow.type] }} · {{ sampleRow.resourceName }} ({{ sampleRow.code }}) · {{ caseScope(sampleRow) }}</p>
        <code-input v-model="sampleJson" label="样例输入 JSON" :height="320" :read-only="!sampleEditable || saving" />
      </template>
      <template #footer><el-button :disabled="saving" @click="closeSample()">关闭</el-button><route-button v-if="sampleRow?.type !== 'VARIABLE' && (sampleRow?.type !== 'FUNCTION' || editableRow(sampleRow))" :disabled="saving" :to="sourceLocation(sampleRow)" :navigate="() => openSource(sampleRow)">打开原配置</route-button>
        <el-button v-if="sampleEditable" type="primary" :loading="saving" @click="saveSample">保存</el-button></template>
    </el-dialog>
    <resource-case-dialog ref="dialog" :kinds="editableKinds" @changed="load" />
  </test-directory-table>
</template>
<script setup>
import { DEFAULT_TABLE_PAGE_SIZE } from '@/constants/pagination'
import { computed, ref, onMounted, onActivated, onDeactivated, onBeforeUnmount } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { listTestCases } from '@/api/testData'
import { hasPermission } from '@/security/permissionState'
import TestDirectoryTable from './TestDirectoryTable.vue'
import { readCatalogSample, writeCatalogSample } from './catalogSample'
import { caseKinds as kinds, caseScope, canEditCase as editableRow } from '@/utils/resourceTestCases'
import CodeInput from '@/components/common/CodeInput.vue'
import ResourceCaseDialog from './ResourceCaseDialog.vue'
const emit = defineEmits(['apply','default-saved'])
const router = useRouter()
const inspecting = ref(false), sampleRow = ref(null), sampleJson = ref('')
const sources = { DEFAULT: '默认输入', CASE: '固定用例', DESIGN: '设计器', REVISION: '设计修订', MODEL_SAMPLE: '测试参数', MODEL_VERSION: '版本参数', API_SAMPLE: '接口样例', API_NAMED: '具名样例', FUNCTION_SAMPLE: '参数样例' }
const initialFilters = () => ({ scope: '', projectId: null, type: '', keyword: '' })
const filters = ref(initialFilters()), applied = ref(initialFilters())
const columns = [
  { key: 'name', label: '用例名称', required: true, minWidth: 155 },
  { key: 'caseCode', label: '用例编码', minWidth: 120 },
  { key: 'scope', label: '作用范围', minWidth: 95 }, { key: 'projectName', label: '所属项目', minWidth: 135 },
  { key: 'source', label: '来源', minWidth: 150, format: row => kinds[row.type] + ' · ' + sources[row.source] },
  { key: 'resourceName', label: '所属资源', minWidth: 150 }, { key: 'code', label: '资源编码', minWidth: 135 }
]
const rows = ref([]), page = ref(1), total = ref(0), loading = ref(false), error = ref('')
const originalSample = ref(null)
const sampleEditable = computed(() => sampleRow.value && editableRow(sampleRow.value) && !originalSample.value?.readonly
  && (!originalSample.value?.revision || originalSample.value.revision.state === 'DRAFT'))
const dialog = ref(null), saving = ref(false)
const modules = { RULE: ['rule:edit'], VARIABLE: ['variable:edit', 'builtin-variable:edit'], MODEL: ['model:edit'], API: ['datasource:edit'] }
const editableKinds = computed(() => Object.keys(modules).filter(key => hasPermission(modules[key])))
let revision = 0
async function load() {
  const ticket = ++revision
  loading.value = true; error.value = ''; rows.value = []
  try {
    const { data } = await listTestCases({ ...requestFilters(applied.value, page.value), pageSize: DEFAULT_TABLE_PAGE_SIZE })
    if (ticket !== revision) return
    const last = Math.max(1, Math.ceil(data.total / DEFAULT_TABLE_PAGE_SIZE))
    if (page.value > last) { page.value = last; return load() }
    rows.value = data.records
    total.value = data.total
  } catch (e) { if (ticket === revision) error.value = e.message || '用例加载失败' }
  finally { if (ticket === revision) loading.value = false }
}
function requestFilters(filter, page) {
  return { type: filter.type || undefined, scope: filter.scope || undefined, projectId: filter.scope === 'GLOBAL' ? undefined : filter.projectId || undefined, keyword: filter.keyword.trim(), page }
}
function search() { applied.value = { ...filters.value }; page.value = 1; load() }
function reset() { filters.value = initialFilters(); search() }
async function suggestions({query,pageNum}) {
  const {data} = await listTestCases(requestFilters({ ...filters.value, keyword: query },pageNum))
  const records = data.records.flatMap(row => [row.name,row.caseCode,row.resourceName,row.code])
    .filter(value => value?.toLowerCase().includes(query.toLowerCase())).map(value => ({ value, label: value }))
  return { data: { records, total: data.total } }
}
async function inspect(row) {
  const ticket = ++detailRequest
  try {
    const result = await readCatalogSample(row,editableRow(row))
    if (ticket !== detailRequest) return
    originalSample.value = result
    sampleJson.value = result.text
    sampleRow.value = row
    inspecting.value = true
  } catch (e) { if (ticket === detailRequest) ElMessage.error(e.message || '读取样例失败') }
}
let detailRequest = 0
async function saveSample() {
  saving.value = true
  try {
    ElMessage.success(await writeCatalogSample(sampleRow.value,originalSample.value,sampleJson.value))
    if (sampleRow.value.source === 'DEFAULT') emit('default-saved', sampleRow.value, sampleJson.value, originalSample.value.text)
    inspecting.value = false
    await load()
  } catch (e) { ElMessage.error(e.message || '保存样例失败') } finally { saving.value = false }
}
function sourceLocation(row) {
  if (!row) return null
  if (row.type === 'FUNCTION') return { path: '/function', query: { testId: row.ownerId } }
  if (row.type === 'RULE' && row.source === 'DEFAULT') return '/rule/' + row.ownerId
  if (row.type === 'API') return { path: '/datasource/api/'+row.ownerId, query: { tab: 'test', sampleId: row.source === 'API_NAMED' ? row.id : undefined } }
  if (row.type === 'MODEL') return { path: '/model/'+row.ownerId, query: { testVersion: row.source === 'MODEL_VERSION' ? row.id : 'current' } }
  return { path: '/designer/score/'+row.ownerId, query: row.source === 'REVISION' ? { sourceType: 'REVISION', sourceId: row.id } : {} }
}
async function closeSample() {
  if (saving.value) return false
  if (sampleEditable.value && sampleJson.value !== originalSample.value.text &&
    !await ElMessageBox.confirm('当前样例尚未保存，确定放弃修改？', '未保存提醒', { type: 'warning' }).then(() => true, () => false)) return false
  inspecting.value = false
  return true
}
async function openSource(row) {
  if (await closeSample()) return router.push(sourceLocation(row))
}
function create() {
  detailRequest++
  const { type, scope, projectId } = filters.value
  dialog.value.create(editableKinds.value.includes(type) ? type : editableKinds.value[0], null, null,
    { scope: scope || undefined, projectId: scope === 'GLOBAL' ? undefined : projectId || undefined })
}
let suspended = false
onDeactivated(() => { suspended = true; detailRequest++ })
onActivated(() => { if (suspended) { suspended = false; load() } })
defineExpose({ refresh: load })
function refreshVisibleDirectory() {
  if (!document.hidden && !suspended && !inspecting.value) load()
}
onMounted(() => {
  load()
  document.addEventListener('visibilitychange', refreshVisibleDirectory)
})
onBeforeUnmount(() => {
  revision++
  detailRequest++
  document.removeEventListener('visibilitychange', refreshVisibleDirectory)
})
</script>
<style scoped>
.el-pagination { margin-block-start: 12px; }
</style>
