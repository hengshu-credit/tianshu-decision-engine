<template>
  <el-drawer :model-value="visible" title="Python 代码片段" class="python-snippet-drawer" direction="rtl"
    size="min(480px, 100vw)" modal-class="python-snippets-overlay" append-to-body resizable destroy-on-close :show-close="false"
    :close-on-click-modal="!editing" :before-close="close" @open-auto-focus="search?.focus()">
    <template #header>
      <h3>{{ editing ? (form.id == null ? '新建片段' : '编辑片段') : 'Python 代码片段' }}</h3>
      <el-button v-if="!editing" size="small" type="primary" :disabled="busy" @click="edit(null)">
        <app-icon name="Plus" />新建片段
      </el-button>
      <button type="button" class="snippet-close" aria-label="关闭" title="关闭" :disabled="busy" @click="close()">
        <app-icon name="Close" />
      </button>
    </template>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <template v-if="!editing">
      <div class="snippet-controls">
        <el-input ref="search" v-model="query" clearable placeholder="名称、指令、依赖或代码" aria-label="搜索代码片段">
          <template #prefix><app-icon name="Search" /></template>
        </el-input>
        <el-select v-model="scope" clearable placeholder="所有范围" aria-label="片段作用范围">
          <el-option label="所有范围" value="" />
          <el-option v-for="(text,key) in scopes" :key="key" :label="text" :value="key" />
        </el-select>
      </div>
      <div class="snippet-summary" role="status">{{ filtered.length }} 个片段 · 点击卡片复制完整代码</div>
      <div ref="list" class="snippet-list">
        <article v-for="item in filtered" :key="item.key" class="snippet-card" :aria-label="item.detail">
          <button type="button" class="snippet-copy" :aria-label="'复制 ' + item.detail" @click="copy(item)">
            <span class="snippet-heading">
              <strong>{{ item.detail }}</strong>
              <span class="snippet-scope">{{ scopes[item.scope] }}{{ item.revision ? ' · v' + item.revision : '' }}</span>
              <span class="copy-label" :class="{ copied: copied === item.key }" aria-live="polite">
                <app-icon :name="copied === item.key ? 'Check' : 'CopyDocument'" />{{ copied === item.key ? '已复制' : '复制' }}
              </span>
            </span>
            <span v-if="item.dependency" class="snippet-dependency">依赖 {{ item.dependency }}</span>
            <pre>{{ item.plain }}</pre>
          </button>
          <div class="snippet-actions">
            <code :title="item.label">{{ item.label }}</code>
            <template v-if="item.scope !== 'SYSTEM'">
              <el-button size="small" link :disabled="busy" @click="edit(item)">编辑</el-button>
              <el-button size="small" link type="danger" :disabled="busy" @click="remove(item)">删除</el-button>
            </template>
            <el-button size="small" link type="primary" :disabled="busy" @click="$emit('insert', item)">插入编辑器</el-button>
          </div>
        </article>
        <el-empty v-if="!filtered.length" description="没有匹配的代码片段" :image-size="64" />
      </div>
    </template>
    <el-form v-else label-width="88px" size="small" :disabled="busy">
      <el-form-item label="范围"><el-radio-group v-model="form.scope" :disabled="form.id != null">
        <el-radio value="PERSONAL">个人</el-radio><el-radio value="PROJECT" :disabled="!projectId">当前项目</el-radio>
      </el-radio-group></el-form-item>
      <el-form-item label="名称" required><el-input v-model="form.name" aria-label="片段名称" /></el-form-item>
      <el-form-item label="快捷指令" required><el-input v-model="form.trigger" aria-label="片段快捷指令" /></el-form-item>
      <el-form-item label="正文" required>
        <code-input v-model="form.body" label="片段正文" language="python" :height="240"
          :options="{ tabSize: 4, detectIndentation: false, autoIndent: 'full', wordBasedSuggestions: false }"
          :completion-provider="completions" :hover-provider="pythonHover" :signature-help-provider="pythonSignatureHelp"
          @editor-ready="bindEditor">
          <template #actions>
            <el-button link type="primary" size="small" :disabled="!editor" aria-label="格式化片段正文"
              @click="editor.trigger('snippet', 'editor.action.formatDocument')">格式化</el-button>
          </template>
        </code-input>
      </el-form-item>
    </el-form>
    <template v-if="editing" #footer>
      <el-button :disabled="busy" @click="cancelEdit">取消编辑</el-button>
      <el-button type="primary" :loading="busy" :disabled="!form.name.trim() || !form.trigger.trim() || !form.body.trim()" @click="save">保存片段</el-button>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppIcon from '@/components/common/AppIcon.vue'
