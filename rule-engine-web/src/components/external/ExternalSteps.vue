<template>
  <div class="workflow">
    <external-section v-if="base" :section="base" :panes="panes" :comparing="comparing" :changes-only="changesOnly" />
    <nav v-if="steps.length" aria-label="切换调用步骤" class="step-selector">
      <button v-for="(step,index) in steps" :key="step.id" type="button" :title="step.name"
        :aria-pressed="active === step.id" @click="selected = step.id">
        <span v-if="index" class="step-arrow" aria-hidden="true">→</span>
        <b>{{ step.order }}</b>
        <span class="step-name">{{ step.name }}</span>
        <small v-if="step.changes">{{ step.changes }} 项变化</small>
      </button>
      <button v-if="steps.length > 1" type="button" :aria-pressed="active === null" @click="selected = null">全部步骤</button>
    </nav>
    <template v-for="step in steps" :key="step.id">
      <article v-if="active === null || active === step.id" class="workflow-step" :data-step="step.id">
        <header>
          <strong>步骤 {{ step.order }} · {{ step.name }}</strong>
          <code>steps.{{ step.id }}</code>
          <el-tag v-if="step.callback" size="small">等待回调</el-tag>
          <el-tag v-else-if="step.poll" size="small">轮询</el-tag>
          <el-tag v-if="!comparing && panes[0].api.billingStep != null && String(panes[0].api.billingStep) === step.id" size="small" type="warning">计费步骤</el-tag>
        </header>
        <external-section v-if="comparing" :section="step" :panes="panes" comparing :changes-only="changesOnly" />
        <external-step-detail v-else :rows="step.right.externalRows" :pane="panes[0]" />
      </article>
    </template>
  </div>
</template>
<script setup>
import { computed, ref, watch } from 'vue'
import ExternalSection from './ExternalSection.vue'
import ExternalStepDetail from './ExternalStepDetail.vue'
import { compareExternalRows } from '@/utils/externalPreview'

const props = defineProps({ section: Object, panes: Array, comparing: Boolean, changesOnly: Boolean })
const selected = ref()
watch(() => [props.section, props.changesOnly], () => { selected.value = undefined })

// 步骤 ID 只在本份接口配置内配对。未绑定步骤的异步预算、回调等配置独立展示。
const parts = computed(() => {
  const groups = new Map()
  for (const side of ['right','left']) {
    for (const row of props.section[side]?.externalRows || []) {
      const id = row.path[0] === 'steps' ? row.path[1] : null
      if (!groups.has(id)) groups.set(id, { id, key: 'steps' })
      const group = groups.get(id)
      group[side] ??= { externalRows: [] }
      const entries = group[side].externalRows
      if (props.comparing && id != null) {
        const prefix = entries.length ? group[side].title : row.context
        group[side].title = prefix
        entries.push({ ...row, context: row.context === prefix ? '' : row.context.slice(prefix.length + 3) })
      } else entries.push(row)
    }
  }
  const result = []
  for (const group of groups.values()) {
    const changes = props.comparing ? compareExternalRows(group.left?.externalRows, group.right?.externalRows)
      .filter(field => field.status !== 'same').length : 0
    if (props.changesOnly && !changes) continue
    const rows = (group.right || group.left).externalRows
    const field = key => rows.find(item => item.path.length === 3 && item.field === key)?.value
    result.push({ ...group, changes, order: field('sortOrder'), name: field('name') || group.id,
      callback: field('type') === 'CALLBACK', poll: rows.some(item => item.path[2] === 'poll') })
  }
  return result
})
const base = computed(() => parts.value.find(group => group.id == null))
const steps = computed(() => parts.value.filter(group => group.id != null))
const active = computed(() => selected.value === undefined ? steps.value[0]?.id : selected.value)
</script>
<style scoped>
.workflow { min-width: 0; font-size: 13px; line-height: 1.6; }
header { display: flex; align-items: center; gap: 8px 12px; flex-wrap: wrap; color: var(--tianshu-text-secondary); }
.step-selector {
  --step-gap: 28px;
  display: grid;
  grid-template-columns: repeat(auto-fill, min(100%, 184px));
  gap: 8px var(--step-gap);
  padding: 6px 0 12px;
  color: var(--tianshu-text-secondary);
  overflow: clip;
}
.step-selector button {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 0;
  gap: 6px;
  padding: 6px 10px;
  white-space: nowrap;
  background: var(--tianshu-bg-surface);
  color: inherit;
  font: inherit;
  border: 1px solid var(--tianshu-border);
  border-radius: 5px;
  cursor: pointer;
}
.step-selector button:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: -2px; }
/* 箭头只占用列间距，换行时行首的箭头由容器裁掉。 */
.step-arrow { position: absolute; inset-inline-end: calc(100% + 1px); width: var(--step-gap); color: var(--tianshu-text-secondary); pointer-events: none; }
.step-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.step-selector b, .step-selector small { flex: none; }
.step-selector b { min-width: 20px; padding: 0 3px; border-radius: 50%; background: var(--tianshu-bg-muted); }
@container version-preview (max-width: 395px) {
  .step-selector { grid-template-columns: repeat(auto-fill, minmax(min(100%, 150px), 1fr)); }
}
.step-selector button:hover, .step-selector [aria-pressed=true] { color: var(--tianshu-primary-text); border-color: var(--el-color-primary); background: var(--tianshu-primary-soft-bg); }
.step-selector [aria-pressed=true] b { background: var(--tianshu-button-primary-bg); color: var(--tianshu-button-primary-text); }
.workflow-step { border: 1px solid var(--tianshu-border-subtle); border-radius: 6px; min-width: 0; overflow-wrap: anywhere; }
.workflow-step + .workflow-step { margin-top: 16px; }
header { padding: 10px 12px; background: var(--tianshu-bg-soft); border-bottom: 1px solid var(--tianshu-border-subtle); }
header { font-size: 14px; }
header strong { color: var(--tianshu-text-primary); }
</style>
