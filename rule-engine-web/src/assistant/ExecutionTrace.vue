<template>
  <Teleport to="body">
    <dialog ref="dialog" class="ts-trace-dialog" aria-label="DeepSeek Harness 执行轨迹" @cancel.prevent="close">
      <header>
        <div>
          <h2>DeepSeek Harness 执行轨迹</h2>
          <small v-if="message">{{ message.model }} · {{ trace.length }} 个事件</small>
        </div>
        <button type="button" aria-label="关闭执行轨迹" @click="close"><app-icon name="Close" /></button>
      </header>
      <nav class="ts-trace-tabs" role="tablist" aria-label="轨迹视图">
        <button
          v-for="item in tabs"
          :key="item.key"
          type="button"
          role="tab"
          :aria-selected="tab === item.key"
          @click="tab = item.key"
        >{{ item.label }}</button>
      </nav>
      <section v-if="tab === 'summary'" class="ts-trace-summary">
        <div class="ts-trace-cards">
          <div><strong>{{ trace.length }}</strong><span>事件</span></div>
          <div><strong>{{ turns }}</strong><span>轮次</span></div>
          <div><strong>{{ calls }}</strong><span>工具调用</span></div>
          <div><strong>{{ duration }}</strong><span>总耗时</span></div>
        </div>
        <p v-if="hasNetwork">本轮轨迹包含联网检索事件。页面来源和请求结果仍受服务端授权范围限制。</p>
        <p v-else>轨迹只展示运行元数据，不包含完整提示词、工具参数值或模型思考正文。</p>
        <div class="ts-trace-summary-list">
          <div v-for="row in summaryRows" :key="row.label">
            <span>{{ row.label }}</span><strong>{{ row.value }}</strong>
          </div>
        </div>
      </section>
      <section v-else-if="tab === 'preview'" class="ts-trace-preview">
        <aside aria-label="执行事件列表">
          <button
            v-for="(item, index) in trace"
            :key="item.id || index"
            type="button"
            :class="{ active: selected === index }"
            @click="selected = index"
          >
            <span class="ts-trace-dot" :class="'is-' + item.status" aria-hidden="true"></span>
            <span class="ts-trace-row-copy">
              <strong>{{ item.label }}</strong>
              <small>{{ formatOffset(item.offsetMs) }}<template v-if="item.turn != null"> · 第 {{ item.turn }} 轮</template></small>
            </span>
          </button>
          <p v-if="!trace.length">本轮没有可展示的轨迹事件。</p>
        </aside>
        <article v-if="active">
          <div class="ts-trace-detail-head">
            <strong>{{ active.label }}</strong>
            <span :class="'is-' + active.status">{{ statusLabel(active.status) }}</span>
          </div>
          <dl>
            <div><dt>事件类型</dt><dd>{{ active.type }}</dd></div>
            <div v-if="active.turn != null"><dt>轮次</dt><dd>{{ active.turn }}</dd></div>
            <div v-if="active.step != null"><dt>步骤</dt><dd>{{ active.step }}</dd></div>
            <div><dt>相对时间</dt><dd>{{ formatOffset(active.offsetMs) }}</dd></div>
            <div v-if="active.detail"><dt>说明</dt><dd>{{ active.detail }}</dd></div>
          </dl>
          <div v-if="active.usage" class="ts-trace-usage">
            <span v-if="active.usage.inputTokens != null">输入 {{ active.usage.inputTokens }}</span>
            <span v-if="active.usage.outputTokens != null">输出 {{ active.usage.outputTokens }}</span>
            <span v-if="active.usage.reasoningTokens != null">推理 {{ active.usage.reasoningTokens }}</span>
            <span v-if="active.usage.totalTokens != null">合计 {{ active.usage.totalTokens }}</span>
          </div>
        </article>
      </section>
      <pre v-else class="ts-trace-raw">{{ raw }}</pre>
      <footer>
        <span>已隐藏敏感参数和正文内容</span>
        <button type="button" @click="close">关闭</button>
      </footer>
    </dialog>
  </Teleport>
</template>

