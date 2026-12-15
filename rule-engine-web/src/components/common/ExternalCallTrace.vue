<template>
  <section class="external-call-trace" :class="{ 'is-compact': compact }" :aria-label="title">
    <div class="external-call-trace-header">
      <div>
        <div class="external-call-trace-title">{{ title }}</div>
        <div v-if="subtitle" class="external-call-trace-subtitle">{{ subtitle }}</div>
      </div>
      <button
        v-if="collapsible && hasSteps"
        type="button"
        class="external-call-trace-toggle"
        :aria-expanded="String(open)"
        @click="open = !open"
      >
        {{ open ? '收起' : '展开' }}
      </button>
    </div>

    <div v-if="!hasSteps" class="external-call-trace-empty" role="status">
      {{ emptyText }}
    </div>
    <div v-else-if="open" class="external-call-trace-steps">
      <nav v-if="isExternal && normalizedSteps.length > 1" class="external-stages" aria-label="定位调用阶段">
        <template v-for="(step,index) in normalizedSteps" :key="step.key">
          <span v-if="index" aria-hidden="true">→</span>
          <button type="button" :aria-pressed="selectedStep === index" :title="statusLabel(step.status)"
            @click="locateStep(index)">
            <b>{{ index + 1 }}</b> {{ step.label || step.type || '过程步骤' }}
            <em v-if="step.status === 'FAILED'">失败</em>
          </button>
        </template>
      </nav>
      <article
        v-for="(step, index) in normalizedSteps"
        :key="step.key"
        ref="articles" tabindex="-1"
        class="external-call-trace-step" :class="{ 'is-current': selectedStep === index }"
      >
        <span class="external-call-trace-index">{{ index + 1 }}</span>
        <div class="external-call-trace-main">
          <div class="external-call-trace-step-header">
            <div class="external-call-trace-step-title">
              <span>{{ step.label || step.type || '过程步骤' }}</span>
              <code v-if="step.type && step.label">{{ step.type }}</code>
            </div>
            <span class="external-call-trace-status" :class="statusClass(step.status)" :title="executionStatusHint(step.status)">
              {{ statusLabel(step.status) }}
            </span>
          </div>
          <div v-if="step.refId != null && step.refType" class="external-target">
            <content-reference mode="trace" :value="{ refType: step.refType, refId: step.refId, code: step.refCode || step.varCode || step.targetPath, label: step.refLabel || step.varLabel, valueType: step.valueType, version: step.version }" wrap />
            <strong v-if="inlineValue(step)">= {{ step.value === '' ? '""' : displayValue(step.value) }}</strong>
          </div>
          <dl v-if="stepMeta(step).length" class="external-call-trace-meta">
            <template v-for="field in stepMeta(step)" :key="field.key">
              <dt>{{ field.label }}</dt>
              <dd>{{ displayValue(field.value) }}</dd>
            </template>
          </dl>
          <div v-if="step.fields.length" class="external-call-trace-values">
            <div v-for="field in step.fields" :key="field.key" class="external-call-trace-value">
              <div class="external-call-trace-value-label">{{ field.label }}</div>
              <details v-if="field.text.length > 360" class="external-call-trace-value-details">
                <summary>查看报文（{{ field.text.length }} 字符）</summary>
                <preview-code-editor :label="field.label" :value="field.text" :language="field.language || 'plaintext'" />
              </details>
              <preview-code-editor v-else-if="field.language" :label="field.label" :value="field.text" :language="field.language" />
              <span v-else class="trace-scalar">{{ field.text }}</span>
            </div>
          </div>
          <external-call-trace v-if="nestedSteps(step).length" :steps="nestedSteps(step)" title="步骤内调用过程" compact />
        </div>
      </article>
    </div>
  </section>
</template>

<script>
import ContentReference from './ContentReference.vue'
import PreviewCodeEditor from './PreviewCodeEditor.vue'
import { executionStatusLabel, executionStatusHint } from '@/utils/executionStatus'
import { selectTraceSteps } from '@/utils/externalCallTrace'
import { maskExternal } from '@/utils/externalPreview'

