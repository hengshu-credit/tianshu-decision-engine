<template>
  <div class="environments">
    <section v-if="canExport">
      <h2>导出 Python 环境</h2>
      <p>下载已发布环境的定义、直接依赖和锁定版本。解释器、Wheel 文件和包源凭据由目标环境提供。</p>
      <label>来源项目</label>
      <project-resource-select v-model="source" clearable required-permission="transfer:export" aria-label="环境来源项目" placeholder="全局环境" />
      <label>已发布环境</label>
      <el-select v-model="version" filterable :loading="loading" aria-label="已发布环境" placeholder="选择环境版本" @visible-change="openList">
        <el-option v-for="item in versions" :key="item.id" :value="item.id"
          :label="item.name + ' · ' + item.pythonVersion + ' · ' + item.id.slice(0, 12)" />
      </el-select>
      <p v-if="exportError" role="alert">{{ exportError }}</p>
      <el-button type="primary" :disabled="!version" :loading="exporting" @click="download">下载环境定义</el-button>
    </section>
    <section v-if="canImport">
      <h2>检查目标环境</h2>
      <p>上传环境定义 JSON，按运行基座和锁定依赖匹配可复用版本。也可在目标范围新建并提交发布审批。</p>
      <label>目标项目</label>
      <project-resource-select v-model="target" clearable required-permission="transfer:import" aria-label="环境目标项目" placeholder="全局环境" />
      <el-upload accept=".json" drag :show-file-list="false" :auto-upload="false" :on-change="select">
        {{ file?.name || '选择或拖入环境定义 JSON' }}
      </el-upload>
      <p v-if="checking" role="status">正在核对目标环境…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <el-button v-if="error && file" link @click="check">重新检查</el-button>
      <template v-if="report">
        <p v-if="selected" role="status">可直接复用 {{ selected.name }} · {{ selected.id.slice(0, 12) }}，无需重新构建。</p>
        <p v-else role="status">尚未选定可复用的发布版本。</p>
        <el-button type="primary" @click="visible = true">选择目标环境</el-button>
        <el-dialog v-model="visible" title="导入 Python 环境" width="min(680px, 92vw)" :close-on-click-modal="false">
          <transfer-python-setup v-model="selection" :definition="report" @recheck="check" />
          <template #footer><el-button @click="visible = false">返回</el-button></template>
        </el-dialog>
      </template>
    </section>
  </div>
</template>
<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { listPythonEnvironments } from '@/api/pythonModel'
import { exportPythonDefinition, checkPythonDefinition } from '@/api/transfer'
import { hasPermission } from '@/security/permissionState'
import ProjectResourceSelect from '@/components/ProjectResourceSelect.vue'
import TransferPythonSetup from './TransferPythonSetup.vue'
import { pythonCandidates, pythonSelection } from './transferPython'

const canExport = computed(() => hasPermission('transfer:export') && hasPermission('model:download'))
const canImport = computed(() => hasPermission('transfer:import') && hasPermission('model:view'))
const source = ref(null)
const target = ref(null)
const versions = ref([])
const version = ref('')
const loading = ref(false)
const exporting = ref(false)
const exportError = ref('')
const file = shallowRef(null)
const sequence = ref(0)
const checking = ref(false)
const report = ref(null)
const selection = ref(null)
const visible = ref(false)
const selected = computed(() => pythonCandidates(report.value).find(item => item.id === selection.value?.id))
const error = ref('')
let query = 0
let disposed = false
onBeforeUnmount(() => { disposed = true; query++; sequence.value++ })
watch(source, () => { query++; versions.value = []; version.value = ''; loading.value = false; exportError.value = '' })
watch(target, resetAndCheck)
async function openList(open) {
  if (!open) return
  const request = ++query
  loading.value = true
  exportError.value = ''
  try {
    const { data } = await listPythonEnvironments(source.value)
    if (request === query) versions.value = (data || []).filter(env => env.state === 'ACTIVE'
      && String(env.projectId || '') === String(source.value || ''))
  } catch (cause) { if (request === query) exportError.value = cause.message || '读取环境失败' }
  finally { if (request === query) loading.value = false }
}
async function download() {
  if (exporting.value || !version.value) return
  const id = version.value
  exporting.value = true
  exportError.value = ''
  try {
    const { data } = await exportPythonDefinition(id)
    if (disposed || version.value !== id) return
    const link = document.createElement('a')
    link.download = 'python-environment-' + id.slice(0, 12) + '.json'
    link.href = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
    link.click()
    URL.revokeObjectURL(link.href)
  } catch (cause) { exportError.value = cause.message || '环境定义导出失败' }
  finally { exporting.value = false }
}
function select(upload) { file.value = upload.raw; resetAndCheck() }
function resetAndCheck() {
  selection.value = null
  check()
}
async function check() {
  const request = ++sequence.value
  report.value = null
  error.value = ''
  if (!file.value) return
  checking.value = true
  try {
    if (file.value.size > 4 * 1024 * 1024) throw new Error('环境定义超过 4 MiB')
    const data = JSON.parse(await file.value.text())
    if (request !== sequence.value) return
    const fields = ['format', 'checksum', 'id', 'envDigest', 'baseProfileDigest', 'name', 'pythonVersion', 'profile', 'requirements', 'dependencies']
    if (data?.format !== 'TIANSHU_PYTHON_ENVIRONMENT_V1' || Object.keys(data).some(key => !fields.includes(key)))
      throw new Error('请选择导出的 Python 环境定义文件')
    const result = await checkPythonDefinition(data, target.value)
    if (request === sequence.value) {
      selection.value = pythonSelection(result.data, selection.value)
      report.value = result.data
      visible.value = true
    }
  } catch (cause) {
    if (request === sequence.value) error.value = cause instanceof SyntaxError ? '请上传有效的环境定义 JSON' : cause.message || '检查失败'
  } finally { if (request === sequence.value) checking.value = false }
}
</script>
<style scoped>
.environments { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(min(100%, 380px), 1fr)); align-items: start; }
section { display: grid; min-width: 0; grid-template-columns: minmax(0, 1fr); gap: 12px; border: 1px solid var(--el-border-color-light); padding: 20px; border-radius: 14px; background: var(--el-bg-color-overlay); }
h2, p { margin: 0; }
h2 { font-size: 18px; }
label, p { color: var(--el-text-color-secondary); font-size: 13px; line-height: 1.6; }
[role="alert"] { color: var(--el-color-danger); }
.el-button { justify-self: end; }
:deep(.el-upload-dragger) { padding: 20px; overflow-wrap: anywhere; }
</style>