import CodeInput from '@/components/common/CodeInput.vue'
import { deletePythonSnippet, listPythonSnippets, writePythonSnippet } from '@/api/pythonModel'
import { plainPythonSnippet, pythonSnippets } from '@/utils/pythonEditor'
import { pythonCompletions, pythonHover, pythonSignatureHelp } from '@/utils/pythonIntelligence'
import { formatPackageFile } from '@/utils/packageFileFormatter'
import { copyPackageText } from '@/utils/copyPackageText'
const props = defineProps({ visible: Boolean, projectId: { type: [Number,String], default: null }, selectedText: { type: String, default: '' } })
const emit = defineEmits(['close','insert','completions'])
const scopes = { SYSTEM: '系统', PROJECT: '项目', PERSONAL: '个人' }
const query = ref('')
const scope = ref('')
const search = ref(null)
const list = ref(null)
const copied = ref('')
let copyTimer
const remote = ref([])
const error = ref('')
const busy = ref(false)
const editing = ref(false)
const initial = ref('')
const form = ref({})
const editor = shallowRef(null)
function completions(context) {
  return pythonCompletions(context, [...pythonSnippets, ...remote.value])
}
function bindEditor(view) {
  editor.value = view
  const model = view.getModel()
  const selector = { language: 'python', scheme: model.uri.scheme, pattern: model.uri.path }
  const formatter = window.monaco.languages.registerDocumentFormattingEditProvider(selector, {
    async provideDocumentFormattingEdits(target, _options, token) {
      if (target !== model || busy.value) return []
      const version = target.getVersionId()
      const current = () => !token.isCancellationRequested && editor.value === view && !busy.value && target.getVersionId() === version
      try {
        const text = await formatPackageFile('python', 'snippet.py', target.getValue(), target.getEOL())
        return current() ? [{ range: target.getFullModelRange(), text }] : []
      } catch (error) {
        if (current()) ElMessage.error(error.message || '片段格式化失败')
        return []
      }
    },
  })
  view.onDidDispose(() => { formatter.dispose(); if (editor.value === view) editor.value = null })
}
const system = pythonSnippets.map(item => ({ ...item, key: 'sys:' + item.label, scope: 'SYSTEM', plain: plainPythonSnippet(item.code) }))
const filtered = computed(() => {
  const term = query.value.trim().toLowerCase()
  return [...remote.value, ...system].filter(item => (!scope.value || item.scope === scope.value)
    && (!term || [item.detail, item.label, item.dependency, item.plain].join(' ').toLowerCase().includes(term)))
})
let sequence = 0
async function load() {
  const request = ++sequence
  try {
    const { data } = await listPythonSnippets(props.projectId)
    if (request !== sequence) return
    remote.value = (data || []).map(item => ({ ...item, key: 'stored:' + item.id, label: item.trigger, detail: item.name,
      code: item.body, plain: item.body, snippet: false, kind: 'SNIPPET' }))
    emit('completions', remote.value)
  } catch (cause) { if (request === sequence) error.value = cause.message || '片段目录读取失败' }
}
watch(() => [props.projectId, props.visible], ([id, visible], previous) => {
  if (!previous || id !== previous[0]) { remote.value = []; emit('completions', []); editing.value = false; sequence++ }
  if (visible) { error.value = ''; copied.value = ''; load() }
}, { immediate: true })
watch([query, scope], () => { if (list.value) list.value.scrollTop = 0 })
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
    await writePythonSnippet(id, { ...fields, name: fields.name.trim(), trigger: fields.trigger.trim(),
      ...(fields.scope === 'PROJECT' && { projectId: props.projectId }), ...(id != null && { revision }) })
    query.value = ''; scope.value = ''; await load()
    editing.value = false
  } catch (cause) { error.value = cause.message || '片段保存失败，编辑内容已保留' }
  finally { busy.value = false }
}
async function remove(item) {
  if (busy.value || item?.id == null || item.scope === 'SYSTEM') return
  try { await ElMessageBox.confirm('删除片段 ' + item.detail + '？', '删除片段', { type: 'warning', confirmButtonText: '删除片段', cancelButtonText: '取消' }) } catch { return }
  busy.value = true
  try { await deletePythonSnippet(item.id, item.revision); await load() }
  catch (cause) { error.value = cause.message || '删除失败' }
  finally { busy.value = false }
}
async function copy(item) {
  try {
    await copyPackageText(item.plain)
    clearTimeout(copyTimer)
    copied.value = item.key
    copyTimer = setTimeout(() => { copied.value = '' }, 1600)
  } catch { ElMessage.error('浏览器无法写入剪贴板，可选择预览代码后复制') }
}
onBeforeUnmount(() => { sequence++; clearTimeout(copyTimer) })
</script>
<style lang="scss">
.el-overlay.python-snippets-overlay {
  background: color-mix(in srgb, var(--tianshu-mask) 40%, transparent);
  backdrop-filter: none;
}
.python-snippet-drawer {
  min-width: min(320px, 100vw);
  max-width: 100vw;
  --el-drawer-padding-primary: 16px;
  --el-drawer-dragger-size: 8px;
  > .el-drawer__header { margin: 0; padding: 16px; gap: 12px; border-bottom: 1px solid var(--tianshu-border-subtle); }
  > .el-drawer__body { min-height: 0; display: flex; flex-direction: column; gap: 12px; }
  > .el-drawer__footer { padding: 16px; border-top: 1px solid var(--tianshu-border-subtle); }
  .el-form-item__content { min-width: 0; }
  h3 { margin: 0 auto 0 0; font-size: 16px; color: var(--tianshu-text-primary); }
  .snippet-close, .snippet-copy { border: 0; color: inherit; background: none; cursor: pointer; font: inherit; }
  .snippet-close { flex: none; display: grid; place-items: center; height: 28px; width: 28px; border-radius: 4px; }
  .snippet-close:hover { color: var(--tianshu-primary-text); background: var(--tianshu-bg-muted); }
  .snippet-controls, .snippet-actions, .snippet-heading, .copy-label { display: flex; align-items: center; gap: 8px; }
  .snippet-controls { flex-wrap: wrap; }
  .snippet-controls .el-input { flex: 1 1 200px; }
  .snippet-controls .el-select { flex: 1 0 100px; }
  .snippet-summary, .snippet-dependency { font-size: 12px; color: var(--tianshu-text-secondary); }
  .snippet-list { min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding-inline-end: 4px; }
  .snippet-card {
    border-radius: 8px;
    border: 1px solid var(--tianshu-border);
    background: var(--tianshu-bg-surface);
    overflow: hidden;
    &:hover, &:focus-within { border-color: var(--tianshu-primary-text); }
    + .snippet-card { margin-top: 12px; }
  }
  .snippet-copy { width: 100%; text-align: left; padding: 12px 12px 0; display: block; }
  .snippet-copy:focus-visible { outline: 2px solid var(--tianshu-primary-text); outline-offset: -2px; }
  .snippet-heading strong { overflow-wrap: anywhere; font-size: 14px; }
  .snippet-scope { background: var(--tianshu-bg-muted); color: var(--tianshu-text-secondary); padding: 2px 6px; border-radius: 4px; font-size: 12px; white-space: nowrap; }
  .copy-label { color: var(--tianshu-primary-text); margin-inline-start: auto; gap: 4px; font-size: 13px; white-space: nowrap; }
  .copy-label.copied { color: var(--tianshu-success-text); }
  .snippet-dependency { display: block; margin-top: 6px; overflow-wrap: anywhere; }
  pre, code { font: 13px/20px Consolas, monospace; }
  pre { margin: 10px 0 0; padding: 10px; white-space: pre-wrap; overflow-wrap: anywhere; max-height: 140px; overflow: auto;
    user-select: text; background: var(--tianshu-bg-soft); color: var(--tianshu-text-primary); border-radius: 4px; }
  .snippet-actions { padding: 6px 12px; }
  .snippet-actions code { margin-inline-end: auto; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: var(--tianshu-text-secondary); }
  .snippet-actions .el-button + .el-button { margin-inline-start: 0; }
}
</style>
