<template>
  <div ref="panel" class="dependency-panel" :aria-busy="submitting">
    <slot />
    <el-tabs v-model="tab" @tab-change="clearError">
      <el-tab-pane label="依赖管理" name="manage">
        <div class="uiue-search-container uiue-filter-toolbar">
          <el-input v-model="query" clearable size="small" placeholder="搜索包名或版本" aria-label="搜索包名或版本" />
          <span>已安装 {{ environment.dependencies?.length || 0 }} 个包</span>
        </div>
        <el-form v-if="selected" class="change" size="small" :disabled="locked" @submit.prevent="submit">
          <strong>{{ labels[operation] }}依赖</strong>
          <span><code>{{ selected.name }}</code> {{ selected.version }}</span>
          <python-package-version v-if="operation === 'UPGRADE'" :key="selected.name + sourceRevision" v-model="version" :source-id="environment.id"
            :name="selected.name" :project-id="environment.projectId" :newer-than="selected.version" :disabled="locked" />
          <div class="buttons">
            <el-button @click="start('')">取消</el-button>
            <el-button :type="operation === 'REMOVE' ? 'danger' : 'primary'" :loading="submitting" native-type="submit">
              确认{{ labels[operation] }}
            </el-button>
          </div>
          <p>{{ hint }}</p>
          <el-alert v-if="error" type="error" :closable="false" :title="error" />
        </el-form>
        <el-table :data="filtered" border size="small" max-height="340" empty-text="没有匹配的依赖" row-key="name">
          <el-table-column v-if="compact" label="包名 / 版本" min-width="122">
            <template #default="{ row }">
              <div class="compact-package">{{ row.name }} {{ row.version || '未安装' }}
                <small>{{ row.sdk ? '平台 SDK · 随平台升级' : row.direct ? '直接依赖' : '间接依赖' }}</small>
              </div>
            </template>
          </el-table-column>
          <el-table-column v-else prop="name" label="包名" min-width="158" show-overflow-tooltip />
          <el-table-column v-if="!compact" label="版本" min-width="120" show-overflow-tooltip>
            <template #default="{ row }">{{ row.version || '未安装' }}</template>
          </el-table-column>
          <el-table-column v-if="!compact" label="直接依赖" min-width="118">
            <template #default="{ row }">
              <span v-if="row.sdk">平台 SDK · 随平台升级</span>
              <el-tooltip v-else-if="row.direct" :content="row.declarations.join('，')" placement="top">
                <el-tag size="small" type="success">是</el-tag>
              </el-tooltip>
              <span v-else>否</span>
            </template>
          </el-table-column>
          <el-table-column v-if="editable" label="操作" fixed="right" :width="compact ? 158 : operationColumnWidth(['重装','升级','移除'])"
            class-name="table-operation-column">
            <template #default="{ row }">
              <el-button v-if="row.version" link type="primary" :disabled="locked" @click="start('REINSTALL', row)">重装</el-button>
              <el-button v-if="row.version && !row.sdk" link type="primary" :disabled="locked" @click="start('UPGRADE', row)">升级</el-button>
              <el-button v-if="row.direct && !row.sdk" link type="danger" :disabled="locked" @click="start('REMOVE', row)">移除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <p>变更会构建独立版本。审批发布后可从原环境的“关联模型”迁移，当前模型继续使用原版本。</p>
      </el-tab-pane>
      <el-tab-pane v-if="editable" label="新增依赖" name="add" lazy>
        <el-radio-group v-model="mode" size="small" :disabled="locked" @change="clearError">
          <el-radio-button value="code">代码编辑器</el-radio-button>
          <el-radio-button value="form">表单填写</el-radio-button>
        </el-radio-group>
        <template v-if="mode === 'code'">
          <p>每行一个依赖，支持空行和 # 注释。例如 packaging==25.0 或 numpy&gt;=2,&lt;3。</p>
          <monaco-editor v-if="!editorFailed" v-model:value="requirements" language="plaintext" height="195px"
            :read-only="locked" :show-reference-decorations="false" :options="{ ariaLabel: '新增依赖清单', lineNumbers: 'on' }"
            @load-error="editorFailed = true" @update:value="clearError" />
          <el-input v-else v-model="requirements" aria-label="新增依赖清单" type="textarea" :rows="7" :disabled="locked" @input="clearError" />
        </template>
        <template v-else>
          <p>点击版本框可选版本，也可以输入版本号或区间。留空时安装最新兼容版。</p>
          <div v-for="(item, index) in formRows" :key="item.id" class="package-row">
            <el-input v-if="item.kind === 'literal'" v-model="item.raw" class="full-line" size="small"
              :disabled="locked" :aria-label="'依赖声明 ' + (index + 1)" @input="clearError" />
            <template v-else>
              <el-input v-model="item.name" size="small" :disabled="locked" :aria-label="'包名 ' + (index + 1)"
                placeholder="包名，如 pandas" maxlength="200" @input="clearError" />
              <python-package-version :key="sourceRevision" :source-id="environment.id" v-model="item.version" :name="item.name.split('[')[0]" :project-id="environment.projectId"
                :label="'版本 ' + (index + 1)" :disabled="locked" @update:model-value="clearError" />
              <small v-if="item.suffix?.trim()" class="suffix">{{ item.suffix }}</small>
            </template>
            <el-button link type="danger" :disabled="locked" @click="removeEntry(item)">删除</el-button>
          </div>
          <el-button size="small" :disabled="locked || formRows.length >= 200" @click="entries.push(newEntry())">添加一行</el-button>
        </template>
        <el-alert v-if="inputError || error" type="error" :closable="false" :title="inputError || error" />
        <div class="submit-row">
          <span>表单和代码编辑器同步更新，整批依赖构建为一个新版本。</span>
          <el-button size="small" type="primary" :loading="submitting" :disabled="locked" @click="submitAdd">确认新增</el-button>
        </div>
      </el-tab-pane>
      <el-tab-pane v-if="editable" label="下载源" name="sources" lazy>
        <python-download-sources :environment="environment" @saved="sourceRevision++" />
      </el-tab-pane>
      <slot name="more" />
    </el-tabs>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import MonacoEditor from '@/components/MonacoEditor.vue'
