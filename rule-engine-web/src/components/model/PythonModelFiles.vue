<template>
  <section class="python-files" :class="{ 'python-files--fullscreen': fullscreen }" aria-label="模型文件与代码" @keydown.esc.capture="exitFullscreen">
    <div class="file-toolbar">
      <template v-if="canWrite">
        <el-button size="small" @click="addFile">新建文件</el-button>
        <el-button size="small" @click="openUpload(false)">上传文件</el-button>
        <el-button size="small" @click="previewAdapter">快捷改造</el-button>
        <el-button size="small" :disabled="!textEditable || language !== 'python'" @click="openSnippets">代码片段</el-button>
      </template>
      <el-button v-else-if="editable && !draft" size="small" type="primary" @click="$emit('create-draft')">创建编辑草稿</el-button>
      <slot name="history" />
      <span class="file-status" role="status">{{ draft ? '草稿 #' + draft.id : '版本 ' + version + ' · 只读' }}</span>
      <el-tag v-if="dirty" size="small" type="warning">{{ changes.length }} 项待保存</el-tag>
      <el-button v-if="canWrite" type="primary" size="small" :disabled="!dirty || uploading" :loading="saving" @click="save">保存至草稿</el-button>
      <el-button v-if="dirty" size="small" :disabled="saving" @click="discard">放弃本地修改</el-button>
      <el-button size="small" class="file-fullscreen" :aria-pressed="fullscreen" @click="toggleFullscreen">
        <el-icon><el-icon-full-screen /></el-icon>{{ fullscreen ? '退出全屏' : '全屏' }}
      </el-button>
    </div>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <div class="file-layout">
      <div class="file-tree">
        <el-input v-model="filter" size="small" clearable aria-label="查找包内文件" placeholder="按文件路径查找" />
        <el-tree v-if="tree.length" :data="tree" node-key="path" :current-node-key="path" highlight-current
          :default-expanded-keys="[...expanded]" @node-expand="node => expanded.add(node.path)" @node-collapse="node => expanded.delete(node.path)"
          @node-click="node => node.file && selectFile(node.path)">
          <template #default="{ data }"><span :title="data.path">{{ data.label }}</span>
            <el-tag v-if="data.file?.status" size="small" type="info">{{ data.file.status }}</el-tag>
          </template>
        </el-tree>
        <el-empty v-else description="没有匹配的文件" :image-size="48" />
      </div>
      <section class="file-content" :aria-busy="reading">
        <template v-if="selected">
          <div class="file-toolbar">
            <strong class="file-path">{{ path }}</strong>
            <template v-if="canWrite && textReady && language === 'python' && !editorFailed">
              <el-button size="small" :disabled="!textEditable || !editorReady" :loading="formatting" @click="$refs.editor.format()">格式化</el-button>
              <el-button size="small" :disabled="!textEditable || !editorReady" @click="showSuggestions">代码提示</el-button>
            </template>
            <el-button v-if="canWrite && !selected.status" size="small" @click="openUpload(true)">替换</el-button>
            <el-button v-if="canWrite && !selected.status" size="small" @click="moveFile">移动</el-button>
            <el-button v-if="canWrite && !selected.status" size="small" type="danger" plain @click="removeFile">移除</el-button>
            <el-button v-if="canDownload && !selected.status" size="small" data-action="download-python-file" @click="download">下载</el-button>
            <el-button v-if="textEditable && dirty && pending[path]?.text !== undefined" size="small" @click="diffVisible = true">查看差异</el-button>
          </div>
          <p v-if="reading" role="status">正在读取文件…</p>
          <template v-else-if="textReady">
            <monaco-editor v-if="!editorFailed" ref="editor" :key="path" :value="buffer" :language="language" :read-only="!textEditable"
              :show-reference-decorations="false" v-bind="editorBindings" :height="fullscreen ? '100%' : '370px'"
              @editor-ready="onEditorReady" @update:value="editText" @load-error="editorFailed = true" />
            <el-input v-else class="file-fallback" :model-value="buffer" type="textarea" :readonly="!textEditable" :rows="16" aria-label="模型文件编辑器" @update:model-value="editText" />
            <small>
              UTF-8 · {{ language }}
              <template v-if="language === 'python' && editorReady">
                · 悬停查看说明<span v-if="canWrite"> · Ctrl+Space 补全 · 输入左括号查看参数</span>
              </template>
            </small>
          </template>
          <el-descriptions v-else :column="1" size="small" border>
            <el-descriptions-item label="文件大小">{{ selected.size }} B</el-descriptions-item>
            <el-descriptions-item label="SHA-256"><code>{{ selected.sha256 || '待保存' }}</code></el-descriptions-item>
            <el-descriptions-item label="预览">{{ selected.status ? selected.status : '此文件提供元信息与下载' }}</el-descriptions-item>
          </el-descriptions>
        </template>
        <el-empty v-else description="从目录选择文件查看内容" :image-size="64" />
      </section>
    </div>
    <el-dialog v-model="uploadVisible" title="更新包内文件" width="min(640px, 94vw)" :close-on-click-modal="false" :before-close="done => { if (!uploading) done() }">
      <el-form label-width="100px" size="small" :disabled="uploading">
        <el-form-item label="目标路径" required><el-input v-model="uploadPath" aria-label="包内目标路径" placeholder="例如 models/score.bin" /></el-form-item>
        <el-form-item label="来源"><el-radio-group v-model="source">
          <el-radio value="LOCAL">本地上传</el-radio><el-radio v-if="sftp" value="SFTP">内置 SFTP</el-radio>
        </el-radio-group></el-form-item>
        <el-form-item v-if="source === 'LOCAL'" label="文件"><input type="file" aria-label="选取文件内容" @change="uploadFile = $event.target.files?.[0]" /></el-form-item>
        <el-form-item v-else label="SFTP 路径">
          <el-input v-model.trim="sftpPath" aria-label="SFTP 路径" placeholder="个人上传目录中的相对路径">
            <template #append><el-button @click="$refs.sftpDialog.open()">浏览文件</el-button></template>
          </el-input>
          <sftp-dialog ref="sftpDialog" @select="sftpPath = $event" />
        </el-form-item>
        <el-progress v-if="uploading" :percentage="progress" />
        <el-alert v-if="uploadError" type="error" :closable="false" :title="uploadError" />
      </el-form>
      <template #footer><el-button :disabled="uploading" @click="uploadVisible = false">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="stageUpload">加入本次修改</el-button></template>
    </el-dialog>
    <el-dialog v-model="diffVisible" title="文件修改差异" width="min(1000px, 94vw)" destroy-on-close>
      <monaco-diff-editor :original="original" :modified="buffer" :language="language" :show-reference-decorations="false" />
      <template #footer><el-button @click="diffVisible = false">关闭</el-button></template>
    </el-dialog>
    <el-dialog v-model="adapterVisible" title="快捷改造 · 接入适配器" width="min(1000px, 94vw)" destroy-on-close>
      <p>从 {{ config.entrypoint?.target }} 生成 tianshu_adapter.py。同时更新草稿入口，保留原函数签名与调用参数。</p>
      <el-checkbox-group v-if="config.entrypoint?.kind === 'FUNCTION'" v-model="declarations" @change="refreshAdapter">
        <el-checkbox value="input">生成输入声明</el-checkbox><el-checkbox value="output">生成输出声明</el-checkbox>
      </el-checkbox-group>
      <el-alert v-if="adapterError" :title="adapterError" type="warning" :closable="false" />
      <monaco-diff-editor original="" :modified="adapter" language="python" :show-reference-decorations="false" />
      <template #footer><el-button @click="adapterVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!!adapterError" @click="applyAdapter">将适配器与入口加入修改</el-button></template>
    </el-dialog>
    <python-snippet-library v-if="canWrite" :visible="snippetsVisible" :project-id="projectId" :selected-text="snippetSelection"
      @close="snippetsVisible = false" @insert="insertSnippet" @completions="customSnippets = $event" />
  </section>
