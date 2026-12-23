<template>
  <div class="package-editor">
    <div class="command-bar">
      <span class="file-path" :title="tab.path" dir="auto">{{ tab.path }}</span>
      <div class="editor-commands">
        <button v-if="formattable && writable" type="button" :disabled="!editor || readOnly || formatting"
          title="格式化当前文件 (Shift+Alt+F)" @click="run('editor.action.formatDocument')">
          <app-icon :name="formatting ? 'Loading' : 'Finished'" />格式化
        </button>
        <button v-if="python && writable" type="button" :disabled="!editor || readOnly"
          title="代码提示 (Ctrl+Space)" @click="run('editor.action.triggerSuggest')">
          <app-icon name="MagicStick" />代码提示
        </button>
        <button v-if="modified" type="button" @click="$emit('diff')"><app-icon name="Switch" />查看差异</button>
        <button type="button" aria-label="查找" title="查找 (Ctrl+F)" :disabled="!editor" @click="run('actions.find')"><app-icon name="Search" /></button>
        <button v-if="writable" type="button" aria-label="查找替换" title="查找替换 (Ctrl+H)" :disabled="!editor || readOnly" @click="run('editor.action.startFindReplaceAction')">
          <app-icon name="Refresh" />
        </button>
        <button v-if="python" type="button" aria-label="转到符号" title="转到函数或类 (Ctrl+Shift+O)" :disabled="!editor" @click="run('editor.action.quickOutline')">
          <app-icon name="Connection" />
        </button>
        <button type="button" aria-label="自动换行" title="自动换行 (Alt+Z)" :aria-pressed="wrap" :disabled="!editor" @click="$emit('toggle-wrap')">
          <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4" aria-hidden="true">
            <path d="M1 3h14M1 7h11a2.5 2.5 0 0 1 0 5H8m2.5-2.5L8 12l2.5 2.5M1 12h4" />
          </svg>
        </button>
        <button v-if="fullscreen" type="button" aria-label="代码缩略图" title="代码缩略图 · 点击或拖动定位" :aria-pressed="minimap" :disabled="!editor" @click="$emit('toggle-minimap')">
          <app-icon name="MapLocation" />
        </button>
      </div>
    </div>
    <monaco-editor v-if="!failed" :value="value" :language="language" :read-only="readOnly"
      :show-reference-decorations="false" :height="fullscreen ? '100%' : inlineHeight" :options="options"
      :completion-provider="python ? completions : null" :hover-provider="python ? pythonHover : null"
      :signature-help-provider="python ? pythonSignatureHelp : null"
      @editor-ready="ready" @update:value="$emit('edit', $event)" @load-error="failed = true" />
    <el-input v-else class="file-fallback" :model-value="value" type="textarea" :readonly="readOnly" :rows="16"
      aria-label="模型文件编辑器" @update:model-value="$emit('edit', $event)" />
    <div class="editor-status">
      <button v-if="failed" type="button" @click="failed = false">代码编辑器加载失败，点击重试</button>
      <button v-else-if="issue" type="button" class="syntax-issue" :title="issue.message" @click="jump(issue)">
        <app-icon name="CircleClose" />第 {{ issue.lineNumber }} 行，第 {{ issue.column }} 列 · 语法错误
      </button>
      <span v-else-if="!editor" role="status">正在加载编辑器…</span>
      <span v-else-if="!writable">只读<span v-if="python" class="shortcuts"> · Ctrl+单击 跳转定义</span></span>
      <span v-else class="shortcuts">Ctrl+S 保存至草稿<template v-if="formattable"> · Shift+Alt+F 格式化</template><template v-if="python"> · Ctrl+单击 跳转定义 · Ctrl+Space 补全</template></span>
      <button v-if="editor" class="cursor-position" type="button" title="转到行 (Ctrl+G)" @click="run('editor.action.gotoLine')">
        第 {{ cursor.lineNumber }} 行，第 {{ cursor.column }} 列<span v-if="cursor.selected">（已选 {{ cursor.selected }}）</span>
      </button>
      <span v-if="editor">{{ indent }}</span><span>UTF-8</span><span v-if="editor">{{ eol }}</span>
      <span class="language">{{ python ? 'Python' : language.toUpperCase() }}</span>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AppIcon from '@/components/common/AppIcon.vue'
