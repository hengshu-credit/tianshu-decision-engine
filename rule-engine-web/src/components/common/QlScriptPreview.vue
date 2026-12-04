<template>
  <div class="ql-script-preview">
    <div v-if="value" class="ql-script-preview__tools" @dblclick.stop>
      <el-switch v-model="showReferences" size="small" active-text="显示引用名称与版本" aria-label="显示引用名称与版本" />
    </div>
    <pre v-bind="$attrs" class="ql-script-preview__code"><script-fragments /></pre>
  </div>
</template>
<script setup>
import { computed, h, ref } from 'vue'
import { contentPartClass } from '@/utils/contentReference'
import { normalizeQlEditorReferences } from '@/utils/qlEditorIntelligence'
import { historicalBindingReferences } from '@/utils/versionSnapshot'
import { collectQlScriptReferences, createQlReferenceCatalog, qlReferenceDisplayParts } from '@/utils/qlScriptReferences'

defineOptions({ inheritAttrs: false })
const props = defineProps({
  value: { type: String, default: '' },
  emptyText: { type: String, default: '' },
  references: { type: Array, default: null },
  functions: { type: Array, default: () => [] },
  bindings: { type: Array, default: () => [] },
  versionReferences: { type: Array, default: () => [] },
})
const showReferences = ref(true)
const references = computed(() => normalizeQlEditorReferences(props.references ?? historicalBindingReferences(props.bindings)))
const catalog = computed(() => createQlReferenceCatalog(references.value, props.functions, props.bindings))
const segments = computed(() => {
  const script = props.value
  if (!script || !showReferences.value) return [{ text: script || props.emptyText }]
  const matches = collectQlScriptReferences(script, references.value, props.functions, props.bindings, props.versionReferences, catalog.value)
  const result = []
  let cursor = 0
  for (const match of matches.sort((a, b) => a.start - b.start)) {
    if (match.start < cursor) continue
    if (match.start > cursor) result.push({ text: script.slice(cursor, match.start) })
    result.push({ text: script.slice(match.start, match.end), parts: qlReferenceDisplayParts(match), inlineMetadata: match.inlineMetadata })
    cursor = match.end
  }
  if (cursor < script.length) result.push({ text: script.slice(cursor) })
  return result
})
function ScriptFragments() {
  return segments.value.map(segment => {
    if (!segment.parts) return segment.text
    return h('span', { class: 'content-ref', title: segment.parts.map(part => part.title).join(' · ') }, segment.parts.map(part => {
      const sourceCode = part.key === 'code' && !segment.inlineMetadata
      return h('span', {
        class: contentPartClass(part), 'aria-label': part.title,
        'data-content-part': part.key, 'data-label': sourceCode ? undefined : part.text,
      }, sourceCode ? segment.text : '')
    }))
  })
}
</script>
<style scoped>
.ql-script-preview { min-width: 0; }
.ql-script-preview__tools { display: flex; justify-content: flex-end; margin-bottom: 4px; }
.ql-script-preview__code {
  margin: 0; padding: 8px 10px; min-width: 0;
  border: 1px solid var(--tianshu-border-subtle); border-radius: 4px;
  background: var(--tianshu-bg-muted); color: var(--tianshu-text-primary);
  font: 12px/1.6 Consolas, monospace; white-space: pre-wrap; overflow-wrap: anywhere;
}
/* 只让源码成为可选择的文字，跨越引用复制时仍能得到可执行原文。 */
.ql-script-preview__code :deep([data-label])::before { content: attr(data-label); user-select: none; }
.ql-script-preview__code :deep(.content-ref) { flex-wrap: wrap; }
</style>
