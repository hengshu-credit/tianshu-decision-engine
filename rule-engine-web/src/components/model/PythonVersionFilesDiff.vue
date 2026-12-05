<template>
  <section class="version-files" aria-label="历史文件差异">
    <h3>包内文件差异</h3>
    <el-select v-if="changes.length" v-model="selected" size="small" filterable aria-label="比较历史文件" placeholder="选择变更文件">
      <el-option v-for="item in changes" :key="item.path" :label="item.state + ' · ' + item.path" :value="item.path" />
    </el-select>
    <p v-else>两个版本的包内文件摘要相同。</p>
    <template v-if="change">
      <el-descriptions border size="small" :column="1">
        <el-descriptions-item label="基准文件">{{ label(change.before) }}</el-descriptions-item>
        <el-descriptions-item label="对比文件">{{ label(change.after) }}</el-descriptions-item>
      </el-descriptions>
      <span v-if="loading" role="status">读取所选版本的文件内容…</span>
      <el-alert v-else-if="error" type="error" :closable="false" :title="error" />
      <monaco-diff-editor v-else-if="contents" :original="contents[0]" :modified="contents[1]" :language="language" :show-reference-decorations="false" />
    </template>
  </section>
</template>
<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { readPythonModelFile } from '@/api/pythonModel'
import { pythonFileLanguage } from '@/utils/pythonEditor'
import MonacoDiffEditor from '@/components/rule/versionDiff/MonacoDiffEditor.vue'
const props = defineProps({ modelId: { type: [String, Number], required: true }, left: { type: Object, required: true }, right: { type: Object, required: true } })
function fileMap(version) {
  const config = typeof version.modelConfig === 'string' ? JSON.parse(version.modelConfig) : version.modelConfig
  return new Map((config?.files || []).map(file => [file.path, file]))
}
const selected = ref('')
const contents = ref(null)
const error = ref('')
const loading = ref(false)
const changes = computed(() => {
  const left = fileMap(props.left), right = fileMap(props.right)
  return [...new Set([...left.keys(), ...right.keys()])].sort().filter(path => left.get(path)?.sha256 !== right.get(path)?.sha256)
    .map(path => ({ path, before: left.get(path), after: right.get(path), state: !right.has(path) ? '移除' : !left.has(path) ? '新增' : '修改' }))
})
const change = computed(() => changes.value.find(row => row.path === selected.value))
const language = computed(() => pythonFileLanguage(selected.value))
const label = file => file ? file.size + ' B · ' + file.sha256 : '此版本无此文件'
let sequence = 0
async function read(version, file) {
  if (!file) return ''
  const { data } = await readPythonModelFile(props.modelId, null, version.version, file.path)
  if (data?.sha256 !== file.sha256 || data.path !== file.path || typeof data.text !== 'string') throw new Error('历史文件与所选版本摘要不符')
  return data.text
}
watch(change, async item => {
  const request = ++sequence
  contents.value = null; loading.value = false; error.value = ''
  if (!item || !language.value || Math.max(item.before?.size || 0, item.after?.size || 0) > 524288) return
  loading.value = true
  try {
    const texts = await Promise.all([read(props.left, item.before), read(props.right, item.after)])
    if (request === sequence) contents.value = texts
  } catch (cause) { if (request === sequence) error.value = cause.message || '文件比较失败' }
  finally { if (request === sequence) loading.value = false }
})
onBeforeUnmount(() => { sequence++ })
</script>
<style scoped>
.version-files { display: grid; gap: 8px; margin-block: 12px; min-width: 0; }
.version-files h3, .version-files p { margin: 0; }
.version-files :deep(.el-descriptions__content) { overflow-wrap: anywhere; }
</style>
