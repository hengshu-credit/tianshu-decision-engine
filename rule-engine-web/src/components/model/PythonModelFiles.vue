<template>
  <section class="python-files" :class="{ 'python-files--fullscreen': fullscreen }" aria-label="模型文件与代码"
    @keydown.esc.capture="exitFullscreen" @keydown.capture="shortcut">
    <div class="file-toolbar">
      <button type="button" class="tool" :aria-label="sidebar ? '隐藏文件目录' : '显示文件目录'" :aria-expanded="sidebar"
        title="切换文件目录 (Ctrl+B)" @click="sidebar = !sidebar">
        <app-icon :name="sidebar ? 'Fold' : 'Expand'" />
      </button>
      <template v-if="canWrite">
        <button type="button" class="tool" @click="addFile"><app-icon name="DocumentAdd" />新建文件</button>
        <button type="button" class="tool" @click="openUpload(false)"><app-icon name="Upload" />上传文件</button>
        <button type="button" class="tool" @click="previewAdapter"><app-icon name="Connection" />快捷改造</button>
        <button type="button" class="tool" :disabled="!textEditable || language !== 'python'" @click="openSnippets"><app-icon name="Tickets" />代码片段</button>
      </template>
      <el-button v-else-if="editable && !draft" size="small" type="primary" @click="$emit('create-draft')">创建编辑草稿</el-button>
      <slot name="history" />
      <span class="file-status" role="status">{{ draft ? '草稿 #' + draft.id : '版本 ' + version + (canWrite ? ' · 修改后另存草稿' : ' · 只读') }}</span>
      <el-tag v-if="dirty" size="small" type="warning">{{ changes.length }} 项待保存</el-tag>
      <button v-if="dirty" type="button" class="tool" :disabled="saving" @click="discard">放弃本地修改</button>
      <el-button v-if="canWrite" type="primary" size="small" :disabled="!dirty || uploading" :loading="saving"
        title="保存全部修改至草稿 (Ctrl+S)" @click="save">保存至草稿</el-button>
      <button v-if="pageSource" type="button" class="tool" title="在新标签页打开已保存内容。本页未保存的修改留在本页。" @click="openFilePage">
        <app-icon name="TopRight" />在新页面打开
      </button>
      <button type="button" class="tool file-fullscreen" :aria-pressed="fullscreen" @click="toggleFullscreen">
        <app-icon name="FullScreen" />{{ fullscreen ? '退出全屏' : '全屏' }}
      </button>
    </div>
    <el-alert v-if="externalChange" type="warning" :closable="false" title="其他页面已保存此草稿">
      <span v-if="dirty">本页修改已保留，保存时将核对文件冲突。</span>
      <el-button v-else-if="readLatest" size="small" link type="primary" :disabled="saving || uploading" @click="refreshDraft">读取最新草稿</el-button>
      <span v-else>请在新页面查看最新内容。</span>
    </el-alert>
    <el-alert v-if="error" type="error" :title="error" :closable="false" />
    <div class="file-layout" :class="{ 'is-collapsed': !sidebar }">
      <aside v-show="sidebar" class="file-tree" aria-label="文件目录">
        <div class="explorer-title">资源管理器</div>
        <el-input ref="search" v-model="filter" size="small" clearable aria-label="查找包内文件" placeholder="按文件路径查找"
          @keyup.enter="openMatch" @keydown.esc="filter = ''; $refs.editor?.getEditor()?.focus()">
          <template #prefix><app-icon name="Search" /></template>
        </el-input>
        <div class="tree-scroll">
          <el-tree v-if="tree.length" :key="!!filter" :data="tree" node-key="path" :current-node-key="path" highlight-current
            :default-expand-all="!!filter" :default-expanded-keys="[...expanded]"
            @node-expand="node => expanded.add(node.path)" @node-collapse="node => expanded.delete(node.path)"
            @node-click="node => node.file && selectFile(node.path)">
            <template #default="{ data, node }">
              <app-icon v-if="!data.file" :name="node.expanded ? 'FolderOpened' : 'Folder'" />
              <span v-else class="file-type" aria-hidden="true">{{ fileIcon(data.path) }}</span>
              <span class="file-label" :title="data.path">{{ data.label }}</span>
              <span v-if="data.file?.status" class="changed">{{ data.file.status }}</span>
              <span v-else-if="entryPath === data.path" class="entry-tag">入口</span>
            </template>
          </el-tree>
          <el-empty v-else description="没有匹配的文件" :image-size="48" />
        </div>
        <details v-if="fullscreen && sidebar && outline.length" class="outline" open>
          <summary class="explorer-title">大纲</summary>
          <button v-for="symbol of outline" :key="symbol.lineNumber + '-' + symbol.column" type="button" class="outline-item"
            :aria-label="'转到 ' + symbol.name" :title="symbol.name" @click="$refs.editor.jump(symbol)">
            <span class="symbol-kind">{{ symbol.kind === 'Class' ? 'C' : 'ƒ' }}</span>
            <span class="file-label">{{ symbol.name }}</span><span class="line">{{ symbol.lineNumber }}</span>
          </button>
        </details>
      </aside>
      <section class="file-content" :aria-busy="reading">
        <template v-if="selected">
          <div class="tab-bar">
            <div ref="tabs" class="file-tabs" aria-label="已打开的文件">
              <div v-for="tab in tabs" :key="tab.path" class="file-tab" :class="{ active: tab.path === path }"
                @contextmenu.prevent.stop="openTabMenu($event, tab)" @keydown.shift.f10.prevent="openTabMenu($event, tab)">
                <button type="button" class="tab-name" :aria-label="'切换到 ' + tab.path" :aria-pressed="tab.path === path"
                  aria-haspopup="menu" :aria-expanded="tabMenu?.tab === tab" :title="tab.path" @click="selectFile(tab.path)">
                  <span class="file-type" aria-hidden="true">{{ fileIcon(tab.path) }}</span>
                  <span class="file-label">{{ tab.path.split('/').at(-1) }}</span>
                  <span v-if="duplicateNames.has(tab.path.split('/').at(-1))" class="tab-parent" dir="rtl">{{ tab.path.split('/').slice(0, -1).join('/') || '/' }}</span>
                </button>
                <button type="button" class="tab-close" :class="{ modified: pending[tab.path] }" :aria-label="'关闭 ' + tab.path"
                  :title="pending[tab.path] ? '关闭标签并保留未保存的修改' : '关闭标签'" @click="operateTab('current', tab)">
                  <app-icon name="Close" />
                </button>
              </div>
            </div>
            <div v-if="!selected.status && (canWrite || canDownload)" class="file-actions">
              <template v-if="canWrite">
                <button type="button" class="tool" title="替换文件" aria-label="替换" @click="openUpload(true)"><app-icon name="Upload" /></button>
                <button type="button" class="tool" title="移动或重命名" aria-label="移动" @click="moveFile"><app-icon name="EditPen" /></button>
                <button type="button" class="tool" title="移除文件" aria-label="移除" @click="removeFile"><app-icon name="Delete" /></button>
              </template>
              <button v-if="canDownload" type="button" class="tool" title="下载文件" aria-label="下载" data-action="download-python-file" @click="download"><app-icon name="Download" /></button>
            </div>
          </div>
          <python-file-tab-menu v-if="tabMenu" :key="tabMenu.tab.path" :target="tabMenu" :tabs="tabs" :pending="pending"
            @close="tabMenu = null" @operate="operateTab" />
          <p v-if="reading" class="file-info" role="status">正在读取文件…</p>
          <python-package-editor v-else-if="textReady" ref="editor" :key="path" :tab="activeTab" :language="language"
            :value="buffer" :snippets="customSnippets" :fullscreen="fullscreen" :show-outline="fullscreen && sidebar"
            :writable="canWrite" :read-only="!textEditable" :has-source="hasPythonSource" @definition="goToDefinition"
            :modified="textEditable && pending[path]?.text !== undefined" :wrap="wrap" :minimap="minimap"
            @edit="editText" @diff="diffVisible = true" @ready="activeTab.model = $event" @outline="outline = $event"
            @toggle-wrap="wrap = !wrap" @toggle-minimap="minimap = !minimap" />
          <div v-else class="file-info">
            <strong>{{ path }}</strong>
            <el-descriptions :column="1" size="small" border>
              <el-descriptions-item label="文件大小">{{ selected.size }} B</el-descriptions-item>
              <el-descriptions-item label="SHA-256"><code>{{ selected.sha256 || '待保存' }}</code></el-descriptions-item>
              <el-descriptions-item label="预览">
                <template v-if="offerTextPreview">
                  <el-button size="small" link type="primary" aria-label="按文本预览" @click="selectFile(path, null, true)">按文本预览</el-button>
                  <span> · 仅支持 UTF-8 文本</span>
                </template>
                <template v-else>{{ selected.status || (canDownload ? '此文件提供元信息与下载' : '此文件仅提供元信息') }}</template>
              </el-descriptions-item>
            </el-descriptions>
          </div>
        </template>
        <div v-else class="file-empty">
          <app-icon name="Files" />
          <button v-if="entryPath" type="button" class="tool" @click="selectFile(entryPath)">打开入口文件 {{ entryPath }}</button>
          <span v-else>从目录选择文件查看内容</span>
          <button type="button" class="tool" @click="focusSearch">查找文件 <kbd>Ctrl+P</kbd></button>
        </div>
      </section>
    </div>
    <el-dialog v-model="uploadVisible" class="package-upload-dialog" title="更新包内文件" width="min(640px, 94vw)" append-to-body
      :close-on-click-modal="false" :show-close="!uploading" :before-close="done => { if (!uploading) done() }">
      <el-form class="package-upload-form" label-width="88px" size="small" :disabled="uploading" @submit.prevent>
        <el-form-item label="目标路径" required>
          <el-input v-model="uploadPath" aria-label="包内目标路径" placeholder="例如 models/score.bin" clearable @input="uploadError = ''" />
        </el-form-item>
        <el-form-item label="来源">
          <el-radio-group v-model="source" aria-label="文件来源" @change="uploadError = ''">
            <el-radio value="LOCAL">本地上传</el-radio>
            <el-radio v-if="sftp" value="SFTP">内置 SFTP</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="source === 'LOCAL'" label="文件" required>
          <div class="package-upload-source">
            <input ref="localFile" type="file" hidden aria-label="选取文件内容" :disabled="uploading" @change="chooseLocalFile" />
            <el-input readonly :model-value="uploadFile?.name || ''" :title="uploadFile?.name" aria-label="本地文件名" placeholder="未选择文件">
              <template #prefix><app-icon name="Document" /></template>
              <template #suffix>
                <el-button v-if="uploadFile" link aria-label="清除所选文件" title="清除所选文件" @click="uploadFile = null"><app-icon name="CircleClose" /></el-button>
              </template>
            </el-input>
            <el-button @click="$refs.localFile.click()">选择文件</el-button>
          </div>
        </el-form-item>
        <el-form-item v-else label="SFTP 路径" required>
          <div class="package-upload-source">
            <el-input v-model.trim="sftpPath" aria-label="SFTP 路径" placeholder="个人上传目录中的相对路径" clearable @input="uploadError = ''">
              <template #prefix><app-icon name="FolderOpened" /></template>
            </el-input>
            <el-button :disabled="!sftp || uploading" @click="$refs.sftpDialog.open()">浏览文件</el-button>
          </div>
        </el-form-item>
        <el-progress v-if="uploading" :percentage="progress" />
        <el-alert v-if="uploadError" type="error" :closable="false" :title="uploadError" />
      </el-form>
      <sftp-dialog v-if="sftp && source === 'SFTP'" ref="sftpDialog" @select="sftpPath = $event; uploadError = ''" />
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
import { markRaw } from 'vue'
import AppIcon from '@/components/common/AppIcon.vue'
import SftpDialog from '@/components/sftp/SftpDialog.vue'
import PythonPackageEditor from './PythonPackageEditor.vue'
import PythonFileTabMenu from './PythonFileTabMenu.vue'
import MonacoDiffEditor from '@/components/rule/versionDiff/MonacoDiffEditor.vue'
import PythonSnippetLibrary from './PythonSnippetLibrary.vue'
import { downloadPythonModelFile, readPythonModelFile, savePythonModelFiles, stagePythonModelFile } from '@/api/pythonModel'
import { MAX_PACKAGE_TEXT_BYTES, packageTree, plainPythonSnippet, pythonAdapter, pythonFileLanguage } from '@/utils/pythonEditor'
import { followPythonDefinition } from '@/utils/pythonDefinition'
import { copyPackageText } from '@/utils/copyPackageText'
import { resolveCloseOperation } from '@/layout/layoutState'
import { getCurrentUser, hasPermission } from '@/security/permissionState'