import { operationColumnWidth } from '@/utils/operationColumnWidth'
import { formatRequirementLine, parseRequirementLine } from '@/utils/pythonRequirements'
import PythonPackageVersion from './PythonPackageVersion.vue'
import PythonDownloadSources from './PythonDownloadSources.vue'

const props = defineProps({
  environment: { type: Object, required: true },
  editable: Boolean, disabled: Boolean, submitting: Boolean, error: { type: String, default: '' },
})
const tab = ref('manage')
const sourceRevision = ref(0)
const mode = ref('code')
const editorFailed = ref(false)
let entryId = 0
const newEntry = () => ({ id: ++entryId, name: '', version: '', placeholder: true })
const entries = ref([newEntry()])
const formRows = computed(() => entries.value.filter(item => item.kind !== 'note'))
const lines = computed(() => entries.value
  .filter(item => !item.placeholder || item.name.trim() || item.version.trim())
  .map(formatRequirementLine))
const requirements = computed({
  get: () => lines.value.join('\n'),
  set: text => {
    entries.value = text ? text.split(/\r\n?|\n/).map(raw => ({ id: ++entryId, ...parseRequirementLine(raw) })) : []
    if (!formRows.value.length) entries.value.push(newEntry())
  },
})
function removeEntry(item) {
  entries.value = entries.value.filter(entry => entry !== item)
  if (!formRows.value.length) entries.value.push(newEntry())
  clearError()
}
const emit = defineEmits(['submit', 'clear-error'])
const panel = ref(null)
const compact = ref(false)
let observer
onMounted(() => {
  if (typeof ResizeObserver !== 'function') return
  observer = new ResizeObserver(([entry]) => { compact.value = entry.contentRect.width < 680 })
  observer.observe(panel.value)
})
onBeforeUnmount(() => observer?.disconnect())
const locked = computed(() => !props.editable || props.disabled || props.submitting)
const query = ref('')
const operation = ref('')
const selected = ref(null)
const version = ref('')
const inputError = ref('')
const labels = { REINSTALL: '重装', UPGRADE: '升级', REMOVE: '移除' }
const hint = computed(() => {
  if (operation.value === 'REINSTALL') return '按原锁文件在新目录重装，所有包的版本保持不变。'
  if (operation.value === 'REMOVE') return '移除该包的直接声明及不再需要的依赖。其他包仍需要它时，会作为间接依赖保留。'
  if (operation.value === 'UPGRADE') return selected.value.direct
    ? '使用更高版本替换原版本约束。留空时由受管软件源解析最新兼容版本。'
    : '升级后该包会列为直接依赖，仍需满足上游包的版本要求。'
  return ''
})

