<template>
  <el-dialog :model-value="visible" title="Python 代码片段" width="min(800px, 94vw)" :close-on-click-modal="false" :before-close="close">
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <template v-if="!editing">
      <div class="snippet-controls">
        <el-input v-model="query" clearable placeholder="搜索名称、指令或依赖" aria-label="搜索代码片段" />
        <el-select v-model="scope" clearable placeholder="所有范围" aria-label="片段作用范围">
          <el-option v-for="(text,key) in scopes" :key="key" :label="text" :value="key" />
        </el-select>
        <el-button size="small" :disabled="busy" @click="edit(null)">新建片段</el-button>
      </div>
      <el-select v-model="chosen" filterable aria-label="选择代码片段" class="snippet-picker">
        <el-option v-for="item in filtered" :key="item.key" :value="item.key" :label="item.label + ' · ' + item.detail + ' · ' + scopes[item.scope]" />
      </el-select>
      <template v-if="selected">
        <div class="snippet-controls"><span>{{ scopes[selected.scope] }}{{ selected.revision ? ' · 修订 ' + selected.revision : '' }}</span>
          <template v-if="selected.scope !== 'SYSTEM'"><el-button size="small" :disabled="busy" @click="edit(selected)">编辑</el-button>
            <el-button size="small" plain type="danger" :disabled="busy" @click="remove">删除</el-button></template>
        </div>
        <p v-if="selected.dependency">需要环境依赖 {{ selected.dependency }}</p>
        <pre>{{ selected.snippet ? plainPythonSnippet(selected.code) : selected.code }}</pre>
      </template>
    </template>
    <el-form v-else label-width="88px" size="small" :disabled="busy">
      <el-form-item label="范围"><el-radio-group v-model="form.scope" :disabled="form.id != null">
        <el-radio value="PERSONAL">个人</el-radio><el-radio value="PROJECT" :disabled="!projectId">当前项目</el-radio>
      </el-radio-group></el-form-item>
      <el-form-item label="名称" required><el-input v-model="form.name" aria-label="片段名称" /></el-form-item>
      <el-form-item label="快捷指令" required><el-input v-model="form.trigger" aria-label="片段快捷指令" /></el-form-item>
      <el-form-item label="正文" required><el-input v-model="form.body" type="textarea" :rows="10" aria-label="片段正文" /></el-form-item>
    </el-form>
    <template #footer>
      <template v-if="editing"><el-button :disabled="busy" @click="cancelEdit">取消编辑</el-button>
        <el-button type="primary" :loading="busy" :disabled="!form.name.trim() || !form.trigger.trim() || !form.body.trim()" @click="save">保存片段</el-button></template>
      <template v-else><el-button @click="close()">关闭</el-button>
        <el-button :disabled="!selected" @click="copy">复制</el-button><el-button type="primary" :disabled="!selected" @click="$emit('insert', selected)">插入编辑器</el-button></template>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deletePythonSnippet, listPythonSnippets, writePythonSnippet } from '@/api/pythonModel'
import { plainPythonSnippet, pythonSnippets } from '@/utils/pythonEditor'
const props = defineProps({ visible: Boolean, projectId: { type: [Number,String], default: null }, selectedText: { type: String, default: '' } })
const emit = defineEmits(['close','insert','completions'])
const scopes = { SYSTEM: '系统', PROJECT: '项目', PERSONAL: '个人' }
const query = ref('')
const scope = ref('')
const chosen = ref('sys:ts-model')
const remote = ref([])
const error = ref('')
const busy = ref(false)
const editing = ref(false)
const initial = ref('')
const form = ref({})
const system = pythonSnippets.map(item => ({ ...item, key: 'sys:' + item.label, scope: 'SYSTEM' }))
const filtered = computed(() => {
  const term = query.value.trim().toLowerCase()
  return [...system, ...remote.value].filter(item => (!scope.value || item.scope === scope.value)
    && [item.detail,item.label,item.dependency].join(' ').toLowerCase().includes(term))
})
const selected = computed(() => filtered.value.find(item => item.key === chosen.value))
let sequence = 0
async function load() {
  const request = ++sequence
  try {
    const { data } = await listPythonSnippets(props.projectId)
    if (request !== sequence) return
    remote.value = (data || []).map(item => ({ ...item, key: 'stored:' + item.id, label: item.trigger, detail: item.name, code: item.body, snippet: false, kind: 'SNIPPET' }))
    emit('completions', remote.value)
  } catch (cause) { if (request === sequence) error.value = cause.message || '片段目录读取失败' }
}
watch(() => [props.projectId, props.visible], ([id, visible], previous) => {
  if (!previous || id !== previous[0]) { remote.value = []; emit('completions', []); editing.value = false; sequence++ }
  if (visible) { error.value = ''; load() }
}, { immediate: true })
watch(filtered, items => { if (!items.some(item => item.key === chosen.value)) chosen.value = items[0]?.key || '' })
function edit(item) {
  form.value = item ? { id: item.id, revision: item.revision, scope: item.scope, name: item.name, trigger: item.trigger, body: item.body }
    : { scope: 'PERSONAL', name: '', trigger: '', body: props.selectedText }
  initial.value = JSON.stringify(form.value); editing.value = true; error.value = ''
}
async function cancelEdit() {
  if (busy.value) return false
  if (editing.value && initial.value !== JSON.stringify(form.value)) {
    try { await ElMessageBox.confirm('放弃尚未保存的片段修改？', '放弃修改', { type: 'warning' }) } catch { return false }
  }
  editing.value = false; form.value = {}; error.value = ''; return true
}
async function close(done) { if (await cancelEdit()) { emit('close'); if (typeof done === 'function') done() } }
async function save() {
  if (busy.value || !editing.value || !form.value.body.trim()) return
  busy.value = true; error.value = ''
  const { id, revision, ...fields } = form.value
  try {
    const { data } = await writePythonSnippet(id, { ...fields, name: fields.name.trim(), trigger: fields.trigger.trim(),
      ...(fields.scope === 'PROJECT' && { projectId: props.projectId }), ...(id != null && { revision }) })
    query.value = ''; scope.value = ''; await load()
    chosen.value = 'stored:' + (data?.id ?? id)
    editing.value = false
  } catch (cause) { error.value = cause.message || '片段保存失败，编辑内容已保留' }
  finally { busy.value = false }
}
async function remove() {
  const item = selected.value
  if (busy.value || item?.id == null || item.scope === 'SYSTEM') return
  try { await ElMessageBox.confirm('删除片段 ' + item.detail + '？', '删除片段', { type: 'warning', confirmButtonText: '删除片段', cancelButtonText: '取消' }) } catch { return }
  busy.value = true
  try { await deletePythonSnippet(item.id, item.revision); await load() }
  catch (cause) { error.value = cause.message || '删除失败' }
  finally { busy.value = false }
}
async function copy() {
  if (!selected.value) return
  try { await navigator.clipboard.writeText(selected.value.snippet ? plainPythonSnippet(selected.value.code) : selected.value.code); ElMessage.success('已复制代码片段') }
  catch { error.value = '浏览器无法写入剪贴板，可选择预览代码后复制' }
}
onBeforeUnmount(() => { sequence++ })
</script>
<style scoped>
.snippet-controls { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.snippet-controls .el-input { flex: 1 1 180px; }.snippet-controls .el-select { flex: 0 1 130px; }
.snippet-picker { margin-block: 12px; }
pre { overflow: auto; overflow-wrap: anywhere; max-height: 360px; padding: 12px; white-space: pre-wrap; background: var(--tianshu-bg-muted); }
</style>