</template>

<script>
import { FullScreen as ElIconFullScreen } from '@element-plus/icons-vue'
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import MonacoEditor from '@/components/MonacoEditor.vue'
import MonacoDiffEditor from '@/components/rule/versionDiff/MonacoDiffEditor.vue'
import PythonSnippetLibrary from './PythonSnippetLibrary.vue'
import { downloadPythonModelFile, readPythonModelFile, savePythonModelFiles, stagePythonModelFile } from '@/api/pythonModel'
import { packageTree, plainPythonSnippet, pythonAdapter, pythonFileLanguage, pythonSnippets } from '@/utils/pythonEditor'
import { hasPermission } from '@/security/permissionState'
import { pythonCompletions, pythonHover, pythonSignatureHelp } from '@/utils/pythonIntelligence'

const status = { ADD_FILE: '新增', ADD_TEXT: '新增', REPLACE_FILE: '替换', REPLACE_TEXT: '修改', MOVE: '移动', REMOVE: '移除' }
const validPath = value => typeof value === 'string' && value.length > 0 && value.length <= 1024
  && !value.includes('\\') && !value.includes(':') && !Array.from(value).some(char => char.charCodeAt(0) < 32)
  && value.split('/').every(part => part && part !== '.' && part !== '..')
const operationId = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, '0')).join('')
export default {
  name: 'PythonModelFiles',
  components: { ElIconFullScreen, SftpDialog, MonacoEditor, MonacoDiffEditor, PythonSnippetLibrary },
  props: {
    modelId: { type: [Number, String], required: true }, config: { type: Object, required: true }, draft: { type: Object, default: null },
    version: { type: [Number, String], default: null }, projectId: { type: [Number, String], default: null }, editable: Boolean, sftp: Boolean,
  },
  emits: ['saved', 'create-draft', 'dirty', 'busy'],
  data() { return {
    fullscreen: false, editorReady: false, formatting: false,
    path: '', filter: '', expanded: new Set(), pending: Object.create(null), originals: Object.create(null), revision: null,
    revisionTree: null, operation: null, entrypoint: null, reading: false, saving: false, error: '', request: 0, editorFailed: false,
    uploadVisible: false, uploadPath: '', uploadFile: null, source: 'LOCAL', sftpPath: '', uploading: false, uploadError: '', progress: 0,
    diffVisible: false, adapterVisible: false, adapter: '', adapterError: '', declarations: [], snippetsVisible: false, snippetSelection: '', customSnippets: [],
  } },
  computed: {
    identity() { return [this.modelId, this.draft ? 'draft-' + this.draft.id : 'version-' + this.version].join('/') },
    canWrite() { return Boolean(this.editable && this.draft?.id && this.draft?.snapshotDigest) },
    canDownload() { return hasPermission('model:python-code') && hasPermission('model:download', { projectId: this.projectId }) },
    changes() { return Object.values(this.pending) },
    dirty() { return this.changes.length > 0 },
    files() {
      const files = new Map((this.config.files || []).map(file => [file.path, file]))
      for (const change of this.changes) files.set(change.path, { ...files.get(change.path), path: change.path, status: status[change.op] })
      return [...files.values()]
    },
    tree() { return packageTree(this.files.filter(file => file.path.toLowerCase().includes(this.filter.toLowerCase()))) },
    selected() { return this.files.find(file => file.path === this.path) || null },
    language() { return pythonFileLanguage(this.path) || 'plaintext' },
    textReady() { return Boolean(this.originals[this.path]) && (!this.pending[this.path] || ['ADD_TEXT','REPLACE_TEXT'].includes(this.pending[this.path].op)) },
    textEditable() { return this.canWrite && this.textReady && !this.saving && !this.uploading },
    original() { return this.originals[this.path]?.text ?? '' },
    buffer() { return this.pending[this.path]?.text ?? this.original },
    editorBindings() {
      const options = { ariaLabel: '模型文件编辑器' }
      if (this.language !== 'python') return { options }
      return {
        options: { ...options, tabSize: 4, wordBasedSuggestions: false },
        completionProvider: this.suggestPython, hoverProvider: pythonHover, signatureHelpProvider: pythonSignatureHelp,
      }
    },
  },
  watch: {
    identity(after, before) {
      const selected = after.split('/')[0] === before.split('/')[0] ? this.path : ''
      this.reset()
      if (selected && this.files.some(item => item.path === selected)) this.$nextTick(() => this.selectFile(selected))
    },
    dirty(value) { this.$emit('dirty', value) },
    saving(value) { this.$emit('busy', value || this.uploading) },
    uploading(value) { this.$emit('busy', value || this.saving) },
    'config.fileTreeDigest'() { if (!this.dirty && !this.saving) this.reset() },
    'config.treeDigest'() { if (!this.dirty && !this.saving) this.reset() },
  },
  beforeUnmount() { this.request++ },
  methods: {
    suggestPython(context) {
      return this.textEditable ? pythonCompletions(context, [...pythonSnippets, ...this.customSnippets]) : []
    },
    showSuggestions() {
      const editor = this.$refs.editor.getEditor()
      editor.focus()
      editor.trigger('python-files', 'editor.action.triggerSuggest')
    },
    onEditorReady(editor) {
      this.editorReady = true
      editor.onDidDispose(() => { this.editorReady = false; this.formatting = false })
      if (this.language !== 'python' || !this.canWrite) return
      const model = editor.getModel()
      const provider = window.monaco.languages.registerDocumentFormattingEditProvider({
        language: 'python', scheme: model.uri.scheme, pattern: model.uri.path,
      }, {
        provideDocumentFormattingEdits: async (target, options, token) => {
          if (target !== model || !this.textEditable || this.formatting) return []
          const current = () => !token.isCancellationRequested && this.textEditable && this.$refs.editor?.getEditor() === editor
          this.formatting = true
          try {
            const { formatPython } = await import('@/utils/pythonFormatter')
            if (!current()) return []
            const source = model.getValue()
            const text = await formatPython(source)
            if (!current()) return []
            if (source === text) { this.$message.info('当前文件已符合格式规范'); return [] }
            return [{ range: model.getFullModelRange(), text }]
          } catch (cause) {
            if (current()) this.$message.error('格式化失败，原文已保留。' + cause.message)
            return []
          } finally {
            if (this.$refs.editor?.getEditor() === editor) this.formatting = false
          }
        },
      })
      editor.onDidDispose(() => provider.dispose())
    },
    toggleFullscreen() {
      this.fullscreen = !this.fullscreen
      if (!this.fullscreen || this.selected || this.filter) return
      const module = this.config.entrypoint?.target?.split(':')[0]?.replaceAll('.', '/')
      if (!module) return
      const entry = [module + '.py', module + '/__init__.py'].find(path =>
        this.files.some(file => file.path === path && !file.status && file.size <= 524288))
      if (!entry) return
      for (let i = entry.indexOf('/'); i >= 0; i = entry.indexOf('/', i + 1)) this.expanded.add(entry.slice(0, i))
      this.selectFile(entry)
    },
    exitFullscreen(event) {
      if (!this.fullscreen || event.defaultPrevented || event.isComposing || this.uploadVisible || this.diffVisible || this.adapterVisible || this.snippetsVisible) return
      if (this.$el.querySelector('.suggest-widget.visible, .find-widget.visible, .rename-box.visible, .parameter-hints-widget.visible')) return
      this.fullscreen = false
    },
    async reloadDraft(draft, path) {
      const identity = this.identity
      this.reset()
      this.$emit('saved', draft)
      await this.$nextTick()
      // 保存已完成，重新读取当前文件不应阻塞模型测试与发布。
      if (this.identity === identity && path && this.files.some(file => file.path === path)) void this.selectFile(path)
    },
    reset() {
      this.request++; this.path = ''; this.error = ''; this.reading = false
      this.pending = Object.create(null); this.originals = Object.create(null); this.entrypoint = null
      this.revision = null; this.operation = null; this.diffVisible = false; this.adapterVisible = false; this.uploadVisible = false; this.snippetsVisible = false
    },
    async selectFile(path) {
      const request = ++this.request
      this.path = path; this.error = ''; this.reading = false; this.editorFailed = false
      const file = this.selected
      if (!file || Object.hasOwn(this.originals, path) || file.status || !pythonFileLanguage(path) || file.size > 524288) return
      this.reading = true
      try {
        const { data } = await readPythonModelFile(this.modelId, this.draft?.id || null, this.version, path)
        if (request !== this.request) return
        if (data?.path !== path || data?.sha256 !== file.sha256 || typeof data.text !== 'string') throw new Error('文件内容与所选修订不一致，请刷新')
        this.originals[path] = data
      } catch (cause) { if (request === this.request) this.error = cause.message || '读取文件失败' }
      finally { if (request === this.request) this.reading = false }
    },
    stage(change) {
      if (!this.canWrite || this.saving) return
      if (!this.dirty) { this.revision = this.draft.snapshotDigest; this.revisionTree = this.config.fileTreeDigest || this.config.treeDigest }
      this.operation = null; this.error = ''; this.pending[change.path] = change
    },
    editText(text) {
      if (!this.textEditable) return
      const path = this.path
      const previous = this.pending[path]
      if (text === this.original && previous?.op !== 'ADD_TEXT') { delete this.pending[path]; this.operation = null; return }
      this.stage(previous?.op === 'ADD_TEXT' ? { ...previous, text } : { op: 'REPLACE_TEXT', path, text, expectedOldSha256: this.originals[path].sha256 })
    },
    nameInUse(path) { return this.files.some(file => file.path === path) || this.changes.some(change => change.target === path) },
    async promptPath(title, current = '') {
      try {
        const result = await this.$prompt('填写包内相对路径，目录以 / 分隔。', title, { inputValue: current,
          inputValidator: path => validPath(path) && !this.nameInUse(path) || '请输入未被占用的有效相对路径' })
        return result.value
      } catch { return null }
    },
    async addFile() {
      if (!this.canWrite) return
      const path = await this.promptPath('新建文本文件')
      if (!path) return
      this.originals[path] = { text: '' }; this.stage({ op: 'ADD_TEXT', path, text: '' }); await this.selectFile(path)
    },
    async moveFile() {
      const file = this.selected
      if (!this.canWrite || !file || file.status) return
      const target = await this.promptPath('移动或重命名文件', file.path)
      if (target) this.stage({ op: 'MOVE', path: file.path, target, expectedOldSha256: file.sha256 })
    },
    async removeFile() {
      const file = this.selected
      if (!this.canWrite || !file || file.status) return
      try { await this.$confirm('将 ' + file.path + ' 加入本次草稿移除清单？', '移除文件', { type: 'warning' }) } catch { return }
      this.stage({ op: 'REMOVE', path: file.path, expectedOldSha256: file.sha256 })
    },
    openUpload(replace, source = 'LOCAL') {
      if (!this.canWrite) return
      this.uploadPath = replace ? this.path : ''; this.uploadFile = null; this.source = source
      this.sftpPath = ''; this.uploadError = ''; this.progress = 0; this.uploadVisible = true
    },
    async stageUpload() {
      if (!this.canWrite || this.uploading) return
      const path = this.uploadPath
      this.uploadError = ''
      if (!validPath(path) || this.pending[path] || this.changes.some(c => c.target === path)) { this.uploadError = '请选择有效且未被其他修改占用的包内路径'; return }
      if (this.source === 'SFTP' ? !this.sftp || !this.sftpPath : !this.uploadFile) { this.uploadError = '请提供来源文件'; return }
      const file = this.files.find(f => f.path === path)
      const form = new FormData()
      if (this.source === 'SFTP') form.append('sftpPath', this.sftpPath)
      else form.append('file', this.uploadFile)
      const identity = this.identity
      this.uploading = true
      try {
        const { data } = await stagePythonModelFile(this.modelId, this.draft.id, form, event => {
          if (event.total && identity === this.identity) this.progress = Math.round(100 * event.loaded / event.total)
        })
        if (identity !== this.identity) return
        if (!data?.uploadId) throw new Error('服务端未返回上传对象')
        this.stage({ op: file ? 'REPLACE_FILE' : 'ADD_FILE', path, uploadId: data.uploadId, ...(file && { expectedOldSha256: file.sha256 }) })
        this.uploadVisible = false; await this.selectFile(path)
      } catch (cause) { this.uploadError = cause.message || '暂存上传失败' }
      finally { this.uploading = false }
    },
    async download() {
      if (!this.canDownload || !this.selected || this.selected.status) return
      const path = this.path
      try {
        const response = await downloadPythonModelFile(this.modelId, this.draft?.id, this.version, path)
        const url = URL.createObjectURL(response.data)
        const link = document.createElement('a'); link.href = url; link.download = path.split('/').at(-1); link.click()
        setTimeout(() => URL.revokeObjectURL(url), 1000)
      } catch (cause) { this.error = cause.message || '下载失败' }
    },
    previewAdapter(directions = []) {
      if (!this.canWrite) return
      try {
        if (this.nameInUse('tianshu_adapter.py')) throw new Error('tianshu_adapter.py 已存在，请先核对现有适配器')
        this.declarations = Array.isArray(directions) ? directions : []
        this.refreshAdapter(); this.adapterVisible = true
      } catch (cause) { this.error = cause.message }
    },
    refreshAdapter() {
      try { this.adapter = pythonAdapter(this.config.entrypoint, this.config, this.declarations); this.adapterError = '' }
      catch (cause) { this.adapter = ''; this.adapterError = cause.message }
    },
    async applyAdapter() {
      if (!this.canWrite || !this.adapterVisible || this.adapterError || this.nameInUse('tianshu_adapter.py')) return
      const path = 'tianshu_adapter.py'
      this.originals[path] = { text: '' }
      this.stage({ op: 'ADD_TEXT', path, text: this.adapter })
      this.entrypoint = { ...this.config.entrypoint, target: 'tianshu_adapter:' + (this.config.entrypoint.kind === 'FACTORY' ? 'create_model' : 'predict') }
      this.adapterVisible = false; await this.selectFile(path)
    },
    openSnippets() {
      const editor = this.$refs.editor?.getEditor?.()
      this.snippetSelection = editor?.getModel()?.getValueInRange(editor.getSelection()) || ''
      this.snippetsVisible = true
    },
    insertSnippet(snippet) {
      if (!this.textEditable || !snippet) return
      const editor = this.$refs.editor?.getEditor?.()
      if (editor) {
        editor.focus()
        if (snippet.snippet) editor.trigger('python-snippets', 'editor.action.insertSnippet', { snippet: snippet.code })
        else { editor.pushUndoStop(); editor.executeEdits('python-snippets', [{ range: editor.getSelection(), text: snippet.code }]); editor.pushUndoStop() }
      } else this.editText(this.buffer + (this.buffer.endsWith('\n') || !this.buffer ? '' : '\n') + (snippet.snippet ? plainPythonSnippet(snippet.code) : snippet.code))
      this.snippetsVisible = false
    },
    async discard() {
      try { await this.$confirm('放弃本地待保存文件并重新读取草稿？', '放弃修改', { type: 'warning' }) } catch { return }
      await this.reloadDraft(this.draft, this.path)
    },
    async save() {
      if (!this.canWrite || !this.dirty || this.saving || this.uploading) return false
      this.saving = true; this.error = ''
      this.operation ||= operationId()
      const identity = this.identity
      try {
        const { data } = await savePythonModelFiles(this.modelId, this.draft.id, {
          expectedSnapshotDigest: this.revision, expectedFileTreeDigest: this.revisionTree, operationId: this.operation,
          changes: this.changes, ...(this.entrypoint && { entrypoint: this.entrypoint }),
        })
        if (identity !== this.identity) return false
        if (String(data?.id) !== String(this.draft.id) || !data.snapshotDigest) throw new Error('保存响应未包含当前草稿的新摘要')
        await this.reloadDraft(data, this.pending[this.path]?.target || this.path)
        this.$message.success('文件已保存至草稿'); return true
      } catch (cause) { this.error = cause.message || '保存失败，待保存内容已保留'; return false }
      finally { this.saving = false }
    },
  },
}
</script>