<script setup>
import { computed, nextTick, ref } from 'vue'

const dialog = ref()
const message = ref(null)
const tab = ref('summary')
const selected = ref(0)
const tabs = [
  { key: 'summary', label: '概览' },
  { key: 'preview', label: '轨迹' },
  { key: 'raw', label: 'Raw' },
]
const trace = computed(() => Array.isArray(message.value?.trace) ? message.value.trace : [])
const active = computed(() => trace.value[selected.value] || trace.value[0])
const turns = computed(() => new Set(trace.value.map((item) => item.turn).filter((value) => value != null)).size)
const calls = computed(() => trace.value.filter((item) => item.type === 'tool/call').length)
const duration = computed(() => {
  const last = trace.value.at(-1)?.offsetMs || 0
  return last < 1000 ? last + ' ms' : (last / 1000).toFixed(1) + ' 秒'
})
const hasNetwork = computed(() => trace.value.some((item) => item.type === 'web/deepseek-search-llm-request'))
const summaryRows = computed(() => [
  { label: '开始', value: trace.value.length ? new Date(trace.value[0].time).toLocaleTimeString('zh-CN') : '—' },
  { label: '结束', value: trace.value.length ? new Date(trace.value.at(-1).time).toLocaleTimeString('zh-CN') : '—' },
  { label: '失败事件', value: trace.value.filter((item) => item.status === 'error').length },
])
const raw = computed(() => JSON.stringify(trace.value, null, 2))
function formatOffset(value) {
  const milliseconds = Number(value) || 0
  return milliseconds < 1000 ? milliseconds + ' ms' : (milliseconds / 1000).toFixed(1) + ' 秒'
}
function statusLabel(value) {
  return ({ info: '记录', running: '进行中', success: '完成', error: '异常' })[value] || '记录'
}
function close() {
  dialog.value?.close()
  message.value = null
}
async function open(value) {
  message.value = value
  tab.value = 'summary'
  selected.value = 0
  await nextTick()
  if (!dialog.value?.open) dialog.value?.showModal()
}
defineExpose({ open, close })
</script>

