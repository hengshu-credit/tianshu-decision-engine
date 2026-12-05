<template>
  <el-alert v-if="label" :title="label" :type="type" :closable="false" show-icon>
    <p v-if="rollout?.errorMessage">{{ rollout.errorMessage }}</p>
    <span v-if="rollout?.executionDigest">执行摘要 <code>{{ rollout.executionDigest }}</code></span>
    <el-button v-if="error || rollout?.state === 'FAILED'" link @click="load">刷新状态</el-button>
  </el-alert>
</template>
<script setup>
import { computed, onActivated, onBeforeUnmount, onDeactivated, ref, watch } from 'vue'
import { getPythonRollout } from '@/api/pythonModel'

const props = defineProps({ request: { type: Object, required: true } })
const emit = defineEmits(['state', 'completed'])
const labels = { QUEUED: '审核已同意，等待准备候选版本', PREPARING: '审核已同意，候选版本正在预热', READY: '候选已就绪，等待生效事务',
  COMPLETED: '候选版本已生效', FAILED: '候选准备失败，当前生产版本继续服务', INVALID: '此次审核决定已失效' }
const rollout = ref(null)
const error = ref('')
const label = computed(() => error.value || labels[rollout.value?.state] || '')
const type = computed(() => error.value || ['FAILED','INVALID'].includes(rollout.value?.state) ? 'error' : rollout.value?.state === 'COMPLETED' ? 'success' : 'info')
let generation = 0
let timer
let active = true
function stop() { generation++; clearTimeout(timer) }
async function load() {
  stop()
  if (!active || !['PENDING','APPROVED'].includes(props.request.status)) return
  const request = generation
  error.value = ''
  try {
    const { data } = await getPythonRollout(props.request.resourceId, props.request.id)
    if (generation !== request) return
    rollout.value = data
    emit('state', data?.state)
    if (data?.state === 'COMPLETED' && props.request.status === 'PENDING') emit('completed')
    else if (['QUEUED','PREPARING','READY'].includes(data?.state)) timer = setTimeout(load, 2000)
  } catch (cause) { if (generation === request) error.value = cause.message || '候选版本状态读取失败' }
}
watch(() => [props.request.id, props.request.status], () => { rollout.value = null; emit('state', null); load() }, { immediate: true })
onDeactivated(() => { active = false; stop() })
onActivated(() => { if (!active) { active = true; load() } })
onBeforeUnmount(() => { active = false; stop() })
defineExpose({ load })
</script>