const normalize = name => name.toLowerCase().replace(/[-_.]+/g, '-')
const rows = computed(() => {
  const packages = new Map()
  function entry(item) {
    const name = normalize(typeof item === 'string' ? item.match(/^[\w.-]+/)?.[0] || '' : item.name)
    if (!packages.has(name)) packages.set(name, { name, sdk: name === 'tianshu-model', declarations: [], direct: false, version: '' })
    return packages.get(name)
  }
  for (const raw of props.environment.requirements || []) {
    const row = entry(raw)
    row.direct = true
    row.declarations.push(typeof raw === 'string' ? raw : [raw.name, raw.version].filter(Boolean).join('=='))
  }
  for (const raw of props.environment.dependencies || []) {
    entry(raw).version = typeof raw === 'string' ? raw.split('==')[1] : raw.version
  }
  return Array.from(packages.values())
})
const filtered = computed(() => {
  const term = query.value.trim().toLowerCase()
  return rows.value.filter(row => row.name.includes(normalize(term)) || row.version?.toLowerCase().includes(term))
})
function clearError() {
  inputError.value = ''
  emit('clear-error')
}
function start(action, row = null) {
  if (locked.value) return
  clearError()
  operation.value = action
  selected.value = row
  version.value = ''
}

function submitAdd() {
  if (locked.value) return
  clearError()
  if (!lines.value.some(line => line.trim() && !line.trim().startsWith('#'))) {
    inputError.value = '请至少填写一项新增依赖'
    return
  }
  emit('submit', { operation: 'ADD', requirements: lines.value })
}
function submit() {
  if (!selected.value || locked.value) return
  clearError()
  emit('submit', { operation: operation.value, packageName: selected.value.name, version: version.value.trim() })
}
</script>

<style scoped>
.dependency-panel { margin-top: 12px; min-width: 0; overflow-wrap: anywhere; container-type: inline-size; }
.change, .submit-row { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
p, .submit-row span { color: var(--el-text-color-secondary); font-size: var(--el-font-size-small); margin: 12px 0; }
.uiue-filter-toolbar { padding-bottom: 12px; margin: 0 0 12px; font-size: var(--el-font-size-small); }
.uiue-filter-toolbar > .el-input { width: min(100%, 240px); }
.change { padding: 12px; margin-bottom: 12px; background: var(--el-fill-color-light); border-radius: var(--el-border-radius-base); }
.change .package-version { flex: 1 1 210px; }
.change p { width: 100%; margin: 0; }
.buttons { display: flex; flex-wrap: wrap; margin-left: auto; }
.compact-package { overflow-wrap: anywhere; white-space: normal; }
.compact-package small { display: block; color: var(--el-text-color-secondary); }
.package-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr) auto; align-items: start; gap: 12px; margin-bottom: 12px; }
.package-row .el-button { grid-column: 3; grid-row: 1; align-self: center; }
.full-line, .suffix { grid-column: 1 / 3; }
.suffix { color: var(--el-text-color-secondary); overflow-wrap: anywhere; }
.submit-row { justify-content: flex-end; margin-top: 12px; }
.dependency-panel :deep(.el-alert) { margin-block: 8px; }
@container (max-width: 520px) {
  .package-row { grid-template-columns: minmax(0, 1fr) auto; gap: 8px; }
  .package-row .package-version { grid-row: 2; }
  .full-line, .suffix { grid-column: 1; }
  .package-row .el-button { grid-area: 1 / 2 / 3; }
}
</style>
