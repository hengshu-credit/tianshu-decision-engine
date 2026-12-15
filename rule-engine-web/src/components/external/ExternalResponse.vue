<template>
  <section class="response-assembly" aria-label="响应组装预览">
    <header>
      <strong>响应组装预览</strong>
      <el-tag v-if="result.networkCalled === false" type="info" size="small">样例推演 · 未发送</el-tag>
      <span v-if="result.responseBranchId != null">命中分支 <b>{{ branch?.name || result.responseBranchId }}</b></span>
      <span v-else>未记录命中分支</span>
    </header>
    <external-condition v-if="branch?.condition" :condition="branch.condition" />
    <div v-if="mapping.length" class="mapping-table">
      <div v-for="(item,index) in mapping" :key="item.id || index" class="mapping-row">
        <external-value :value="item.value" />
        <span aria-hidden="true">→</span>
        <code>{{ item.path || '整体输出' }}</code>
        <preview-code-editor v-if="item.actual && typeof item.actual === 'object'" class="assembled-json"
          :value="JSON.stringify(item.actual, null, 2)" :label="item.path || '整体输出'" />
        <strong v-else-if="item.actual !== undefined" class="assembled-value">= {{ JSON.stringify(item.actual) }}</strong>
        <span v-else class="unresolved">未定位到输出值</span>
      </div>
    </div>
    <external-bodies :bodies="bodies" />
  </section>
</template>

<script setup>
import { computed } from 'vue'
import ExternalCondition from './ExternalCondition.vue'
import ExternalBodies from './ExternalBodies.vue'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import ExternalValue from './ExternalValue.vue'
import { decodeObject, maskExternal } from '@/utils/externalPreview'
import { parseRestrictedJsonPath } from '@/utils/restrictedJsonPath'
const props = defineProps({ data: { type: [String, Object], required: true }, branches: { type: Array, default: () => [] } })
const result = computed(() => decodeObject(props.data) || {})
// 点击的样例所属分支与后端按顺序匹配的分支可能不同，只认服务端实际返回的 ID。
const branch = computed(() => {
  const id = result.value.responseBranchId
  if (id == null) return null
  const matches = props.branches.filter(b => b?.id != null && String(b.id) === String(id))
  return matches.length === 1 ? maskExternal(matches[0]) : null
})
// 仅从服务端已组装的结果读取，保留带点的键名与数组下标，不在前端重新执行表达式。
const output = computed(() => maskExternal(result.value.body))
function assembled(path) {
  if (!path) return output.value
  if (typeof path !== 'string') return undefined
  const keys = parseRestrictedJsonPath(path.startsWith('$') ? path : (path.startsWith('[') ? '$' : '$.') + path)
  return keys?.reduce((obj, key) => obj && typeof obj === 'object' && Object.hasOwn(obj, key) ? obj[key] : undefined, output.value)
}
const mapping = computed(() => {
  const selected = branch.value
  if (!selected) return []
  if (selected.mode === 'VALUE') return [{ path: selected.outputPath, value: selected.value, actual: assembled(selected.outputPath) }]
  return Array.isArray(selected.outputFields) ? selected.outputFields.map(item => ({ ...item, actual: assembled(item.path) })) : []
})
const bodies = computed(() => [
  { label: '供应商样例 · response.body', value: maskExternal(result.value.response?.body) },
  { label: '组装结果 · body', value: output.value },
])
</script>
<style scoped>
.response-assembly { container: response / inline-size; padding: 12px; background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border); border-radius: 6px; min-width: 0; font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
header, .mapping-row { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; }
header { margin-bottom: 12px; }
header b, .mapping-row code { color: var(--tianshu-primary-text); }
.mapping-table { margin: 12px 0; }
.assembled-json { flex-basis: 100%; }
.assembled-value { white-space: pre-wrap; max-width: 100%; max-height: 85px; overflow: auto; color: var(--tianshu-success-text); }
.unresolved { font-size: 12px; color: var(--tianshu-text-tertiary); }
.mapping-row { padding: 8px 0; border-top: 1px solid var(--tianshu-border-subtle); }
</style>
