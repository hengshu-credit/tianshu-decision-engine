<template>
  <section class="ts-live-trace" aria-label="Harness 实时轨迹">
    <header class="ts-live-trace-head">
      <div>
        <strong>Harness 实时轨迹</strong>
        <small>{{ pending ? '正在执行' : '执行完成' }} · {{ trace.length }} 个事件</small>
      </div>
      <div class="ts-live-trace-actions">
        <span v-if="pending" class="ts-live-trace-state">接收中</span>
        <span v-else class="ts-live-trace-state is-done">已保留</span>
        <button
          type="button"
          class="ts-live-trace-toggle"
          :aria-expanded="expanded"
          :aria-label="expanded ? '收起实时轨迹' : '展开实时轨迹'"
          @click="expanded = !expanded"
        >{{ expanded ? '收起' : '展开' }}</button>
      </div>
    </header>
    <div v-show="expanded" class="ts-live-trace-body">
      <ol v-if="trace.length" ref="traceList" class="ts-live-trace-list">
        <li v-for="(item, index) in trace" :key="item.id || index">
          <span class="ts-live-trace-dot" :class="'is-' + item.status" aria-hidden="true"></span>
          <div>
            <strong>{{ item.label }}</strong>
            <small>{{ formatOffset(item.offsetMs) }}<template v-if="item.turn != null"> · 第 {{ item.turn }} 轮</template></small>
            <p v-if="item.detail">{{ item.detail }}</p>
          </div>
        </li>
      </ol>
      <p v-else class="ts-live-trace-empty">等待 Harness 事件…</p>
    </div>
    <footer>仅展示安全运行摘要，参数值、提示词和模型思考正文已隐藏。</footer>
  </section>
</template>

<script setup>
import { nextTick, ref, watch } from 'vue'

const props = defineProps({
  trace: { type: Array, default: () => [] },
  pending: { type: Boolean, default: false },
})
const expanded = ref(true)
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
  if (!props.pending) return
  expanded.value = true
  keepLatestVisible()
})
watch(() => props.pending, (value, previous) => {
  if (!value && !previous) return
  expanded.value = true
  keepLatestVisible()
})

function formatOffset(value) {
  const milliseconds = Number(value) || 0
  return milliseconds < 1000 ? milliseconds + ' ms' : (milliseconds / 1000).toFixed(1) + ' 秒'
}
</script>

<style scoped>
.ts-live-trace {
  margin: 10px 0 12px;
  overflow: hidden;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 12px;
  background: var(--tianshu-bg-muted);
}
.ts-live-trace-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--tianshu-border-subtle);
}
.ts-live-trace-head div { display: grid; gap: 2px; min-width: 0; }
.ts-live-trace-actions { display: flex !important; align-items: center; gap: 8px; }
.ts-live-trace-head small,
.ts-live-trace-state,
.ts-live-trace footer,
.ts-live-trace-list small,
.ts-live-trace-list p,
.ts-live-trace-empty { color: var(--tianshu-text-tertiary); font-size: 12px; }
.ts-live-trace-state { color: var(--el-color-warning); white-space: nowrap; }
.ts-live-trace-state.is-done { color: var(--el-color-success); }
.ts-live-trace-toggle {
  padding: 3px 8px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  color: var(--tianshu-text-secondary);
  background: var(--tianshu-bg-surface);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}
.ts-live-trace-toggle:hover { color: var(--tianshu-primary-text); border-color: var(--tianshu-primary); }
.ts-live-trace-body { min-height: 0; }
.ts-live-trace-list {
  display: grid;
  gap: 0;
  max-height: 250px;
  margin: 0;
  padding: 6px 12px;
  overflow: auto;
  list-style: none;
}
.ts-live-trace-list li {
  display: grid;
  grid-template-columns: 10px minmax(0, 1fr);
  gap: 8px;
  padding: 7px 0;
}
.ts-live-trace-list li > div { min-width: 0; }
.ts-live-trace-list strong { display: block; overflow-wrap: anywhere; font-size: 13px; font-weight: 600; }
.ts-live-trace-list small { display: block; margin-top: 2px; }
.ts-live-trace-list p { margin: 3px 0 0; overflow-wrap: anywhere; }
.ts-live-trace-dot { width: 8px; height: 8px; margin-top: 5px; border-radius: 50%; background: var(--tianshu-text-tertiary); }
.ts-live-trace-dot.is-running { background: var(--el-color-warning); }
.ts-live-trace-dot.is-success { background: var(--el-color-success); }
.ts-live-trace-dot.is-error { background: var(--el-color-danger); }
.ts-live-trace-empty { margin: 0; padding: 14px 12px; }
.ts-live-trace footer { padding: 8px 12px 10px; border-top: 1px solid var(--tianshu-border-subtle); }
</style>