import MonacoEditor from '@/components/MonacoEditor.vue'
import { pythonCompletions, pythonHover, pythonOutline, pythonSignatureHelp } from '@/utils/pythonIntelligence'
import { pythonSnippets } from '@/utils/pythonEditor'
import { pythonDefinitionLink } from '@/utils/pythonDefinition'
import { followMonacoContentHeight } from '@/utils/monacoContentHeight'
import { canFormatPackageFile, formatPackageFile } from '@/utils/packageFileFormatter'

const props = defineProps({
  tab: { type: Object, required: true }, language: { type: String, required: true },
  value: { type: String, required: true }, snippets: { type: Array, required: true },
  hasSource: { type: Function, required: true },
  fullscreen: Boolean, showOutline: Boolean, writable: Boolean, readOnly: Boolean, modified: Boolean, wrap: Boolean, minimap: Boolean,
})
const emit = defineEmits(['edit', 'diff', 'ready', 'outline', 'toggle-wrap', 'toggle-minimap', 'definition'])
const editor = shallowRef(null)
const failed = ref(false)
const formatting = ref(false)
const issue = ref(null)
const cursor = ref({})
const indent = ref('')
const eol = ref('')
const contentHeight = ref(176)
const inlineHeight = computed(() => `clamp(176px, ${contentHeight.value}px, 370px)`)
const python = computed(() => props.language === 'python')
const formattable = computed(() => canFormatPackageFile(props.language))
const display = computed(() => ({
  wordWrap: props.wrap ? 'bounded' : 'off', wordWrapColumn: 100, wrappingIndent: 'indent',
  // fill 让 Monaco 将整篇文档映射到轨道，并支持从滑块以外的位置按下拖动。
  minimap: { enabled: props.fullscreen && props.minimap, size: 'fill', showSlider: 'always', renderCharacters: false, maxColumn: 100 },
}))
// 模型由文件标签持有，切换文件时只保留文本模型和视图状态。
const options = computed(() => ({
  model: null, ariaLabel: '模型文件编辑器', ...display.value,
  ...(formattable.value && { tabSize: python.value ? 4 : 2, detectIndentation: false, formatOnPaste: false, formatOnType: false }),
  ...(python.value && { wordBasedSuggestions: false }),
  autoIndent: 'full', bracketPairColorization: { enabled: true },
  guides: { indentation: true, highlightActiveIndentation: true, bracketPairs: 'active' },
  lineNumbersMinChars: 3, lineDecorationsWidth: 12, padding: { top: 12, bottom: 12 },
  renderWhitespace: 'selection', fontWeight: 'normal', scrollBeyondLastLine: false,
}))
watch(display, value => editor.value?.updateOptions(value))

function completions(context) {
  return props.readOnly ? [] : pythonCompletions(context, [...pythonSnippets, ...props.snippets])
}
function run(action) {
  editor.value.focus()
  editor.value.trigger('python-package', action)
}
function jump({ lineNumber, column }) {
  editor.value.setPosition({ lineNumber, column })
  editor.value.revealLineInCenterIfOutsideViewport(lineNumber)
  editor.value.focus()
}
function trackCursor() {
  const view = editor.value
  const selection = view.getSelection()
  if (!selection) return
  cursor.value = { ...view.getPosition(), selected: view.getModel().getValueLengthInRange(selection) }
}
function updateOutline() {
  const model = editor.value?.getModel()
  if (model && python.value && props.showOutline) emit('outline', pythonOutline(model))
}
watch(() => props.showOutline, updateOutline)

