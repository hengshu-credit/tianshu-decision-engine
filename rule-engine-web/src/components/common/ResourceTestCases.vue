<template>
  <div v-if="cases.length || error || editable" class="resource-test-cases">
    <el-alert v-if="error" title="测试用例加载失败" type="warning" :closable="false">
      <el-button link @click="load()">重试</el-button>
    </el-alert>
    <template v-else>
      <div class="case-actions">
        <el-select v-if="cases.length" :model-value="selectedId" clearable filterable placeholder="选择固定测试用例"
          aria-label="选择固定测试用例" :disabled="saving || loading" @change="select">
          <el-option v-for="item in cases" :key="item.id" :label="item.name + ' · ' + item.code" :value="item.id" />
        </el-select>
        <span v-else class="field-help">{{ loading ? '正在加载用例' : '暂无固定用例' }}</span>
        <el-button v-if="editable" link type="primary" :disabled="saving || loading" @click="create">新增用例</el-button>
        <el-button v-if="selected" link type="primary" :disabled="saving" @click="dialog.open(row)">{{ editable ? '编辑用例' : '查看用例' }}</el-button>
        <template v-if="selected && editable">
          <el-button link type="primary" :disabled="selected.invalid || !inputChanged" :loading="saving" @click="saveInput">保存用例输入</el-button>
          <el-button link :disabled="saving" @click="dialog.open(row, true)">复制</el-button>
          <el-button link type="danger" :disabled="saving" @click="dialog.remove(row)">删除</el-button>
        </template>
        <el-tag v-if="verdict" :type="verdict === '通过' ? 'success' : 'danger'">{{ verdict }}</el-tag>
        <el-tag v-else-if="inputChanged" type="warning">输入已修改</el-tag>
      </div>
      <template v-if="selected">
        <span v-if="selected.contextDefinitionId" class="field-help">统计上下文规则 ID {{ selected.contextDefinitionId }}</span>
        <span v-if="selected.invalid" class="field-help" role="alert">用例配置无效，请核对输入和断言。</span>
        <ul v-else class="case-checks">
          <li v-for="(check, index) in selected.expected" :key="index">
            <code>{{ check.path.join('.') }}</code> {{ expectationLabel(check) }}
          </li>
        </ul>
      </template>
    </template>
    <resource-case-dialog :key="endpoint" ref="dialog" @changed="reloadCase" />
  </div>
</template>

<script setup>
import { computed, ref, watch, onActivated, onDeactivated, onBeforeUnmount } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { saveResourceCaseInput } from '@/api/testData'
import { parseExactJson, stringifyExactJson } from '@/utils/exactJson'
import { metadataResponse } from '@/utils/metadataResponse'
import request from '@/api/request'
import { canEditCase, compareResourceCase, expectationLabel, parseCaseChecks, parseCaseInput, sameCaseInput } from '@/utils/resourceTestCases'
import ResourceCaseDialog from '@/components/test/ResourceCaseDialog.vue'

const props = defineProps({
  kind: { type: String, required: true },
  owner: { type: Object, required: true },
  endpoint: { type: String, required: true },
  params: { type: String, required: true },
  outcome: { default: null, type: [Object, String] },
})
const emit = defineEmits(['apply', 'context'])
const cases = ref([]), selectedId = ref(null), dialog = ref(null)
const saving = ref(false), loading = ref(false), error = ref(false)
let loadId = 0, suspended = false
const selected = computed(() => cases.value.find(item => item.id === selectedId.value))
const row = computed(() => {
  const { id, projectId, projectName, scope, varSource, builtIn, systemConstant, varLabel, modelName, apiName, varCode, modelCode, apiCode } = props.owner
  return { type: props.kind, ownerId: id, id: selectedId.value, resourceName: varLabel || modelName || apiName,
    code: varCode || modelCode || apiCode, projectId, projectName, scope, varSource, builtIn, systemConstant }
})
const editable = computed(() => canEditCase(row.value))
const inputChanged = computed(() => selected.value && !sameCaseInput(props.params, selected.value.paramsJson))
const verdict = computed(() => {
  if (!selected.value || selected.value.invalid || inputChanged.value || props.outcome == null || props.outcome === '') return ''
  try {
    const result = typeof props.outcome === 'string' ? parseExactJson(props.outcome) : props.outcome
    return compareResourceCase(result, selected.value.expected) ? '通过' : '未通过'
  } catch { return '' }
})

