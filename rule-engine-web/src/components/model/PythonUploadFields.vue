<template>
  <el-form-item label="Python 环境版本" required>
    <div class="python-environment-picker">
      <el-select :model-value="form.environmentVersionId" :loading="loading" filterable clearable
        aria-label="Python 环境版本" placeholder="选择已就绪的环境" @update:model-value="update('environmentVersionId', $event)">
        <el-option v-for="item in choices" :key="item.id" :value="item.id"
          :label="[item.name, item.pythonVersion, item.id].filter(Boolean).join(' · ')" />
      </el-select>
      <el-button size="small" @click="load">刷新</el-button>
      <span v-if="error" role="alert">{{ error }}</span>
      <span v-else-if="!loading && !choices.length">当前范围没有可选环境。请先到「Python 环境」构建版本。</span>
    </div>
  </el-form-item>
  <el-form-item label="入口类型" required>
    <el-radio-group :model-value="form.kind" @update:model-value="update('kind', $event)">
      <el-radio value="FUNCTION">函数</el-radio><el-radio value="FACTORY">无参工厂或类</el-radio>
    </el-radio-group>
  </el-form-item>
  <el-form-item label="执行入口" required>
    <el-input :model-value="form.target" aria-label="Python 执行入口" placeholder="模块路径:函数或类，例如 risk.score:evaluate"
      @update:model-value="update('target', $event)" />
    <div v-if="file || sftpPath" class="python-environment-picker candidate-picker">
      <el-button size="small" :loading="inspecting" @click="inspect">识别入口</el-button>
      <el-select v-if="candidates.length" v-model="candidateIndex" filterable aria-label="识别到的入口候选" placeholder="确认一个入口候选"
        @change="selectCandidate">
        <el-option v-for="(item,index) in candidates" :key="index" :value="index" :label="candidateLabel(item)" />
      </el-select>
      <span v-if="inspectMessage" role="status">{{ inspectMessage }}</span>
    </div>
  </el-form-item>
  <el-form-item v-if="form.kind === 'FACTORY'" label="实例方法">
    <el-input :model-value="form.method" placeholder="留空时调用实例自身" @update:model-value="update('method', $event)" />
  </el-form-item>
  <el-form-item label="输入模式" required>
    <el-radio-group :model-value="form.inputMode" @update:model-value="update('inputMode', $event)">
      <el-radio value="PAYLOAD">整个 JSON 对象</el-radio><el-radio value="PARAMETERS">按参数绑定</el-radio>
    </el-radio-group>
  </el-form-item>
  <el-form-item label="验分用例">
    <code-input :model-value="form.warmupJson" :height="128" label="验分用例 JSON"
      placeholder='[{"input":{"age":30},"expected":{"score":60}}]' @update:model-value="update('warmupJson', $event)" />
    <span class="python-form-hint">可选。留空时只加载模型并检查契约，填写后会在目标环境核对输入和预期结果。</span>
  </el-form-item>
  <el-form-item label="Worker 数">
    <el-input-number :model-value="form.workers" :min="1" :precision="0" :controls="false" placeholder="使用部署默认值"
      aria-label="每实例 Worker 数" @update:model-value="update('workers', $event ?? undefined)" />
  </el-form-item>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import CodeInput from '@/components/common/CodeInput.vue'
import { inspectPythonPackage, listPythonEnvironments } from '@/api/pythonModel'

const props = defineProps({ form: { type: Object, required: true }, projectId: { type: [String, Number], default: null },
  file: { type: Object, default: null }, sftpPath: { type: String, default: '' } })
const emit = defineEmits(['update:form'])
const update = (key, value) => emit('update:form', { ...props.form, [key]: value })
const environments = ref([])
const loading = ref(false)
const error = ref('')
let sequence = 0
let scanSequence = 0
const candidates = ref([])
const candidateIndex = ref(null)
const inspecting = ref(false)
const inspectMessage = ref('')
const candidateLabel = item => (item.path || item.target) + (item.line ? ':' + item.line : '') + ' · ' + item.target
  + (item.method ? '.' + item.method : '') + ' (' + (item.parameters || []).map(param => typeof param === 'string' ? param : param.name).join(', ') + ')'
function selectCandidate(index) {
  const item = candidates.value[index]
  if (!item) return
  emit('update:form', { ...props.form, kind: item.kind, target: item.target, method: item.method || '',
    inputMode: ['PAYLOAD','PARAMETERS'].includes(item.inputMode) ? item.inputMode : props.form.inputMode })
}
async function inspect() {
  if (inspecting.value) return
  const request = ++scanSequence
  inspecting.value = true; inspectMessage.value = ''; candidates.value = []; candidateIndex.value = null
  const form = new FormData()
  if (props.file) form.append('file', props.file)
  else form.append('sftpPath', props.sftpPath)
  if (props.projectId) form.append('projectId', props.projectId)
  try {
    const result = await inspectPythonPackage(form)
    if (request !== scanSequence) return
    candidates.value = result.data?.candidates || []
    inspectMessage.value = candidates.value.length ? '已静态识别 ' + candidates.value.length + ' 个候选，请确认入口与输入模式。' : '未识别到入口，请手动填写。'
  } catch (cause) { if (request === scanSequence) inspectMessage.value = cause.message || '识别入口失败' }
  finally { if (request === scanSequence) inspecting.value = false }
}
watch(() => [props.file, props.sftpPath, props.projectId], () => {
  scanSequence++; inspecting.value = false; candidates.value = []; candidateIndex.value = null; inspectMessage.value = ''
})
const choices = computed(() => environments.value.filter(item => !item.projectId || String(item.projectId) === String(props.projectId)))
async function load() {
  const request = ++sequence
  loading.value = true
  error.value = ''
  try {
    const result = await listPythonEnvironments(props.projectId)
    if (request === sequence) environments.value = result.data || []
  } catch (cause) {
    if (request === sequence) { error.value = cause.message || '环境列表加载失败'; environments.value = [] }
  } finally {
    if (request === sequence) loading.value = false
  }
}
watch(() => props.projectId, (value, old) => {
  environments.value = []
  if (old !== undefined) update('environmentVersionId', '')
  load()
}, { immediate: true })
</script>

<style scoped>
.python-environment-picker { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; width: 100%; }
.python-environment-picker .el-select { flex: 1 1 180px; min-width: 0; }
.python-environment-picker span, .python-form-hint { flex-basis: 100%; color: var(--tianshu-text-secondary); }
.candidate-picker { margin-top: 8px; }
</style>
