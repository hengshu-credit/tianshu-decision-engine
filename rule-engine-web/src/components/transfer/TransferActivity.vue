<template>
  <section v-if="activity" class="transfer-activity" :aria-label="activity.title + '进度'">
    <div class="activity-summary">
      <strong>{{ activity.status === 'running' ? activity.phase : activity.title }}</strong>
      <span v-if="traffic">
        {{ transferSize(traffic.done) }}<template v-if="traffic.total"> / {{ transferSize(traffic.total) }}</template>
        <template v-if="traffic.speed && activity.status === 'running'"> · {{ transferSize(traffic.speed) }}/秒</template>
      </span>
      <span>{{ activity.status === 'running' ? '已用' : '耗时' }} {{ elapsed }}</span>
    </div>
    <div class="progress-line">
      <el-progress :percentage="progress" :status="barStatus" :show-text="false" />
      <span v-if="activity.status === 'failed'" role="status">执行失败</span>
      <span v-else-if="activity.status === 'warning'" role="status">待处理</span>
      <span v-else>{{ progress }}%</span>
    </div>
    <button type="button" class="current-action" :aria-label="'查看' + activity.title + '执行日志'" @click="visible = true">
      {{ currentMessage }}
    </button>
    <span v-if="activity.status === 'running'" class="activity-hint">可切换菜单，刷新页面会断开进度跟踪</span>
    <el-dialog v-if="active" v-model="visible" :title="activity.title + '执行日志'" width="720px" append-to-body>
      <ol class="action-log">
        <li v-for="(entry, index) in activity.entries" :key="index">
          <time>{{ formatTime(entry.time) }}</time><span>{{ entry.message }}</span>
        </li>
      </ol>
      <template v-if="hasResult" #footer>
        <el-button @click="openResult">查看导入结果</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, ref, watch, watchEffect } from 'vue'
import { transferSize } from '@/api/transferTask'

const props = defineProps({ activity: Object, active: Boolean, hasResult: Boolean })
const emit = defineEmits(['show-result'])
const visible = ref(false)
const now = ref(Date.now())
const traffic = computed(() => props.activity?.traffic)
const progress = computed(() => {
  if (traffic.value?.total && props.activity.status === 'running') {
    return Math.min(100, Math.floor(100 * traffic.value.done / traffic.value.total))
  }
  return props.activity.percent
})
watchEffect(cleanup => {
  if (!props.active || props.activity?.status !== 'running') return
  now.value = Date.now()
  const timer = setInterval(() => { now.value = Date.now() }, 1000)
  cleanup(() => clearInterval(timer))
})
const elapsed = computed(() => {
  const { startedAt, endedAt } = props.activity
  const seconds = Math.max(0, Math.floor(((endedAt || now.value) - startedAt) / 1000))
  return seconds < 60 ? seconds + ' 秒' : Math.floor(seconds / 60) + ' 分 ' + seconds % 60 + ' 秒'
})
function openResult() {
  visible.value = false
  emit('show-result')
}
const currentMessage = computed(() => props.activity?.entries.at(-1)?.message || props.activity?.title)
const barStatus = computed(() => ({ success: 'success', failed: 'exception', warning: 'warning' })[props.activity?.status])
const timeFormatter = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })
const formatTime = value => timeFormatter.format(value)
watch(() => [props.active, props.activity], () => { visible.value = false })
</script>

<style scoped>
.transfer-activity { display: grid; grid-template-columns: minmax(0, 1fr); gap: 4px; min-width: 0; margin-top: 12px; padding: 12px; border-radius: 8px; background: var(--el-fill-color-extra-light); }
.activity-summary, .activity-hint { color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.5; }
.activity-summary { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 12px; font-variant-numeric: tabular-nums; }
.activity-summary strong { margin-right: auto; font-size: 13px; color: var(--el-text-color-primary); }
.progress-line { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 8px; font-size: 12px; font-variant-numeric: tabular-nums; }
.current-action { width: fit-content; max-width: 100%; min-width: 0; padding: 2px 0; border: 0; background: transparent; color: var(--el-color-primary); font: inherit; font-size: 13px; line-height: 1.5; text-align: left; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; cursor: pointer; }
.current-action:hover, .current-action:focus-visible { text-decoration: underline; }
.action-log { margin: 0; padding: 0; list-style: none; }
.action-log li { display: grid; grid-template-columns: auto minmax(0, 1fr); align-items: baseline; gap: 12px; padding: 6px 0; }
.action-log time { color: var(--el-text-color-secondary); font-variant-numeric: tabular-nums; }
.action-log span { overflow-wrap: anywhere; }
</style>