const status = { ADD_FILE: '新增', ADD_TEXT: '新增', REPLACE_FILE: '替换', REPLACE_TEXT: '修改', MOVE: '移动', REMOVE: '移除' }
const validPath = value => typeof value === 'string' && value.length > 0 && value.length <= 1024
  && !value.includes('\\') && !value.includes(':') && !Array.from(value).some(char => char.charCodeAt(0) < 32)
  && value.split('/').every(part => part && part !== '.' && part !== '..')
const operationId = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, '0')).join('')
export default {
  name: 'PythonModelFiles',
  components: { AppIcon, SftpDialog, PythonFileTabMenu, PythonPackageEditor, MonacoDiffEditor, PythonSnippetLibrary },
  props: {
    modelId: { type: [Number, String], required: true }, config: { type: Object, required: true }, draft: { type: Object, default: null },
    ensureDraft: { type: Function, default: null }, editorKey: { type: String, default: '' },
    readLatest: { type: Function, default: null },
    version: { type: [Number, String], default: null }, projectId: { type: [Number, String], default: null }, editable: Boolean, sftp: Boolean,
  },
  emits: ['saved', 'create-draft', 'dirty', 'busy'],
  data() { return {
    fullscreen: false, sidebar: true, wrap: true, minimap: false, tabs: [], tabMenu: null, outline: [],
    externalChange: false, draftChannel: null, reads: markRaw(new Map()),
    path: '', filter: '', expanded: new Set(), pending: Object.create(null), originals: Object.create(null), revision: null,
    revisionTree: null, operation: null, entrypoint: null, reading: false, saving: false, error: '', request: 0,
    uploadVisible: false, uploadPath: '', uploadFile: null, source: 'LOCAL', sftpPath: '', uploading: false, uploadError: '', progress: 0,
    diffVisible: false, adapterVisible: false, adapter: '', adapterError: '', declarations: [], snippetsVisible: false, snippetSelection: '', customSnippets: [],
  } },
  computed: {
    pageSource() {
      if (this.draft?.id) return 'DRAFT:' + this.draft.id
      return this.editorKey || (this.version ? 'CURRENT:' + this.version : '')
    },
    channelName() {
      if (!this.draft?.id || typeof window.BroadcastChannel !== 'function') return ''
      const user = getCurrentUser()
      return ['tianshu-python-files', user?.userId ?? user?.username, this.modelId, this.draft.id].join(':')
    },
    identity() { return [this.modelId, this.editorKey || (this.draft ? 'draft-' + this.draft.id : 'version-' + this.version)].join('/') },
    canWrite() { return Boolean(this.editable && (this.draft ? this.draft.id && this.draft.snapshotDigest : this.ensureDraft && this.version)) },
    canDownload() { return hasPermission('model:python-code') && hasPermission('model:download', { projectId: this.projectId }) },
    changes() { return Object.values(this.pending) },
    dirty() { return this.changes.length > 0 },
    files() {
      const files = new Map((this.config.files || []).map(file => [file.path, file]))
      for (const change of this.changes) files.set(change.path, { ...files.get(change.path), path: change.path, status: status[change.op] })
      return [...files.values()]
    },
    matchingFiles() { return this.files.filter(file => file.path.toLowerCase().includes(this.filter.toLowerCase())) },
    pythonSources() {
      return new Map(this.files.filter(file => pythonFileLanguage(file.path) === 'python'
        && (file.status ? this.pending[file.path]?.text !== undefined : file.size <= MAX_PACKAGE_TEXT_BYTES))
        .map(file => [file.path, file]))
    },
    tree() { return packageTree(this.matchingFiles) },
    activeTab() { return this.tabs.find(tab => tab.path === this.path) },
    duplicateNames() {
      const seen = new Set(), duplicates = new Set()
      for (const tab of this.tabs) {
        const name = tab.path.split('/').at(-1)
        if (seen.has(name)) duplicates.add(name)
        seen.add(name)
      }
      return duplicates
    },
    entryPath() {
      const module = (this.entrypoint || this.config.entrypoint)?.target?.split(':')[0]?.replaceAll('.', '/')
      if (!module) return ''
      return [module + '.py', module + '/__init__.py'].find(this.hasPythonSource)
    },
    selected() { return this.files.find(file => file.path === this.path) || null },
    offerTextPreview() {
      return this.selected && !this.selected.status && !pythonFileLanguage(this.path)
        && this.selected.size != null && this.selected.size >= 0 && this.selected.size <= MAX_PACKAGE_TEXT_BYTES
    },
    language() { return pythonFileLanguage(this.path) || 'plaintext' },
    textReady() { return Boolean(this.originals[this.path]) && (!this.pending[this.path] || ['ADD_TEXT','REPLACE_TEXT'].includes(this.pending[this.path].op)) },
    textEditable() { return this.canWrite && this.textReady && !this.saving && !this.uploading },
    original() { return this.originals[this.path]?.text ?? '' },
    buffer() { return this.pending[this.path]?.text ?? this.original },
  },
  watch: {
    channelName: { immediate: true, handler(name) {
      this.draftChannel?.close()
      this.draftChannel = null
      this.externalChange = false
      if (!name) return
      try {
        const channel = this.draftChannel = markRaw(new window.BroadcastChannel(name))
        // 只广播摘要。源码、目录及本地修改始终留在各自页面，合并前重新读取服务端草稿。
        channel.onmessage = ({ data }) => {
          if (channel === this.draftChannel && data !== this.draft?.snapshotDigest) this.externalChange = true
        }
      } catch { /* 禁用跨页通信时仍由服务端核对草稿摘要和文件摘要。 */ }
    } },
    'draft.snapshotDigest'() { this.externalChange = false },
    identity(after, before) {
      const selected = after.split('/')[0] === before.split('/')[0] ? this.path : ''
      this.reset()
      const request = this.request
      if (selected && this.files.some(item => item.path === selected)) this.$nextTick(() => {
        if (this.request === request) this.selectFile(selected)
      })
    },
    dirty(value) { this.$emit('dirty', value) },
    saving(value) { this.$emit('busy', value || this.uploading) },
    uploading(value) { this.$emit('busy', value || this.saving) },
    'config.fileTreeDigest'() { if (!this.dirty && !this.saving) this.reset() },
    'config.treeDigest'() { if (!this.dirty && !this.saving) this.reset() },
  },
  mounted() {
    const query = this.$route?.query
    if (!this.pageSource || query?.pythonSource !== this.pageSource) return
    this.fullscreen = true
    if (query.pythonFile == null) return
    if (this.files.some(file => file.path === query.pythonFile)) this.selectFile(query.pythonFile, null, query.pythonText === '1')
    else this.error = '已保存的模型包中没有该文件，请从目录重新选择'
  },
  beforeUnmount() { this.draftChannel?.close(); this.draftChannel = null; this.request++; this.disposeTabs() },
  deactivated() { this.tabMenu = null },
  methods: {
    openFilePage() {
      if (!this.pageSource) return
      const query = { pythonSource: this.pageSource }
      if (this.path && this.config.files?.some(file => file.path === this.path)) query.pythonFile = this.path
      if (this.textReady && this.offerTextPreview) query.pythonText = '1'
      const { href } = this.$router.resolve({ name: 'ModelDetail', params: { id: this.modelId }, query })
      window.open(href, '_blank', 'noopener,noreferrer')
    },
    fileIcon(path) {
      const language = pythonFileLanguage(path)
      return language === 'python' ? 'Py' : language === 'json' ? '{}' : '≡'
    },
    focusSearch() {
      this.sidebar = true
      this.$nextTick(() => this.$refs.search.select())
    },
    openMatch() {
      if (this.matchingFiles.length) this.selectFile(this.matchingFiles[0].path)
    },
    shortcut(event) {
      if (event.defaultPrevented || event.isComposing || this.uploadVisible || this.diffVisible || this.adapterVisible || this.snippetsVisible) return
      const command = event.ctrlKey || event.metaKey
      if (command && !event.shiftKey && !event.altKey && event.code === 'KeyB') this.sidebar = !this.sidebar
      else if (command && !event.shiftKey && !event.altKey && event.code === 'KeyP') this.focusSearch()
      // 在共享 Monaco 的格式化快捷键之前处理。兼容原先的 Ctrl+Shift+S。
      else if (command && !event.altKey && event.code === 'KeyS') this.save()
      else if (!command && event.altKey && event.code === 'KeyZ') this.wrap = !this.wrap
      else return
      event.preventDefault()
      event.stopPropagation()
    },
    toggleFullscreen() {
      this.fullscreen = !this.fullscreen
      if (this.fullscreen && !this.selected && !this.filter && this.entryPath) this.selectFile(this.entryPath)
      else this.$refs.editor?.getEditor()?.focus()
    },
    exitFullscreen(event) {
      if (!this.fullscreen || event.defaultPrevented || event.isComposing || this.uploadVisible || this.diffVisible || this.adapterVisible || this.snippetsVisible) return
      if (event.target.closest('.quick-input-widget, .el-input') || this.$el.querySelector('.suggest-widget.visible, .find-widget.visible, .rename-box.visible, .parameter-hints-widget.visible')) return
      this.fullscreen = false
    },
    rememberView() {
      const editor = this.$refs.editor?.getEditor?.()
      if (editor && this.activeTab && editor.getModel() === this.activeTab.model) this.activeTab.view = editor.saveViewState()
    },
    disposeTabs() {
      this.tabMenu = null
      for (const tab of this.tabs) tab.model?.dispose()
      this.tabs = []
      this.outline = []
    },
    openTabMenu(event, tab) {
      const trigger = event.currentTarget.querySelector('.tab-name')
      this.tabMenu = markRaw({ tab, trigger, x: event.clientX })
    },
    async operateTab(operation, tab) {
      if (!this.tabs.includes(tab)) return
      if (operation === 'path' || operation === 'name') {
        try {
          await copyPackageText(operation === 'path' ? tab.path : tab.path.split('/').at(-1))
          this.$message.success(operation === 'path' ? '已复制相对路径' : '已复制文件名')
        } catch { this.$message.error('复制失败，请检查浏览器剪贴板权限') }
        return
      }
      if (operation === 'reveal') {
        this.sidebar = true
        this.filter = ''
        await this.selectFile(tab.path)
        await this.$nextTick()
        this.$el.querySelector('.file-tree .el-tree-node.is-current')?.scrollIntoView({ block: 'nearest' })
        return
      }
      // 复用工作区的关闭规则，一次选定下一个文件，避免批量关闭时逐个加载中间标签。
      const mapped = this.tabs.map(item => ({ fullPath: item.path, tab: item }))
      const result = operation === 'saved'
        ? { tabs: mapped.filter(item => this.pending[item.fullPath]) }
        : resolveCloseOperation(mapped, this.path, tab.path, operation)
      const keep = new Set(result.tabs.map(item => item.tab))
      for (const item of this.tabs) {
        if (keep.has(item)) continue
        item.model?.dispose()
        if (!this.pending[item.path]) delete this.originals[item.path]
      }
      this.tabs = [...keep]
      if (!this.tabs.length) this.sidebar = true
      if (!this.activeTab) await this.selectFile(this.tabs.length ? result.nextPath || this.tabs[0].path : '')
    },
    async reloadDraft(draft, path, saved = false) {
      const identity = this.identity
      this.rememberView()
      const open = this.tabs.map(tab => markRaw({
        path: (saved && this.pending[tab.path]?.target) || tab.path, view: tab.view,
      }))
      this.reset()
      if (draft) this.$emit('saved', draft)
      await this.$nextTick()
      if (this.identity !== identity) return
      const paths = new Set(this.files.map(file => file.path))
      this.tabs = open.filter(tab => paths.has(tab.path))
      // 保存已完成，重新读取当前文件不应阻塞模型测试与发布。
      if (paths.has(path)) void this.selectFile(path)
      else if (this.tabs.length) void this.selectFile(this.tabs.at(-1).path)
    },
    reset() {
      this.disposeTabs()
      this.reads.clear()
      this.request++; this.path = ''; this.error = ''; this.reading = false
      this.pending = Object.create(null); this.originals = Object.create(null); this.entrypoint = null
      this.revision = null; this.operation = null; this.diffVisible = false; this.adapterVisible = false; this.uploadVisible = false; this.snippetsVisible = false
    },
    hasPythonSource(path) { return this.pythonSources.has(path) },
    async readText(file, request) {
      const { path } = file
      if (!Object.hasOwn(this.originals, path)) {
        // 快速切回正在加载的文件时复用本页的同一次读取，只有最后的选择可以更新编辑器。
        let read = this.reads.get(path)
        if (!read) {
          read = readPythonModelFile(this.modelId, this.draft?.id || null, this.version, path)
            .finally(() => { if (this.reads.get(path) === read) this.reads.delete(path) })
          this.reads.set(path, read)
        }
        const { data } = await read
        if (request !== this.request) return null
        if (data?.path !== path || data?.sha256 !== file.sha256 || typeof data.text !== 'string') throw new Error('文件内容与所选修订不一致，请刷新')
        this.originals[path] = data
      }
      return this.pending[path]?.text ?? this.originals[path].text
    },
    async goToDefinition(target) {
      if (this.saving || this.uploading || !this.activeTab?.model) return
      const request = ++this.request
      const source = this.activeTab.model
      const version = source.getVersionId()
      const current = () => request === this.request && !this.saving && !this.uploading
        && this.activeTab?.model === source && source.getVersionId() === version
      try {
        // 先验证目标，找不到定义或读取失败时保留当前标签与光标。
        const location = await followPythonDefinition(target, path => {
          const file = this.pythonSources.get(path)
          if (!current() || !file) return null
          return this.tabs.find(tab => tab.path === path)?.model || this.readText(file, request)
        }, this.hasPythonSource)
        if (!current()) return
        if (!location || !this.hasPythonSource(location.path)) {
          this.$message.info('当前模型包中未找到对应定义')
          return
        }
        if (location.path === this.path) return this.$refs.editor?.jump(location)
        if (!this.matchingFiles.some(file => file.path === location.path)) this.filter = ''
        await this.selectFile(location.path, location)
      } catch (cause) {
        if (current()) this.error = cause.message || '读取函数定义失败'
      }
    },
    async selectFile(path, definition = null, asText = false) {
      const request = ++this.request
      if (path !== this.path) {
        this.rememberView()
        this.outline = []
      }
      this.path = path; this.error = ''; this.reading = false
      const file = this.selected
      if (!file) return
      if (!this.activeTab) this.tabs.push(markRaw({ path }))
      for (let i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) this.expanded.add(path.slice(0, i))
      this.$nextTick(() => {
        if (request !== this.request) return
        this.$refs.tabs?.querySelector('.active')?.scrollIntoView?.({ inline: 'nearest', block: 'nearest' })
        if (definition) this.$refs.editor?.jump(definition)
      })
      if (Object.hasOwn(this.originals, path) || file.status || file.size > MAX_PACKAGE_TEXT_BYTES) return
      if (!pythonFileLanguage(path) && !(asText && this.offerTextPreview)) return
      this.reading = true
      try {
        await this.readText(file, request)
      } catch (cause) { if (request === this.request) this.error = cause.message || '读取文件失败' }
      finally { if (request === this.request) this.reading = false }
    },
    stage(change) {
      if (!this.canWrite || this.saving) return
      if (!this.dirty) { this.revision = this.draft?.snapshotDigest; this.revisionTree = this.config.fileTreeDigest || this.config.treeDigest }
      this.operation = null; this.error = ''; this.pending[change.path] = change
      if (change.path === this.path && !this.textReady) this.outline = []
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
      this.uploadPath = replace ? this.path : ''; this.uploadFile = null; this.source = this.sftp ? source : 'LOCAL'
      this.sftpPath = ''; this.uploadError = ''; this.progress = 0; this.uploadVisible = true
    },
    chooseLocalFile(event) {
      const file = event.target.files?.[0]
      if (!file || this.uploading) return
      this.uploadFile = file
      this.uploadError = ''
      // 文件由表单状态持有，清空原生控件后可以再次选择同一文件。
      event.target.value = ''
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
        const draft = this.draft || await this.ensureDraft()
        if (identity !== this.identity) return
        const { data } = await stagePythonModelFile(this.modelId, draft.id, form, event => {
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
        else {
          editor.pushUndoStop()
          editor.executeEdits('python-snippets', [{ range: editor.getSelection(), text: snippet.code }],
            edits => [window.monaco.Selection.fromPositions(edits[0].range.getEndPosition())])
          editor.pushUndoStop()
        }
      } else this.editText(this.buffer + (this.buffer.endsWith('\n') || !this.buffer ? '' : '\n') + (snippet.snippet ? plainPythonSnippet(snippet.code) : snippet.code))
      this.snippetsVisible = false
    },
    async discard() {
      try { await this.$confirm('放弃本地待保存文件并重新读取草稿？', '放弃修改', { type: 'warning' }) } catch { return }
      await this.refreshDraft()
    },
    async refreshDraft() {
      if (this.saving || this.uploading) return
      const identity = this.identity
      this.saving = true
      try {
        const draft = this.externalChange && this.readLatest ? (await this.readLatest(this.draft.id)).draft : this.draft
        if (this.identity === identity) await this.reloadDraft(draft, this.path)
      } catch (cause) { this.error = cause.message || '读取最新草稿失败' }
      finally { this.saving = false }
    },
    async mergeBase() {
      const { draft, config } = await this.readLatest(this.draft.id)
      const tree = config.fileTreeDigest || config.treeDigest
      if (!tree || !Array.isArray(config.files) || this.entrypoint) throw new Error('草稿入口或文件清单已变化，请在新页面核对')
      const latest = new Map(config.files.map(file => [file.path, file.sha256]))
      for (const change of this.changes) {
        if ((change.expectedOldSha256 ? latest.get(change.path) !== change.expectedOldSha256 : latest.has(change.path))
          || (change.target && latest.has(change.target))) {
          throw new Error(change.path + ' 与最新草稿冲突。本页修改已保留，请在新页面核对后合并。')
        }
      }
      try {
        await this.$confirm('本页修改的文件没有冲突。将这些修改合并到最新草稿，并保留其他页面的更新？',
          '合并草稿修改', { confirmButtonText: '合并并保存', cancelButtonText: '继续编辑' })
      } catch { return null }
      return { expectedSnapshotDigest: draft.snapshotDigest, expectedFileTreeDigest: tree }
    },
    async save() {
      if (!this.canWrite || !this.dirty || this.saving || this.uploading) return false
      this.saving = true; this.error = ''
      this.operation ||= operationId()
      const identity = this.identity
      try {
        if (this.ensureDraft && this.revision && this.draft?.snapshotDigest !== this.revision) throw new Error('当前草稿已变化，请核对后再保存')
        // 同时修改字段时，先按旧摘要保存字段，再用返回的新摘要保存同一份草稿的文件。
        const draft = this.ensureDraft ? await this.ensureDraft(true) : this.draft
        if (!draft || identity !== this.identity) return false
        if (this.ensureDraft) this.revision = draft.snapshotDigest
        const base = this.externalChange && this.readLatest ? await this.mergeBase()
          : { expectedSnapshotDigest: this.revision, expectedFileTreeDigest: this.revisionTree }
        if (!base || identity !== this.identity) return false
        const { data } = await savePythonModelFiles(this.modelId, draft.id, {
          ...base, operationId: this.operation,
          changes: this.changes, ...(this.entrypoint && { entrypoint: this.entrypoint }),
        })
        if (identity !== this.identity) return false
        if (String(data?.id) !== String(draft.id) || !data.snapshotDigest) throw new Error('保存响应未包含当前草稿的新摘要')
        this.draftChannel?.postMessage(data.snapshotDigest)
        await this.reloadDraft(data, this.pending[this.path]?.target || this.path, true)
        this.$message.success('文件已保存至草稿'); return true
      } catch (cause) {
        if (cause.response?.data?.data?.errorCode === 'DRAFT_CHANGED') this.externalChange = true
        this.error = cause.message || '保存失败，待保存内容已保留'
        return false
      }
      finally { this.saving = false }
    },
  },
}
</script>

<style>
/* 从桌面切到窄屏时，表单换行后按内容重新分配高度，手动拖拽的尺寸仍优先。 */
@media (max-width: 540px) {
  .el-dialog.package-upload-dialog { height: auto; }
}

/* 普通模式只在文件页签可见时分配详情页的剩余高度，保留详情与页签的自然高度。 */
.uiue-list-page:has(> :not([inert]) > .el-tabs .el-tab-pane[aria-hidden="false"] > .python-files:not(.python-files--fullscreen)) {
  display: flex;
  flex-direction: column;
  > :has(> .el-tabs) {
    display: flex;
    flex-direction: column;
    flex: 1 0 auto;
    > .el-tabs, > .el-tabs > .el-tabs__content, > .el-tabs > .el-tabs__content > .el-tab-pane[aria-hidden="false"] {
      display: flex;
      flex-direction: column;
      flex: 1 0 auto;
    }
  }
}
/* 在当前工作区展开，保留导航、页签及同一个 Monaco 实例。 */
.uiue-list-page:has(.python-files--fullscreen) {
  height: 100%;
  padding: 0;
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
  > .el-tabs { min-height: 420px; border: 0; box-shadow: none; }
  > .el-tabs > .el-tabs__content { padding: 0; }
  @media (max-width: 720px) { > .el-tabs { min-height: 640px; } }
}
</style>
<style scoped>
.package-upload-form .el-radio-group { --el-color-primary: var(--tianshu-primary-text); }
.package-upload-form :deep(.el-radio__input.is-checked .el-radio__inner::after) { background: var(--tianshu-bg-elevated); }
.package-upload-source {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-width: 0;
}
.package-upload-source :deep(.el-input__inner) { text-overflow: ellipsis; }
@container workspace-dialog (max-width: 460px) {
  .package-upload-form :deep(.el-form-item) { flex-direction: column; }
  .package-upload-form :deep(.el-form-item__label) {
    width: auto !important;
    min-height: 20px;
    height: 20px;
    line-height: 20px;
    margin-bottom: 6px;
    justify-content: flex-start;
  }
}
@container workspace-dialog (max-width: 360px) {
  .package-upload-source { grid-template-columns: minmax(0, 1fr); }
}
.python-files {
  container: python-files / inline-size;
  display: flex;
  flex-direction: column;
  flex: 1 0 auto;
  min-width: 0;
  border: 1px solid var(--tianshu-border);
  border-radius: 5px;
  overflow: hidden;
  color: var(--tianshu-text-primary);
  background: var(--tianshu-bg-surface);
  --active-bg: color-mix(in srgb, var(--el-color-primary) 10%, var(--tianshu-bg-surface));
}
.python-files--fullscreen { height: 100%; }
button {
  display: inline-flex;
  align-items: center;
  border: 0;
  background: transparent;
  cursor: pointer;
  color: inherit;
  font: inherit;
}
button:disabled { opacity: .5; cursor: default; }
button:not(:disabled):hover, button:focus-visible { background: var(--active-bg); color: var(--tianshu-primary-text); }
.tool { height: 30px; gap: 6px; font-size: 13px; padding-inline: 8px; border-radius: 4px; white-space: nowrap; }
.tool .el-icon { font-size: 16px; }
.file-toolbar, .tab-bar, .file-actions, .file-tabs, .file-tab, .tab-name { display: flex; align-items: center; }
.file-toolbar { flex-wrap: wrap; gap: 6px; padding: 8px 10px; border-bottom: 1px solid var(--tianshu-border); }
.file-status { font-size: 13px; color: var(--tianshu-text-secondary); margin-inline-start: auto; padding-inline: 6px; }
.file-fullscreen { margin-inline-start: 4px; }
.file-layout { flex: 1; display: grid; min-height: 0; grid-template-columns: clamp(210px, 20%, 300px) minmax(0, 1fr); }
.python-files:not(.python-files--fullscreen) .file-layout { flex: 1 0 auto; }
.file-layout.is-collapsed { grid-template-columns: minmax(0, 1fr); }
.python-files--fullscreen .file-layout { grid-template-rows: minmax(0, 1fr); }
.file-tree {
  display: flex;
  flex-direction: column;
  min-height: 156px;
  contain: size;
  padding-block-end: 8px;
  border-inline-end: 1px solid var(--tianshu-border);
  background: var(--tianshu-bg-soft);
}
.explorer-title { padding: 10px 14px; font-weight: 600; font-size: 13px; color: var(--tianshu-text-secondary); }
.file-tree .el-input { margin: 0 10px 8px; width: auto; }
.tree-scroll { flex: 1; min-height: 70px; overflow: auto; }
.tree-scroll :deep(.el-tree) { background: transparent; }
.tree-scroll :deep(.el-tree-node__content) { height: 30px; padding-inline-end: 10px; gap: 6px; }
.tree-scroll :deep(.el-tree-node__expand-icon) { padding-inline: 4px; }
.tree-scroll :deep(.el-tree-node.is-current > .el-tree-node__content) { background: var(--active-bg); color: var(--tianshu-primary-text); }
.file-label { min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.file-type, .symbol-kind { flex: none; color: var(--tianshu-primary-text); font: bold 13px/1 Consolas, monospace; }
.changed, .entry-tag, .line { margin-inline-start: auto; color: var(--tianshu-text-secondary); font-size: 12px; }
.changed { color: var(--tianshu-primary-text); }
.outline { overflow: auto; max-height: 35%; border-top: 1px solid var(--tianshu-border); }
.outline summary { cursor: pointer; position: sticky; top: 0; background: var(--tianshu-bg-soft); }
.outline-item { display: flex; gap: 10px; width: 100%; height: 28px; padding-inline: 18px; font-family: Consolas, monospace; }
.symbol-kind { color: var(--tianshu-success-text); }
.file-content { display: flex; flex-direction: column; min-width: 0; overflow: auto; }
.tab-bar { flex-shrink: 0; background: var(--tianshu-bg-muted); border-bottom: 1px solid var(--tianshu-border); }
.file-tabs { flex: 1; overflow: auto; min-width: 0; scrollbar-width: thin; }
.file-tab { flex: none; padding: 0 6px 0 0; height: 38px; border-right: 1px solid var(--tianshu-border); color: var(--tianshu-text-secondary); }
.file-tab.active { background: var(--tianshu-bg-surface); color: var(--tianshu-text-primary); box-shadow: inset 0 2px var(--el-color-primary); }
.tab-name { padding: 0 8px 0 14px; gap: 8px; height: 100%; max-width: 210px; font-size: 13px; }
.tab-parent { color: var(--tianshu-text-secondary); font-size: 12px; max-width: 86px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.tab-close { width: 22px; height: 22px; justify-content: center; border-radius: 4px; padding: 0; }
.tab-close.modified:not(:hover, :focus-visible) .el-icon { display: none; }
.tab-close.modified:not(:hover, :focus-visible)::before { content: ''; width: 8px; height: 8px; border-radius: 50%; background: var(--tianshu-primary-text); }
.file-actions { padding-inline: 6px; color: var(--tianshu-text-secondary); }
.file-info { padding: 16px; overflow-wrap: anywhere; }
.file-info .el-descriptions { margin-block-start: 12px; }
.file-empty { flex: 1; min-height: 320px; display: grid; place-content: center; justify-items: center; gap: 10px; color: var(--tianshu-text-secondary); }
.file-empty > .el-icon { font-size: 36px; }
.file-empty kbd { border: 1px solid var(--tianshu-border); border-radius: 4px; padding: 1px 6px; }
@container python-files (max-width: 860px) {
  .file-toolbar { gap: 4px; }
  .file-toolbar .tool { padding-inline: 5px; }
  .file-toolbar .file-status { margin-inline-start: 0; }
  .file-toolbar .file-fullscreen { margin-inline-start: auto; }
}
@container python-files (max-width: 720px) {
  .file-layout:not(.is-collapsed) { grid-template-columns: minmax(0, 1fr); grid-template-rows: 156px minmax(0, 1fr); }
  .file-tree { border-inline-end: none; border-bottom: 1px solid var(--tianshu-border); padding-block: 8px; }
  .file-tree > .explorer-title, .outline { display: none; }
  .file-actions .tool { padding-inline: 6px; }
  .file-tab { max-width: 100%; }
}
</style>