const markerOwner = 'package-file-format'
async function format(model, options, token) {
  if (props.readOnly || formatting.value || model !== editor.value?.getModel()) return []
  const current = () => !token.isCancellationRequested && !props.readOnly && editor.value?.getModel() === model
  formatting.value = true
  try {
    const source = model.getValue()
    const text = await formatPackageFile(props.language, props.tab.path, source, model.getEOL())
    if (!current()) return []
    if (text === source) { ElMessage.info('当前文件已符合格式规范'); return [] }
    return [{ range: model.getFullModelRange(), text }]
  } catch (cause) {
    if (!current()) return []
    if (cause.position) {
      const { lineNumber, column } = model.validatePosition(cause.position)
      issue.value = { lineNumber, column, message: cause.message }
      window.monaco.editor.setModelMarkers(model, markerOwner, [{
        severity: window.monaco.MarkerSeverity.Error, message: cause.message,
        startLineNumber: lineNumber, endLineNumber: lineNumber, startColumn: column, endColumn: column + 1,
      }])
    }
    ElMessage.error('格式化失败，原文已保留。' + cause.message)
    return []
  } finally {
    formatting.value = false
  }
}

let outlineTimer
const bindings = []
function bindDefinitions(view, model, monaco) {
  let pointer, pressed, link
  let decorations = []
  const modified = event => (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey
  const resolve = position => position && pythonDefinitionLink(model, position, props.tab.path, props.hasSource)
  function highlight(position) {
    const next = resolve(position)
    if (link?.from === next?.from && link?.to === next?.to) return
    link = next
    decorations = view.deltaDecorations(decorations, link ? [{
      range: monaco.Range.fromPositions(model.getPositionAt(link.from), model.getPositionAt(link.to)),
      options: { description: 'python-definition', inlineClassName: 'python-definition-link' },
    }] : [])
  }
  function clear() {
    pointer = pressed = null
    highlight(null)
  }
  const position = target => target.type === monaco.editor.MouseTargetType.CONTENT_TEXT ? target.position : null
  bindings.push(
    view.onMouseMove(({ event, target }) => {
      pointer = position(target)
      highlight(modified(event) && !event.buttons ? pointer : null)
    }),
    view.onKeyDown(event => highlight(modified(event) && ['Control', 'Meta'].includes(event.browserEvent.key) ? pointer : null)),
    view.onKeyUp(() => highlight(null)),
    view.onMouseDown(({ event, target }) => {
      pressed = modified(event) && event.leftButton ? position(target) : null
    }),
    view.onMouseUp(({ event, target }) => {
      const click = pressed && event.leftButton && modified(event) && pressed.equals(position(target))
      clear()
      if (click) {
        const ref = resolve(target.position)
        if (ref) emit('definition', ref.target)
      }
    }),
    view.onMouseLeave(clear), view.onDidBlurEditorWidget(clear), view.onDidChangeModelContent(clear),
    view.addAction({
      id: 'tianshu.python.definition', label: '转到定义', keybindings: [monaco.KeyCode.F12],
      contextMenuGroupId: 'navigation', contextMenuOrder: 1,
      run() {
        const ref = resolve(view.getPosition())
        if (ref) emit('definition', ref.target)
        else ElMessage.info('当前模型包中未找到对应定义')
      },
    }),
    { dispose: clear },
  )
}
function ready(view) {
  const monaco = window.monaco
  const model = props.tab.model || monaco.editor.createModel(props.value, props.language)
  editor.value = view
  view.setModel(model)
  followMonacoContentHeight([view], height => { contentHeight.value = height })
  if (formattable.value) model.updateOptions({ tabSize: options.value.tabSize, insertSpaces: true })
  if (props.tab.view) view.restoreViewState(props.tab.view)
  emit('ready', model)
  const { insertSpaces, tabSize } = model.getOptions()
  indent.value = (insertSpaces ? '空格 ' : '制表符 ') + tabSize
  eol.value = model.getEOL() === '\r\n' ? 'CRLF' : 'LF'
  trackCursor()
  bindings.push(view.onDidChangeCursorSelection(trackCursor))
  if (props.fullscreen) view.focus()
  const selector = { language: model.getLanguageId(), scheme: model.uri.scheme, pattern: model.uri.path }
  if (formattable.value && props.writable) {
    // 针对这一份文档选择包内格式化器，避免 JSON 等内置提供器抢先改写内容。
    bindings.push(monaco.languages.registerDocumentFormattingEditProvider({ ...selector, exclusive: true }, {
      provideDocumentFormattingEdits: format,
    }))
    bindings.push(view.addAction({
      id: 'tianshu.package.format', label: '格式化当前文件', precondition: '!editorReadonly',
      keybindings: [monaco.KeyMod.Shift | monaco.KeyMod.Alt | monaco.KeyCode.KeyF],
      run: () => run('editor.action.formatDocument'),
    }))
  }
  bindings.push(view.onDidChangeModelContent(() => {
    if (issue.value) {
      issue.value = null
      monaco.editor.setModelMarkers(model, markerOwner, [])
    }
    clearTimeout(outlineTimer)
    if (python.value && props.showOutline) outlineTimer = setTimeout(updateOutline, 250)
  }))
  if (!python.value) return
  bindDefinitions(view, model, monaco)
  bindings.push(monaco.languages.registerDocumentSymbolProvider(selector, {
    provideDocumentSymbols: target => pythonOutline(target).map(symbol => {
      const { name, kind, lineNumber, column, endLine } = symbol
      return { name, kind: monaco.languages.SymbolKind[kind], tags: [], detail: '',
        range: new monaco.Range(lineNumber, column, endLine, target.getLineMaxColumn(endLine)),
        selectionRange: new monaco.Range(lineNumber, column, lineNumber, column + name.length) }
    }),
  }))
  updateOutline()
}
onBeforeUnmount(() => {
  clearTimeout(outlineTimer)
  for (const binding of bindings) binding.dispose()
  const model = editor.value?.getModel()
  if (model && issue.value) window.monaco.editor.setModelMarkers(model, markerOwner, [])
  editor.value = null
})
defineExpose({ getEditor: () => editor.value, jump })
</script>

<style scoped>
.package-editor { min-width: 0; min-height: 0; display: flex; flex: 1; flex-direction: column; }
.command-bar, .editor-commands, .editor-status { display: flex; align-items: center; flex-wrap: wrap; }
.command-bar { padding: 5px 10px; gap: 4px 12px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.file-path { flex: 1 1 110px; min-width: 0; font-size: 13px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: var(--tianshu-text-secondary); }
.editor-commands { gap: 4px; }
button { display: inline-flex; align-items: center; gap: 5px; font: inherit; background: none; color: inherit; cursor: pointer; border: none; border-radius: 4px; }
.editor-commands button { height: 28px; padding: 0 7px; font-size: 13px; color: var(--tianshu-text-primary); }
.editor-commands .el-icon { font-size: 16px; }
button:disabled { opacity: .55; cursor: default; }
button:not(:disabled):is(:hover, :focus-visible, [aria-pressed="true"]) { color: var(--tianshu-primary-text); background-color: var(--tianshu-bg-muted); }
.package-editor :deep(.monaco-editor-container) { border: 0; border-radius: 0; font-variation-settings: normal; contain: size; }
.package-editor :deep(.minimap) { cursor: pointer; }
.package-editor :deep(.minimap-slider) { cursor: grab; box-shadow: inset 0 0 0 1px var(--tianshu-primary-text); }
.package-editor :deep(.minimap-slider.active) { cursor: grabbing; }
.python-files:not(.python-files--fullscreen) .package-editor,
.python-files:not(.python-files--fullscreen) .package-editor :deep(.monaco-editor-container) { flex: 1 0 auto; }
.package-editor :deep(.python-definition-link) { cursor: pointer; color: var(--tianshu-primary-text); text-decoration: underline; text-underline-offset: 2px; }
.python-files--fullscreen .package-editor :deep(.monaco-editor-container),
.python-files--fullscreen .file-fallback { flex: 1; min-height: 160px; }
.file-fallback :deep(textarea) { height: 100%; }
.editor-status { flex-shrink: 0; padding: 4px 12px; min-height: 30px; gap: 4px 14px; border-top: 1px solid var(--tianshu-border); background: var(--tianshu-bg-surface); color: var(--tianshu-text-secondary); font-size: 12px; }
.cursor-position { margin-inline-start: auto; font-variant-numeric: tabular-nums; }
.language { color: var(--tianshu-primary-text); }
.syntax-issue { color: var(--tianshu-danger-text); }
@container python-files (max-width: 980px) { .shortcuts { display: none; } }
@container python-files (max-width: 600px) {
  .command-bar { padding-inline: 6px; }
  .editor-commands { gap: 2px; }
  .editor-commands button { padding-inline: 5px; }
  .editor-status { gap: 4px 8px; }
}
</style>
