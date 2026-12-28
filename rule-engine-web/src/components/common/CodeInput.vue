<template>
  <div class="code-input" :data-language="language" :data-label="label">
    <div class="code-bar">
      <span>{{ language.toUpperCase() }}</span>
      <span v-if="locked">只读</span>
      <el-button v-else-if="language === 'json'" link size="small" type="primary"
        :aria-label="'格式化' + label" @click="formatJson">格式化</el-button>
      <slot v-if="!locked" name="actions" />
    </div>
    <monaco-editor v-if="!failed" ref="source" :value="text" :language="language" :read-only="locked"
      :completion-provider="completionProvider" :hover-provider="hoverProvider" :signature-help-provider="signatureHelpProvider"
      @editor-ready="emit('editor-ready', $event)"
      :height="currentHeight + 'px'" :options="editorOptions" @update:value="change" @load-error="failed = true" />
    <textarea v-else :value="text" :placeholder="placeholder" :aria-label="label" :readonly="locked"
      :style="{ height: currentHeight + 'px' }" spellcheck="false" @input="change($event.target.value)" />
    <editor-height-handle v-if="failed || locked || !['javascript', 'ql'].includes(language)"
      v-model="currentHeight" :initial="height" :min="Math.min(80, height)" :label="'调整' + label + '高度'" />
  </div>
</template>

<script setup>
import { computed, inject, ref, watch } from 'vue'
import { ElMessage, formContextKey } from 'element-plus'
import { formatJsonText } from '@/utils/formatJsonText'
import MonacoEditor from '@/components/MonacoEditor.vue'
import EditorHeightHandle from './EditorHeightHandle.vue'

const props = defineProps({
  modelValue: String,
  label: { type: String, required: true },
  height: { type: Number, default: 180 },
  language: { type: String, default: 'json' },
  readOnly: Boolean,
  disabled: Boolean,
  options: Object,
  placeholder: String,
  completionProvider: Function,
  hoverProvider: Function,
  signatureHelpProvider: Function,
})
const emit = defineEmits(['update:modelValue', 'editor-ready'])
const form = inject(formContextKey, null)
const source = ref(null)
const failed = ref(false)
const text = computed(() => props.modelValue ?? '')
const currentHeight = ref(props.height)
watch(() => props.height, value => { currentHeight.value = value })
const locked = computed(() => props.readOnly || props.disabled || form?.disabled || Boolean(props.options?.readOnly))
const editorOptions = computed(() => ({
  lineNumbersMinChars: 3, formatOnPaste: false, formatOnType: false,
  placeholder: props.placeholder, ...props.options, ariaLabel: props.label, readOnly: locked.value,
}))
function change(value) {
  if (!locked.value && value !== text.value) emit('update:modelValue', value)
}
function formatJson() {
  if (locked.value) return
  try {
    // 只调整空白，保留键顺序、转义字符、长整数与小数原文。
    const formatted = formatJsonText(text.value)
    if (formatted === text.value) return
    const editor = source.value?.getEditor()
    if (!editor) return change(formatted)
    editor.pushUndoStop()
    editor.executeEdits('format-json', [{ range: editor.getModel().getFullModelRange(), text: formatted }])
    editor.pushUndoStop()
    editor.focus()
  } catch (error) {
    ElMessage.error(error.message || '请检查 JSON 格式')
  }
}
</script>

<style scoped>
.code-input { display: block; width: 100%; min-width: 0; text-align: left; line-height: normal; }
.code-bar { display: flex; justify-content: space-between; align-items: center; gap: 8px; min-height: 28px; padding: 0 10px; font-size: 12px; color: var(--tianshu-text-secondary); background: var(--tianshu-bg-muted); border-radius: 4px 4px 0 0; }
.code-input :deep(.monaco-editor-container) { box-sizing: border-box; border-radius: 0; }
.code-input textarea { display: block; box-sizing: border-box; width: 100%; resize: none; color: var(--tianshu-text-primary); background: var(--tianshu-bg-soft); border: 1px solid var(--tianshu-border); font-family: monospace; }
</style>
