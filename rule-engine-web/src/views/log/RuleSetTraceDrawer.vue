<template>
  <resource-workspace-drawer v-model="visible" title="执行追踪树" size="min(1640px, 96vw)" destroy-on-close @closed="emit('close')">
    <div class="rule-trace-content">
      <async-state :loading="loading" :error="error" loading-text="正在汇总执行追踪" @retry="load">
        <batch-trace-summary v-if="summary" :summary="summary" log-view @detail="emit('detail', $event)">
          <template #scope>
            <strong>{{ label(ruleSet) }}<template v-if="item"> / {{ label(item) }}</template></strong>
            <span v-if="scope.projectName || scope.projectCode">项目 {{ scope.projectName || scope.projectCode }}</span>
            <span>{{ scope.startTime || '不限起点' }} 至 {{ scope.endTime || '不限终点' }}</span>
            <span>执行 {{ (item || ruleSet).evaluationCount }} 次 · 命中 {{ (item || ruleSet).hitCount }} 次</span>
          </template>
        </batch-trace-summary>
      </async-state>
    </div>
  </resource-workspace-drawer>
</template>

<script setup>
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AsyncState from '@/components/common/AsyncState.vue'
import ResourceWorkspaceDrawer from '@/components/common/ResourceWorkspaceDrawer.vue'
import BatchTraceSummary from '@/views/test/BatchTraceSummary.vue'
import { getRuleSetTrace } from '@/api/runtimeLog'

const props = defineProps({ selection: { type: Object, required: true } })
const emit = defineEmits(['close', 'detail'])
const { ruleSet, item, scope } = props.selection
const visible = ref(true)
const loading = ref(false)
const error = ref('')
const summary = shallowRef(null)
const label = row => [row.ruleName, row.ruleCode].filter(Boolean).join(' · ') || '未命名规则'
let controller

async function load() {
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  summary.value = null
  error.value = ''
  const traceKey = ruleSet.traceKey || (ruleSet.ruleId != null ? 'ID:' + ruleSet.ruleId : '')
  if (!traceKey || (item && !item.itemKey)) {
    error.value = '这条统计缺少追踪定位信息，请重新查询命中统计。'
    return
  }
  loading.value = true
  try {
    const { data } = await getRuleSetTrace({ ...scope, traceKey, itemKey: item?.itemKey }, signal)
    if (signal.aborted) return
    if (!data?.root || !Array.isArray(data.rootPaths)) throw new Error('未取得有效的追踪汇总')
    summary.value = data
  } catch (err) {
    if (!signal.aborted) error.value = err.message || '加载执行追踪失败'
  } finally {
    if (!signal.aborted) loading.value = false
  }
}
watch(visible, open => { if (!open) controller?.abort() })
onBeforeUnmount(() => controller?.abort())
load()
</script>

<style scoped>
.rule-trace-content { container-type: inline-size; min-width: 0; padding-bottom: 16px; }
</style>
