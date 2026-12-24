<template>
  <div v-if="available.length" class="source-version-fields">
    <div v-for="id in available" :key="id" class="source-version-field">
      <span>{{ name(id) }}</span>
      <resource-version-select :resource-type="type" :resource-id="id" :disabled="disabled"
        :model-value="selection(id)" @change="update(id, $event)" />
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import ResourceVersionSelect from './ResourceVersionSelect.vue'
import { sourceSelections } from '@/utils/sourceVersions'

const props = defineProps({
  disabled: Boolean,
  modelValue: { type: Array, default: () => [] },
  type: { type: String, required: true },
  ids: { type: Array, default: () => [] },
  resources: { type: Array, default: () => [] },
})
const emit = defineEmits(['update:modelValue'])
const available = computed(() => (props.ids || []).filter(id => /^[1-9]\d*$/.test(String(id))
  && !(props.type === 'FIELD_VALIDATION' && props.resources?.some(row => String(row.id) === String(id) && row.builtIn))))
const selected = computed(() => sourceSelections(props.modelValue, props.type, available.value))
function name(id) {
  const item = props.resources?.find(row => String(row.id) === String(id))
  if (props.type === 'FIELD_VALIDATION') return item?.validationName || '校验规则 #' + id
  return props.type === 'LIST_LIBRARY' ? (item?.listName || item?.name || '名单库 #' + id) + ' 版本' : '引用版本'
}
function selection(id) {
  return selected.value.find(item => String(item.refId) === String(id)) || { versionMode: 'LATEST' }
}
function update(id, choice) {
  const choices = selected.value.filter(item => String(item.refId) !== String(id))
  if (choice.versionMode === 'FIXED') choices.push({
    refType: props.type, refId: id, versionMode: 'FIXED', versionSource: 'BUSINESS_VERSION',
    versionId: String(choice.versionId), displayVersion: choice.version,
  })
  emit('update:modelValue', choices)
}
</script>

<style scoped>
.source-version-fields { width: 100%; margin-top: 6px; min-width: 0; }
.source-version-field { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 10px; }
.source-version-field + .source-version-field { margin-top: 6px; }
.source-version-field > span { color: var(--el-text-color-regular); overflow-wrap: anywhere; }
.source-version-field :deep(.resource-version-control) { flex: 1 1 190px; }
</style>
