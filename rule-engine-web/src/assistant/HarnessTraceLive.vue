<template>
  <section class="ts-live-trace" aria-label="Harness 实时轨迹">
    <ol v-if="trace.length" ref="traceList" class="ts-live-trace-list">
      <li v-for="(item, index) in trace" :key="item.id || index">
        <span class="ts-live-trace-dot" :class="'is-' + item.status" aria-hidden="true"></span>
        <div class="ts-live-trace-line" :title="lineText(item)">
          <strong>{{ item.label }}</strong>
          <span> · {{ formatOffset(item.offsetMs) }}<template v-if="item.turn != null"> · 第 {{ item.turn }} 轮</template></span>
          <span v-if="item.detail"> · {{ item.detail }}</span>
        </div>
      </li>
    </ol>
    <p v-else class="ts-live-trace-empty">等待 Harness 事件…</p>
    <footer>仅展示安全运行摘要，参数值、提示词和模型思考正文已隐藏。</footer>
  </section>
</template>

<script setup>
import { nextTick, ref, watch } from 'vue'

const props = defineProps({
  trace: { type: Array, default: () => [] },
  pending: { type: Boolean, default: false },
})
const traceList = ref()

function scrollToLatest() {
  const element = traceList.value
  if (element) element.scrollTop = element.scrollHeight
}

async function keepLatestVisible() {
  await nextTick()
  scrollToLatest()
}

watch(() => props.trace.length, () => {
  if (props.pending) keepLatestVisible()
})
watch(() => props.pending, (value, previous) => {
  if (!value && !previous) return
  keepLatestVisible()
})

function formatOffset(value) {
  const milliseconds = Number(value) || 0
  return milliseconds < 1000 ? milliseconds + ' ms' : (milliseconds / 1000).toFixed(1) + ' 秒'
}
function lineText(item) {
  return [
    item.label,
    formatOffset(item.offsetMs),
    item.turn == null ? '' : '第 ' + item.turn + ' 轮',
    item.detail,
  ]
    .filter(Boolean)
    .join(' · ')
}
</script>

<style scoped>
.ts-live-trace {
  margin: 6px 0 12px;
  overflow: hidden;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 12px;
  background: var(--tianshu-bg-muted);
}
.ts-live-trace-list {
  display: grid;
  gap: 0;
  max-height: 250px;
  margin: 0;
  padding: 4px 12px;
  overflow: auto;
  list-style: none;
}
.ts-live-trace-list li {
  display: grid;
  grid-template-columns: 10px minmax(0, 1fr);
  align-items: center;
  gap: 8px;
  min-height: 34px;
  padding: 5px 0;
}
.ts-live-trace-line {
  min-width: 0;
  overflow: hidden;
  color: var(--tianshu-text-secondary);
  font-size: 13px;
  line-height: 1.35;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ts-live-trace-line strong { color: var(--tianshu-text-primary); font-weight: 600; }
.ts-live-trace-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--tianshu-text-tertiary); }
.ts-live-trace-dot.is-running { background: var(--el-color-warning); }
.ts-live-trace-dot.is-success { background: var(--el-color-success); }
.ts-live-trace-dot.is-error { background: var(--el-color-danger); }
.ts-live-trace-empty {
  margin: 0;
  padding: 10px 12px;
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  white-space: nowrap;
}
.ts-live-trace footer {
  padding: 8px 12px 10px;
  border-top: 1px solid var(--tianshu-border-subtle);
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
  line-height: 1.3;
  white-space: nowrap;
}
</style>