<style>
/* 在当前工作区展开，保留导航、页签及同一个 Monaco 实例。 */
.uiue-list-page:has(.python-files--fullscreen) {
  height: 100%;
  overflow: auto;
  > .model-detail-header { display: none; }
}
/* 版本切换时保留挂载的工作区也要传递高度。 */
.uiue-list-page > :has(> .el-tabs .python-files--fullscreen) {
  height: 100%;
  > :has(~ .el-tabs), > .el-tabs > .el-tabs__header { display: none; }
  > .el-tabs, > .el-tabs > .el-tabs__content, > .el-tabs > .el-tabs__content > .el-tab-pane {
    height: 100%;
    box-sizing: border-box;
  }
  > .el-tabs { min-height: 420px; }
  @media (max-width: 1024px) { > .el-tabs { min-height: 640px; } }
}
</style>
<style scoped>
.python-files { min-width: 0; container: python-files / inline-size; }
.file-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-block-end: 12px; }
.file-toolbar .el-button + .el-button { margin-inline-start: 0; }
.file-toolbar .el-button.file-fullscreen { margin-inline-start: auto; gap: 4px; }
.file-status, .file-content small { color: var(--tianshu-text-secondary); }
.file-content small { display: block; margin-block-start: 8px; }
.file-layout { display: grid; grid-template-columns: minmax(180px, 250px) minmax(0, 1fr); gap: 12px; }
.file-tree, .file-content { min-width: 0; padding: 12px; border: 1px solid var(--tianshu-border); border-radius: 4px; }
.file-tree { align-self: start; max-height: 480px; overflow: auto; }
.file-tree .el-input { margin-block-end: 8px; }
.file-tree :deep(.el-tree-node__content) { width: max-content; min-width: 100%; }
.file-path, .file-content code { overflow-wrap: anywhere; }
.python-files--fullscreen { height: 100%; display: flex; flex-direction: column; }
.python-files--fullscreen .file-layout { flex: 1; min-height: 0; grid-template-rows: minmax(0, 1fr); }
.python-files--fullscreen .file-tree { align-self: stretch; max-height: none; }
.python-files--fullscreen .file-content { display: flex; flex-direction: column; overflow: auto; }
.python-files--fullscreen .file-content > :not(.monaco-editor-frame, .file-fallback) { flex-shrink: 0; }
.python-files--fullscreen :deep(.monaco-editor-container), .python-files--fullscreen .file-fallback { flex: 1; min-height: 160px; }
.python-files--fullscreen .file-fallback :deep(textarea) { height: 100%; resize: none; }
@container python-files (max-width: 720px) {
  .file-layout { grid-template-columns: minmax(0, 1fr); }
  .file-tree { max-height: 220px; }
  .python-files--fullscreen .file-layout { grid-template-rows: minmax(96px, 24%) minmax(0, 1fr); }
}
</style>
