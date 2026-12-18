<template>
  <div class="package-version">
    <el-autocomplete :key="name + '/' + newerThan" :model-value="modelValue" :fetch-suggestions="suggest" :debounce="150"
      :disabled="disabled" :aria-label="label" clearable :trigger-on-focus="true"
      placeholder="选择或输入版本，留空取最新兼容版" maxlength="128"
      @update:model-value="$emit('update:modelValue', $event)" />
    <small v-if="notice" role="status">{{ notice }}</small>
  </div>
</template>

<script setup>
import { onBeforeUnmount, ref, watch } from 'vue'
import { getPythonPackageVersions } from '@/api/pythonModel'

const props = defineProps({
  projectId: { type: [Number, String], default: null },
  name: { type: String, required: true },
  modelValue: { type: String, default: '' },
  newerThan: { type: String, default: '' },
  sourceId: { type: String, default: '' },
  label: { type: String, default: '目标版本' },
  disabled: Boolean,
})
defineEmits(['update:modelValue'])
const notice = ref('')
let request
let generation = 0
let search = 0
let timer

function versions() {
  if (!request) {
    const current = generation
    request = getPythonPackageVersions(props.projectId, props.name.trim(), props.newerThan, props.sourceId)
      .then(result => result.data || [])
      .catch(() => {
        if (current === generation) {
          notice.value = '版本查询失败，可手动填写或再次点击重试'
          request = null
        }
        return []
      })
  }
  return request
}
function validName() {
  return /^[a-z0-9](?:[a-z0-9._-]*[a-z0-9])?$/i.test(props.name.trim())
}
async function suggest(term, callback) {
  const token = ++search
  clearTimeout(timer)
  if (!validName()) {
    notice.value = '请先填写包名'
    callback([])
    return
  }
  notice.value = ''
  const available = await versions()
  if (token !== search) return
  if (!available.length && !notice.value) notice.value = '没有可选版本，可手动填写'
  const filter = term.trim().toLowerCase()
  callback(available.filter(v => v.toLowerCase().includes(filter)).map(value => ({ value })))
}
function reset() {
  generation++
  search++
  request = null
  notice.value = ''
  clearTimeout(timer)
}
watch(() => [props.name, props.projectId, props.newerThan, props.sourceId], () => {
  reset()
  if (validName() && !props.disabled) timer = setTimeout(versions, 550)
})
onBeforeUnmount(reset)
</script>

<style scoped>
.package-version, .package-version :deep(.el-autocomplete) { width: 100%; min-width: 0; }
small { display: block; line-height: 1.5; color: var(--el-text-color-secondary); }
</style>