function clearSelection() {
  selectedId.value = null
  emit('context', null)
}
async function select(id) {
  if (!id) return clearSelection()
  const ticket = loadId
  if (inputChanged.value && !await ElMessageBox.confirm('切换用例会替换尚未保存的输入，确定继续？', '未保存提醒',
    { confirmButtonText: '切换用例', cancelButtonText: '保留输入', type: 'warning' }).then(() => true, () => false)) return
  if (ticket !== loadId) return
  selectedId.value = id
  apply()
}
function apply() {
  if (!selected.value || selected.value.invalid) return emit('context', null)
  emit('context', selected.value.contextDefinitionId ?? null)
  emit('apply', stringifyExactJson(parseCaseInput(selected.value.paramsJson), 2))
}
function create() {
  if (!editable.value) return
  try {
    parseCaseInput(props.params)
    dialog.value.create(props.kind, row.value, { paramsJson: props.params, contextDefinitionId: selected.value?.contextDefinitionId,
      outcome: props.outcome })
  } catch (e) { ElMessage.error(e.message || '请先修正测试输入') }
}
async function saveInput() {
  if (!editable.value || !selected.value || selected.value.invalid || saving.value || !inputChanged.value) return
  const item = selected.value
  const ticket = loadId
  try {
    parseCaseInput(props.params)
    saving.value = true
    const submitted = props.params
    await saveResourceCaseInput(props.kind, props.owner.id, item.id, submitted, item.paramsJson)
    if (ticket !== loadId) return
    item.paramsJson = submitted
    emit('context', item.contextDefinitionId ?? null)
    ElMessage.success('用例输入已保存')
  } catch (e) { if (ticket === loadId) ElMessage.error(e.message || '保存用例失败') }
  finally { saving.value = false }
}
function readCase(item) {
  try {
    parseCaseInput(item.paramsJson)
    return { ...item, expected: parseCaseChecks(item.expectedJson) }
  } catch { return { ...item, invalid: true } }
}
function reloadCase(change) {
  if (change.type !== props.kind || String(change.ownerId) !== String(props.owner.id)) return
  load(change.removed ? null : change.id)
}
async function load(nextId = null, resume = false) {
  const ticket = ++loadId
  const previous = selected.value
  const preserveInput = resume && inputChanged.value
  error.value = false
  loading.value = true
  if (!resume) {
    if (previous) clearSelection()
    cases.value = []
  }
  try {
    const { data } = await request.get(props.endpoint, metadataResponse)
    if (ticket !== loadId) return
    cases.value = data.map(readCase)
    if (resume && (!previous || previous.id !== selectedId.value)) return
    const current = cases.value.find(item => String(item.id) === String(nextId))
    if (!current) {
      if (previous && resume) clearSelection()
      return
    }
    if (resume && current.paramsJson === previous.paramsJson && current.contextDefinitionId === previous.contextDefinitionId) return
    if (preserveInput) {
      clearSelection()
      ElMessage.warning('固定用例已更新，当前输入已保留。重新选择用例可载入最新值。')
      return
    }
    selectedId.value = current.id
    apply()
  } catch {
    if (ticket === loadId) {
      error.value = true
      if (selectedId.value != null) clearSelection()
    }
  } finally { if (ticket === loadId) loading.value = false }
}
watch(() => props.endpoint, () => load(), { immediate: true })
onDeactivated(() => { suspended = true; loadId++ })
onActivated(() => { if (suspended) { suspended = false; load(selectedId.value, true) } })
onBeforeUnmount(() => { loadId++ })
defineExpose({ clearSelection })
</script>

<style scoped>
.resource-test-cases { margin-block: 12px; padding: 10px 12px; background: var(--tianshu-bg-muted); border-radius: 4px; }
.case-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.case-actions .el-select { flex: 1 1 200px; min-width: 0; max-width: 340px; }
.case-actions .el-button { margin: 0; }
.field-help, .case-checks { font-size: 12px; color: var(--tianshu-text-secondary); }
.case-checks { max-height: 112px; overflow: auto; overflow-wrap: anywhere; margin: 8px 0 0; padding-left: 20px; line-height: 1.6; }
</style>