<style scoped>
dialog.ts-trace-dialog {
  position: fixed;
  inset: 0;
  flex-direction: column;
  width: min(980px, 94vw);
  height: min(720px, 88dvh);
  max-width: 96vw;
  max-height: 92dvh;
  min-width: min(340px, 92vw);
  min-height: min(380px, 78dvh);
  margin: auto;
  padding: 0;
  overflow: hidden;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 16px;
  background: var(--tianshu-bg-surface);
  color: var(--tianshu-text-primary);
  box-shadow: var(--tianshu-shadow-large);
  font: inherit;
}
dialog.ts-trace-dialog[open] { display: flex; resize: both; }
dialog.ts-trace-dialog::backdrop { background: var(--tianshu-mask); }
dialog.ts-trace-dialog header,
dialog.ts-trace-dialog footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex: none;
  gap: 12px;
  padding: 16px 22px;
}
dialog.ts-trace-dialog header { border-bottom: 1px solid var(--tianshu-border-subtle); }
dialog.ts-trace-dialog footer {
  border-top: 1px solid var(--tianshu-border-subtle);
  color: var(--tianshu-text-tertiary);
  font-size: 12px;
}
dialog.ts-trace-dialog h2 { margin: 0; font-size: 18px; font-weight: 600; }
dialog.ts-trace-dialog small { color: var(--tianshu-text-tertiary); }
dialog.ts-trace-dialog button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  border: 1px solid var(--tianshu-border);
  border-radius: 8px;
  padding: 7px 11px;
  color: inherit;
  background: var(--tianshu-bg-surface);
  font: inherit;
  cursor: pointer;
}
dialog.ts-trace-dialog header button { width: 32px; height: 32px; padding: 0; border-color: transparent; }
dialog.ts-trace-dialog button:hover,
dialog.ts-trace-dialog button[aria-selected='true'],
dialog.ts-trace-dialog button.active { color: var(--tianshu-primary-text); background: var(--tianshu-primary-soft-bg); }
.ts-trace-tabs { display: flex; gap: 4px; flex: none; margin: 16px 22px 0; padding: 4px; border-radius: 10px; background: var(--tianshu-bg-muted); }
.ts-trace-tabs button { flex: 0 0 auto; min-width: 82px; border-color: transparent; background: transparent; }
.ts-trace-tabs button[aria-selected='true'] { color: var(--tianshu-primary-text); background: var(--tianshu-bg-surface); box-shadow: var(--tianshu-shadow-small); }
.ts-trace-summary { flex: 1; min-height: 0; overflow: auto; margin: 14px 22px; }
.ts-trace-cards { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.ts-trace-cards div { display: grid; gap: 3px; padding: 14px; border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; background: var(--tianshu-bg-muted); }
.ts-trace-cards strong { font-size: 21px; }
.ts-trace-cards span, .ts-trace-summary p { color: var(--tianshu-text-tertiary); font-size: 13px; }
.ts-trace-summary p { margin: 16px 2px; line-height: 1.7; }
.ts-trace-summary-list { border-top: 1px solid var(--tianshu-border-subtle); }
.ts-trace-summary-list div { display: flex; justify-content: space-between; gap: 12px; padding: 12px 2px; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-trace-preview { display: grid; grid-template-columns: minmax(260px, 38%) 1fr; flex: 1; min-height: 0; margin: 14px 22px; border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; overflow: hidden; }
.ts-trace-preview aside { min-width: 0; overflow: auto; padding: 8px; background: var(--tianshu-bg-muted); }
.ts-trace-preview aside button { display: flex; justify-content: flex-start; width: 100%; border-color: transparent; text-align: left; }
.ts-trace-row-copy { display: grid; min-width: 0; gap: 2px; }
.ts-trace-row-copy strong { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ts-trace-row-copy small { color: var(--tianshu-text-tertiary); font-size: 12px; }
.ts-trace-dot { width: 8px; height: 8px; flex: none; margin-top: 7px; border-radius: 50%; background: var(--tianshu-text-tertiary); }
.ts-trace-dot.is-running { background: var(--el-color-warning); }
.ts-trace-dot.is-success { background: var(--el-color-success); }
.ts-trace-dot.is-error { background: var(--el-color-danger); }
.ts-trace-preview article { min-width: 0; overflow: auto; padding: 18px; }
.ts-trace-detail-head { display: flex; justify-content: space-between; gap: 12px; margin-bottom: 16px; }
.ts-trace-detail-head span.is-success { color: var(--el-color-success); }
.ts-trace-detail-head span.is-error { color: var(--el-color-danger); }
.ts-trace-preview dl { margin: 0; }
.ts-trace-preview dl div { display: grid; grid-template-columns: 86px 1fr; gap: 12px; padding: 10px 0; border-bottom: 1px solid var(--tianshu-border-subtle); }
.ts-trace-preview dt { color: var(--tianshu-text-tertiary); }
.ts-trace-preview dd { min-width: 0; margin: 0; overflow-wrap: anywhere; }
.ts-trace-usage { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 16px; color: var(--tianshu-text-secondary); font-size: 12px; }
.ts-trace-usage span { padding: 4px 8px; border-radius: 999px; background: var(--tianshu-bg-muted); }
.ts-trace-raw { flex: 1; min-height: 0; margin: 14px 22px; padding: 14px; overflow: auto; border: 1px solid var(--tianshu-border-subtle); border-radius: 10px; background: var(--tianshu-bg-muted); font: 12px/1.6 var(--tianshu-font-mono, monospace); white-space: pre-wrap; overflow-wrap: anywhere; }
@media (max-width: 640px) {
  dialog.ts-trace-dialog header, dialog.ts-trace-dialog footer { padding-inline: 12px; }
  .ts-trace-tabs, .ts-trace-summary, .ts-trace-preview, .ts-trace-raw { margin-inline: 12px; }
  .ts-trace-cards { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .ts-trace-preview { grid-template-columns: 1fr; }
  .ts-trace-preview aside { max-height: 230px; }
}
</style>
