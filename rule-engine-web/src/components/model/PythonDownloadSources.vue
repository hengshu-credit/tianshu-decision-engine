<template>
  <section class="sources" aria-label="环境下载源" :aria-busy="loading || saving">
    <span v-if="loading" role="status">正在读取下载源…</span>
    <el-form v-else-if="loaded" size="small" label-position="top" :disabled="saving" @submit.prevent="save">
      <el-form-item label="下载源">
        <el-select v-model="url" aria-label="下载源" clearable placeholder="使用部署默认源" @change="select">
          <el-option label="使用部署默认源" value="" />
          <el-option v-for="item in choices" :key="item.url" :label="item.name" :value="item.url" />
        </el-select>
        <small>{{ url || defaultUrl }}</small>
      </el-form-item>
      <el-form-item label="Trusted Host（可选）">
        <el-input v-model="trustedHost" aria-label="Trusted Host" clearable :disabled="!url"
          :placeholder="url ? '仅填写 ' + host + '，留空校验证书' : '默认源沿用部署配置'" />
      </el-form-item>
      <el-alert v-if="trustedHost" type="warning" :closable="false"
        title="该主机将跳过 TLS 证书校验。仅在已核实的可信网络使用。" />
      <div class="custom-title">
        <strong>自定义源</strong>
        <el-button :disabled="custom.length >= 20" @click="add">添加自定义源</el-button>
      </div>
      <div v-for="(item, i) in custom" :key="item.key" class="source-row">
        <el-input v-model="item.name" :aria-label="'源名称 ' + (i + 1)" maxlength="64" placeholder="源名称" />
        <el-input :model-value="item.url" :aria-label="'源地址 ' + (i + 1)" maxlength="512"
          placeholder="https://example.org/simple" @update:model-value="editUrl(item, $event)" />
        <div class="row-buttons">
          <el-button link type="primary" :disabled="!item.url.trim() || item.url === url" @click="select(item.url)">使用</el-button>
          <el-button link type="danger" @click="remove(i)">删除</el-button>
        </div>
      </div>
      <p>保存后用于本环境的版本查询和后续依赖构建。已登记的私有 Wheel 和专用软件源仍按部署设置优先使用。</p>
      <div class="actions">
        <el-button @click="select('')">恢复默认源</el-button>
        <el-button type="primary" native-type="submit" :loading="saving">保存下载源</el-button>
      </div>
    </el-form>
    <el-alert v-if="error" type="error" :closable="false" :title="error">
      <el-button v-if="!loaded" link @click="load">重试</el-button>
    </el-alert>
  </section>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getPythonDownloadSources, savePythonDownloadSources } from '@/api/pythonModel'

const props = defineProps({ environment: { type: Object, required: true } })
const emit = defineEmits(['saved'])
const loading = ref(false)
const loaded = ref(false)
const saving = ref(false)
const error = ref('')
const url = ref('')
const trustedHost = ref('')
const defaultUrl = ref('')
const presets = ref([])
const custom = ref([])
let sequence = 0
const choices = computed(() => [
  ...presets.value,
  ...custom.value.filter(item => item.name.trim() && item.url.trim()),
])
const host = computed(() => {
  try { return new URL(url.value).host } catch { return '当前源的主机名' }
})
function apply(data) {
  url.value = data.url || ''
  trustedHost.value = data.trustedHost || ''
  defaultUrl.value = data.defaultUrl
  presets.value = data.presets
  custom.value = data.custom.map(item => ({ ...item, key: ++sequence }))
  loaded.value = true
}
async function load() {
  loading.value = true
  error.value = ''
  try {
    apply((await getPythonDownloadSources(props.environment.id, props.environment.projectId)).data)
  } catch (cause) { error.value = cause.message || '下载源读取失败' }
  finally { loading.value = false }
}
function select(value) {
  url.value = value || ''
  trustedHost.value = ''
  error.value = ''
}
function add() {
  custom.value.push({ name: '', url: '', key: ++sequence })
}
function editUrl(item, value) {
  if (item.url && item.url === url.value) select(value)
  item.url = value
}
function remove(index) {
  const [item] = custom.value.splice(index, 1)
  if (url.value === item.url) select('')
}
async function save() {
  if (!loaded.value || saving.value) return
  error.value = ''
  const items = custom.value.map(item => ({ name: item.name.trim(), url: item.url.trim() }))
  if (items.some(item => !item.name || !item.url)) {
    error.value = '请填写每个自定义源的名称和地址'
    return
  }
  saving.value = true
  try {
    const result = await savePythonDownloadSources(props.environment.id, props.environment.projectId, {
      url: url.value.trim(), trustedHost: trustedHost.value.trim(), custom: items,
    })
    apply(result.data)
    emit('saved')
    ElMessage.success('下载源设置已保存')
  } catch (cause) { error.value = cause.message || '下载源保存失败' }
  finally { saving.value = false }
}
onMounted(load)
</script>

<style scoped>
.sources { container-type: inline-size; }
.sources :deep(.el-select) { width: 100%; }
.sources :deep(.el-form-item) { margin-bottom: 12px; }
small, p { color: var(--el-text-color-secondary); font-size: var(--el-font-size-small); overflow-wrap: anywhere; }
.custom-title, .actions, .row-buttons { display: flex; align-items: center; gap: 8px; }
.custom-title { justify-content: space-between; margin-block: 12px; }
.source-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 2.4fr) auto; gap: 8px; margin-bottom: 8px; }
.actions { justify-content: flex-end; margin-block: 12px; }
@container (max-width: 540px) {
  .source-row { grid-template-columns: minmax(0, 1fr) auto; }
  .source-row > :nth-child(2) { grid-row: 2; grid-column: 1 / -1; }
}
</style>