const VALUE_FIELDS = [
  ['input', '输入'],
  ['output', '输出'],
  ['value', '赋值'],
]

const META_FIELDS = [
  ['attempt', '尝试'],
  ['attemptNo', '尝试'],
  ['taskId', '任务 ID'],
  ['attemptId', '尝试 ID'],
  ['durationMs', '耗时（ms）'],
  ['outcome', '结果码'],
  ['generation', '工作进程代际'],
  ['refType', '引用类型'],
  ['refId', '引用 ID'],
  ['targetPath', '写入路径'],
  ['resultPath', '取值路径'],
]

export default {
  components: { ContentReference, PreviewCodeEditor },
  name: 'ExternalCallTrace',
  props: {
    steps: { type: Array, default: () => [] },
    title: { type: String, default: '外数调用链' },
    subtitle: { type: String, default: '' },
    emptyText: {
      type: String,
      default: '历史记录未保存外数阶段链，仅保留本次调用的摘要。',
    },
    collapsible: { type: Boolean, default: true },
    initialOpen: { type: Boolean, default: true },
    compact: { type: Boolean, default: false },
  },
  data() {
    return { open: this.initialOpen, selectedStep: null }
  },
  watch: {
    steps() { this.selectedStep = null },
  },
  computed: {
    isExternal() {
      return this.steps?.some(step => /^(API_|EXTERNAL_|WORKFLOW_|REQUEST_|RESPONSE_|HTTP_|AUTH|CACHE_RESULT|FILE_INPUT)/.test(step?.type))
    },
    normalizedSteps() {
      return (Array.isArray(this.steps) ? this.steps : [])
        .filter(step => step && typeof step === 'object')
        .map((step, index) => ({
          ...step,
          fields: this.stepValues(step),
          key: `${step.traceId || step.callId || 'step'}-${index}`,
        }))
    },
    hasSteps() {
      return this.normalizedSteps.length > 0
    },
  },
  methods: {
    locateStep(index) {
      this.selectedStep = index
      const target = this.$refs.articles?.[index]
      target?.focus?.({ preventScroll: true })
      target?.scrollIntoView?.({ block: 'nearest' })
    },
    nestedSteps(step) { return selectTraceSteps(step.output?.externalCall?.traceSteps, step.children, step.output?.traceSteps) },
    hasOwn(step, key) {
      return Object.prototype.hasOwnProperty.call(step, key) && step[key] !== undefined
    },
    stepMeta(step) {
      const seen = new Set()
      return META_FIELDS.filter(([key]) => {
        const normalizedKey = key === 'attemptNo' ? 'attempt' : key
        if (!this.hasOwn(step, key) || seen.has(normalizedKey)) return false
        seen.add(normalizedKey)
        return true
      }).map(([key, label]) => ({ key: label, label, value: step[key] }))
    },
    inlineValue(step) {
      return this.isExternal && step.refId != null && step.refType && this.hasOwn(step, 'value')
        && !this.isLong(step.value) && !this.codeLanguage(this.displayValue(step.value))
    },
    stepValues(step) {
      const inlineValue = this.inlineValue(step)
      return VALUE_FIELDS
        .filter(([key]) => this.hasOwn(step, key) && !(key === 'value' && inlineValue))
        .map(([key, label]) => {
          const text = this.displayValue(this.isExternal ? maskExternal(step[key]) : step[key])
          return { key, label, text, language: this.codeLanguage(text) }
        })
    },
    codeLanguage(text) {
      if (/^\s*[[{]/.test(text)) return 'json'
      return text.includes('\n') ? 'plaintext' : ''
    },
    displayValue(value) {
      if (value === null) return 'null'
      if (value === undefined) return '-'
      if (typeof value === 'string') return value
      try {
        return JSON.stringify(value, null, 2)
      } catch (error) {
        return String(value)
      }
    },
    isLong(value) {
      return this.displayValue(value).length > 360
    },
    statusLabel(status) {
      return executionStatusLabel(status, '处理中')
    },
    executionStatusHint,
    statusClass(status) {
      return `is-${String(status || 'running').toLowerCase()}`
    },
  },
}
</script>

<style scoped>
.external-call-trace {
  display: grid;
  gap: 8px;
  margin-top: 12px;
  padding: 12px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 6px;
  background: var(--tianshu-bg-muted);
}
.external-call-trace-header,
.external-call-trace-step-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.external-call-trace-title { color: var(--tianshu-text-primary); font-weight: 700; }
.external-call-trace-subtitle,
.external-call-trace-empty { color: var(--tianshu-text-tertiary); font-size: 12px; }
.external-call-trace-toggle {
  border: 0;
  background: transparent;
  color: var(--el-color-primary);
  cursor: pointer;
  font-size: 12px;
}
.external-call-trace-steps { display: grid; gap: 6px; min-width: 0; }
.external-stages, .external-target { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; min-width: 0; font-size: 12px; }
.external-stages { margin: 4px 0 8px; color: var(--tianshu-text-tertiary); }
.external-stages button { display: inline-flex; align-items: center; gap: 6px; padding: 5px 8px; max-width: 100%; color: var(--tianshu-text-primary); overflow-wrap: anywhere; background: var(--tianshu-bg-surface); border: 1px solid var(--tianshu-border); border-radius: 4px; cursor: pointer; font: inherit; }
.external-stages b { color: var(--tianshu-primary-text); }
.external-stages em { color: var(--tianshu-danger-text); font-style: normal; }
.external-stages button:is(:hover,[aria-pressed=true]), .is-current > .external-call-trace-main { border-color: var(--el-color-primary); }
.external-target { margin-top: 6px; overflow-wrap: anywhere; }
.external-target strong { white-space: pre-wrap; }
.external-call-trace-step {
  display: grid;
  grid-template-columns: 24px minmax(0, 1fr);
  gap: 8px;
  align-items: start;
}
.external-call-trace-index {
  display: inline-flex;
  width: 24px;
  height: 24px;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-size: 11px;
  font-weight: 700;
}
.external-call-trace-main {
  min-width: 0;
  padding: 8px 10px;
  border: 1px solid var(--tianshu-border-subtle);
  border-radius: 5px;
  background: var(--tianshu-bg-surface);
}
.external-call-trace-step-title { color: var(--tianshu-text-primary); font-size: 13px; line-height: 1.6; font-weight: 700; overflow-wrap: anywhere; }
.external-call-trace-step-title code { margin-left: 5px; color: var(--tianshu-text-tertiary); font-weight: 400; }
.external-call-trace-status { color: var(--el-color-primary); font-size: 11px; font-weight: 600; }
.external-call-trace-status.is-failed { color: var(--el-color-danger); }
.external-call-trace-status.is-throttled { color: var(--tianshu-warning-text); }
.external-call-trace-status.is-skipped { color: var(--tianshu-text-tertiary); }
.external-call-trace-meta { display: flex; flex-wrap: wrap; gap: 3px 10px; margin: 6px 0 0; font-size: 11px; }
.external-call-trace-meta dt { color: var(--tianshu-text-tertiary); }
.external-call-trace-meta dd { margin: 0; color: var(--tianshu-text-secondary); overflow-wrap: anywhere; }
.external-call-trace-values { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin-top: 7px; }
.external-call-trace-value { min-width: 0; }
.external-call-trace-value-label { margin-bottom: 4px; color: var(--tianshu-text-tertiary); font-size: 12px; }
.external-call-trace-value:only-child { grid-column: 1 / -1; }
.trace-scalar { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; line-height: 1.5; }
.external-call-trace-value-details summary { cursor: pointer; color: var(--el-color-primary); font-size: 11px; }
.external-call-trace-value-details .preview-code-editor { margin-top: 4px; }
@media (max-width: 760px) { .external-call-trace-values { grid-template-columns: 1fr; } }
</style>
