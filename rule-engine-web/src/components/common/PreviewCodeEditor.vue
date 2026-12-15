<template>
  <div ref="host" class="preview-code-editor" :data-language="language" :aria-busy="active && !ready && !failed">
    <div v-if="active && !failed" :class="{ preparing: !ready }">
      <monaco-editor :value="value" :language="language" read-only :enable-intelligence="false"
        :height="fitContent ? 'auto' : height + 'px'" :options="options"
        :references="references" :functions="functions"
        @editor-ready="onReady" @load-error="failed = true" />
    </div>
    <pre v-if="!ready" class="editor-source" :style="{ maxHeight: fitContent ? 'none' : height + 'px' }">{{ value }}</pre>
    <editor-height-handle v-if="!fitContent && ready && (contentHeight > initial || customHeight != null)"
      :label="'调整' + label + '高度'" :initial="initial" :model-value="height" :min="Math.min(80, initial)"
      :max="Math.max(initial, Math.min(contentHeight, 1200))" @update:model-value="resize" />
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import MonacoEditor from '@/components/MonacoEditor.vue'
import { monacoTypography } from '@/theme/monacoTheme'
import EditorHeightHandle from './EditorHeightHandle.vue'

const props = defineProps({
  value: { type: String, required: true },
  label: { type: String, default: '代码预览' },
  language: { type: String, default: 'json' },
  references: Array,
  functions: Array,
  fitContent: Boolean,
  minLines: { type: Number, default: 1 },
})
const host = ref(null)
const active = ref(false)
const ready = ref(false)
const failed = ref(false)
const customHeight = ref(null)
const contentHeight = ref(0)
const options = computed(() => ({
  ariaLabel: props.label, domReadOnly: true, lineNumbersMinChars: 3,
  renderLineHighlight: 'none', overviewRulerLanes: 0, renderValidationDecorations: 'off',
  wordWrap: 'on',
}))
const lineHeight = monacoTypography.lineHeight
const sourceFont = `${monacoTypography.fontSize}px/${lineHeight}px ${monacoTypography.fontFamily}`
const initial = computed(() => {
  const estimate = props.value.split('\n', 12).length * lineHeight + 18
  return Math.min(12 * lineHeight + 18, Math.max(props.minLines * lineHeight + 18, contentHeight.value || estimate))
})
const height = computed(() => customHeight.value ?? initial.value)
function resize(next) { customHeight.value = next === initial.value ? null : next }

let observer
let subscription
onMounted(() => {
  // 折叠的样例和视口外的大量调用记录不应占用编辑器模型。
  if (typeof IntersectionObserver === 'undefined') {
    active.value = true
    return
  }
  observer = new IntersectionObserver(entries => {
    if (!entries.some(entry => entry.isIntersecting)) return
    observer.disconnect()
    active.value = true
  }, { rootMargin: '200px 0px' })
  observer.observe(host.value)
})
function onReady(editor) {
  ready.value = true
  if (props.fitContent) return
  const measure = () => { contentHeight.value = Math.ceil(editor.getContentHeight()) + 2 }
  subscription = editor.onDidContentSizeChange(measure)
  measure()
}
watch(() => props.value, () => { customHeight.value = null })
onBeforeUnmount(() => {
  observer?.disconnect()
  subscription?.dispose()
})
</script>

<style scoped>
.preview-code-editor { min-width: 0; max-width: 100%; position: relative; white-space: normal; text-align: left; }
.preparing { position: absolute; inset: 0; visibility: hidden; }
.editor-source { box-sizing: border-box; margin: 0; padding: 8px 12px; border: 1px solid var(--tianshu-border); border-radius: 4px; background: var(--tianshu-bg-soft); color: var(--tianshu-text-primary); overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; font: v-bind(sourceFont); }
</style>
