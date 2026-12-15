<template>
  <div class="external-section" :class="{ comparing, compact: !comparing && compact }">
    <div v-if="sectionNote" class="section-note">{{ sectionNote }}</div>
    <div v-if="comparing && !standaloneScript" class="entry entry-header">
      <span>配置项</span>
      <strong v-for="pane in panes" :key="pane.side">{{ pane.label }}</strong>
    </div>
    <template v-for="(row,index) in blocks" :key="row.key">
      <div v-if="row.context && row.context !== blocks[index - 1]?.context" class="branch-head">
        <span>{{ row.context }}</span>
      </div>
      <div v-if="row.schedules" class="timeline-preview" :class="{ entry: comparing }">
        <div v-if="comparing" class="entry-title">退避策略</div>
        <div v-for="pane in panes" :key="pane.side" class="cell" :class="pane.side">
          <small v-if="comparing" class="narrow-label">{{ pane.label }}</small>
          <external-backoff v-if="row.schedules[pane.side]" :plan="row.schedules[pane.side]" />
          <span v-else class="absent">此版本未配置</span>
        </div>
      </div>
      <div v-else-if="row.fields" class="mapping-table">
        <table :aria-label="row.output ? '输出字段' : '请求字段'">
          <thead>
            <tr>
              <th v-if="!row.output">位置</th><th>{{ row.output ? '输出字段' : '请求字段' }}</th>
              <th>取值来源</th><th v-if="!row.output">必填</th><th v-if="row.options">其他设置</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="field in row.fields" :key="field.key">
              <td v-if="!row.output" data-label="位置">{{ locations[field.value.location] || field.value.location || '—' }}</td>
              <td :data-label="row.output ? '输出字段' : '请求字段'"><code>{{ field.value.path }}</code></td>
              <td data-label="取值来源"><external-value :value="field.value.value" /></td>
              <td v-if="!row.output" data-label="必填">{{ field.value.required == null ? '—' : externalText('required', field.value.required) }}</td>
              <td v-if="row.options" data-label="其他设置">
                <div v-for="option in field.settings" :key="option.key">{{ option.label }} {{ option.text }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <details v-else-if="row.sample" class="sample">
        <summary>{{ row.label }}</summary>
        <external-value :field="row.right.field" :value="row.right.value" :label="row.label" />
      </details>
      <div v-else class="entry" :class="{ scripting: row.script }" :data-change="row.status">
        <div v-if="!standaloneScript" class="entry-title">
          <span>{{ row.label }}</span>
          <el-tag v-if="comparing && row.status !== 'same'" :type="tones[row.status]" size="small">{{ badges[row.status] }}</el-tag>
        </div>
        <script-diff v-if="row.script && comparing && row.left && row.right" use-editor
          :before="{ script: row.left.value || '' }" :after="{ script: row.right.value || '' }"
          :left-catalog="editors[row.left.stage]" :right-catalog="editors[row.right.stage]"
          :left-label="panes[0].label" :right-label="panes[1].label" />
        <json-version-diff v-else-if="row.compareJson" class="field-diff" :original="row.left.value" :modified="row.right.value"
          height="auto" :show-header="false" />
        <template v-else>
          <div v-for="pane in panes" :key="pane.side" class="cell" :class="[pane.side, { absent: !row[pane.side] }]">
            <small v-if="comparing" class="narrow-label">{{ pane.label }}</small>
            <span v-if="!row[pane.side]">此版本未配置</span>
            <div v-else-if="row[pane.side].kind === 'billing'" class="billing-mode">
              <strong>{{ billingModes[row[pane.side].value][0] }}</strong>
              <span>{{ billingModes[row[pane.side].value][1] }}</span>
            </div>
            <template v-else-if="row[pane.side].field === 'authMode' && row[pane.side].value === 'INHERIT'">
              <span v-if="row[pane.side].path[0] === 'steps'">沿用接口鉴权</span>
              <button v-else class="reveal-auth" type="button" @click="$emit('reveal-auth', pane.side)">继承数据源 · 查看配置</button>
            </template>
            <template v-else-if="row[pane.side].kind === 'cacheKey'">
              <span v-if="row[pane.side].value.mode === 'all'" class="cache-default">全部请求参数（默认）</span>
              <span v-else-if="row[pane.side].value.mode === 'invalid'" class="cache-error">
                缓存键配置异常<span v-if="row[pane.side].value.position">，第 {{ row[pane.side].value.position }} 个字段缺少路径</span>
              </span>
              <span v-else class="cache-key" title="按配置顺序组合。任一字段缺失或为空时，跳过响应缓存。">
                <span class="cache-label">请求字段</span>
                <template v-for="(path, i) in row.cachePaths[pane.side]" :key="i">
                  <span v-if="i" class="cache-join">+</span>
                  <component :is="path.tag" class="cache-key-path">{{ path.text }}</component>
                </template>
              </span>
            </template>
            <template v-else-if="row[pane.side].kind === 'mapping'">
              <div class="mapping">
                <external-value :value="row[pane.side].value.value" />
                <template v-if="row.left && row.right && row.left.label !== row.right.label">
                  <span class="arrow">→</span><code>{{ row[pane.side].value.path }}</code>
                </template>
              </div>
              <div v-if="row[pane.side].meta.length" class="field-options">
                <span v-for="option in row[pane.side].meta" :key="option.key">{{ option.label }} {{ option.text }}</span>
              </div>
            </template>
            <version-business-node v-else-if="row[pane.side].kind === 'legacy'" :node="row[pane.side].value" bare />
            <external-condition v-else-if="row[pane.side].kind === 'condition'" :condition="row[pane.side].value" />
            <preview-code-editor v-else-if="row[pane.side].kind === 'script'" :label="row.label" language="ql"
              :fit-content="standaloneScript" :value="row[pane.side].value"
              :references="editors[row[pane.side].stage]?.references" :functions="editors[row[pane.side].stage]?.functions" />
            <external-value v-else :field="row[pane.side].field" :value="row[pane.side].value" :label="row.label" />
          </div>
        </template>
      </div>
    </template>
  </div>
</template>
<script setup>
import { computed } from 'vue'
import { billingModes, compareExternalRows, externalText } from '@/utils/externalPreview'
import { alignPreviewTokens } from '@/utils/previewDiff'
import { resourceFieldLabel } from '@/utils/resourceVersionPreview'
import { externalApiScriptEditors as editors } from '@/utils/externalApiScriptEditors'
import PreviewCodeEditor from '@/components/common/PreviewCodeEditor.vue'
import JsonVersionDiff from '@/components/common/JsonVersionDiff.vue'
import VersionBusinessNode from '@/components/common/VersionBusinessNode.vue'
import ScriptDiff from '@/components/rule/preview/ScriptDiff.vue'
import ExternalCondition from './ExternalCondition.vue'
import ExternalBackoff from './ExternalBackoff.vue'
import ExternalValue from './ExternalValue.vue'

const props = defineProps({ section: Object, panes: Array, comparing: Boolean, changesOnly: Boolean })
defineEmits(['reveal-auth'])
const locations = { JSON: '请求体 · JSON', HEADER: '请求头', QUERY: 'Query 参数', BODY: '请求体', FORM: '表单', FORM_DATA: '表单文件', COOKIE: 'Cookie', PATH: '路径' }
const badges = { changed: '修改', added: '新增', removed: '删除' }
const tones = { changed: 'warning', added: 'success', removed: 'danger' }
const sectionNote = computed(() => {
  if (props.comparing && props.section.left && props.section.right && props.section.left.note !== props.section.right.note) return ''
  return (props.section.right || props.section.left)?.note
})
const compact = computed(() => ['connection', 'authentication', 'capacity', 'retry', 'cache', 'billing'].includes(props.section.key)
  && rows.value.every(row => !row.context && !row.script && ['value', 'cacheKey'].includes(row.right?.kind)))
const standaloneScript = computed(() => rows.value.length === 1 && rows.value[0].script && !rows.value[0].context)

function cacheKeyPaths(row) {
  const tokens = side => (side?.value.paths || []).map(text => ({ text, tag: 'code' }))
  const left = tokens(row.left)
  const right = tokens(row.right)
  if (props.comparing && row.status !== 'same') {
    for (const { before, after, changed } of alignPreviewTokens(left, right)) {
      if (!changed) continue
      if (before) before.tag = 'del'
      if (after) after.tag = 'ins'
    }
  }
  return { left, right }
}

function enrich(item) {
  if (item?.kind !== 'mapping') return item
  const names = { required: '必填', overridable: '允许覆盖', validationRuleIds: '校验规则', nullPolicy: '空值', defaultValue: '默认值' }
  const meta = Object.entries(item.value)
    .filter(([key, value]) => !['id','path','value','location'].includes(key) && !(Array.isArray(value) && !value.length))
    .map(([key, value]) => ({ key, label: names[key] || resourceFieldLabel(key), text: externalText(key, value) }))
  return { ...item, meta }
}
const jsonBlock = item => item?.kind === 'value' && item.value != null && typeof item.value === 'object' && !item.value.kind
const rows = computed(() => compareExternalRows(props.section.left?.externalRows, props.section.right?.externalRows)
  .filter(row => !props.changesOnly || row.status !== 'same' || (row.right || row.left).kind === 'billing')
  .map(row => {
    const item = row.right || row.left
    const moved = row.left && row.right && row.left.label !== row.right.label
    return { ...row, left: enrich(row.left), right: enrich(row.right), context: item.context,
      sample: !props.comparing && ['sample','responseSample','requestSample','samples','testSampleParams'].includes(item.field),
      compareJson: props.comparing && row.status === 'changed' && jsonBlock(row.left) && jsonBlock(row.right),
      cachePaths: item.kind === 'cacheKey' ? cacheKeyPaths(row) : undefined,
      label: moved ? row.left.label + ' → ' + row.right.label : item.label, script: item.kind === 'script' }
  }))
// 同一分支内的连续映射合并成字段表，保留执行顺序与分支边界。
const blocks = computed(() => {
  const result = []
  const seen = new Set()
  for (const row of rows.value) {
    const timing = (row.right || row.left).backoff
    if (timing && !seen.has(timing.id)) {
      seen.add(timing.id)
      const schedules = {}
      for (const { side } of props.panes) {
        schedules[side] = props.section[side]?.externalRows.find(item => item.backoff?.id === timing.id)?.backoff.plan
      }
      result.push({ key: 'backoff:' + timing.id, schedules, context: row.context })
    }
    if (props.comparing) {
      result.push(row)
      continue
    }
    if (timing) continue
    const field = row.right
    if (field.kind !== 'mapping') {
      result.push(row)
      continue
    }
    const output = field.field === 'outputFields'
    let block = result.at(-1)
    if (!block?.fields || block.context !== row.context || block.output !== output) {
      block = { key: row.key, fields: [], context: row.context, output, options: false }
      result.push(block)
    }
    const settings = field.meta.filter(item => output || item.key !== 'required')
    if (settings.length) block.options = true
    block.fields.push({ ...field, settings })
  }
  return result
})
</script>
<style scoped>
.external-section { color: var(--tianshu-text-primary); border: 1px solid var(--tianshu-border-subtle); border-radius: 5px; font-size: 13px; line-height: 1.6; }
.section-note { padding: 8px 12px; font-size: 12px; color: var(--tianshu-text-secondary); border-bottom: 1px solid var(--tianshu-border-subtle); }
.billing-mode { display: flex; flex-wrap: wrap; align-items: baseline; gap: 4px 12px; }
.billing-mode strong { color: var(--tianshu-primary-text); }
.billing-mode span { color: var(--tianshu-text-secondary); }
.entry { display: grid; grid-template-columns: minmax(150px, 22%) minmax(0,1fr); }
.entry + .entry, .branch-head:not(:first-child), .mapping-table:not(:first-child), .mapping-table + .entry, .sample:not(:first-child) { border-top: 1px solid var(--tianshu-border-subtle); }
.timeline-preview:not(.entry) { grid-column: 1 / -1; background: var(--tianshu-bg-soft); padding: 10px 12px; }
.timeline-preview:not(.entry) .cell { border-inline-start: 0; }
.timeline-preview:not(:first-child), .timeline-preview + .entry { border-top: 1px solid var(--tianshu-border-subtle); }
.mapping-table table { border-spacing: 0; width: 100%; table-layout: fixed; text-align: left; }
.mapping-table th, .mapping-table td { padding: 9px 12px; overflow-wrap: anywhere; vertical-align: middle; }
.mapping-table td { border-top: 1px solid var(--tianshu-border-subtle); }
.mapping-table th { font-weight: 500; color: var(--tianshu-text-secondary); background: var(--tianshu-bg-soft); }
.mapping-table th:first-child { width: 24%; }
.mapping-table th:nth-child(2):not(:last-child) { width: 24%; }
.mapping-table th:nth-child(4) { width: 10%; }
.mapping-table th:nth-child(5) { width: 18%; }
.mapping-table:has(th:nth-child(4)) th:first-child { width: 16%; }
.mapping-table code { color: var(--tianshu-text-primary); }
.sample { padding: 8px 12px; }
.sample summary { cursor: pointer; color: var(--tianshu-primary-text); }
.sample[open] summary { margin-bottom: 8px; }
@container version-preview (max-width: 680px) {
  .mapping-table :is(table,tbody,tr) { display: block; }
  .mapping-table thead { display: none; }
  .mapping-table tr { padding: 6px 0; }
  .mapping-table tr + tr { border-top: 1px solid var(--tianshu-border-subtle); }
  .mapping-table td { display: grid; grid-template-columns: 68px minmax(0,1fr); gap: 8px; padding: 4px 10px; border-top: 0; }
  .mapping-table td::before { content: attr(data-label); color: var(--tianshu-text-secondary); }
}
.entry-header, .entry-title { background: var(--tianshu-bg-soft); color: var(--tianshu-text-secondary); }
.entry > * { padding: 9px 12px; min-width: 0; overflow-wrap: anywhere; }
.entry-title, .mapping, .field-options { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 10px; }
.entry-title { justify-content: space-between; }
.cell, .entry-header strong { border-inline-start: 1px solid var(--tianshu-border-subtle); }
.cell { white-space: pre-wrap; }
.comparing .entry { grid-template-columns: minmax(160px, 22%) repeat(2,minmax(0,1fr)); }
.comparing :is([data-change=removed], [data-change=changed]) .left { background: var(--tianshu-danger-bg); box-shadow: inset 3px 0 var(--tianshu-danger-border); }
.comparing :is([data-change=added], [data-change=changed]) .right { background: var(--tianshu-success-bg); box-shadow: inset 3px 0 var(--tianshu-success-border); }
.reveal-auth { background: none; border: none; padding: 0; font: inherit; cursor: pointer; }
.reveal-auth, .arrow, .branch-head { color: var(--tianshu-primary-text); }
.branch-head { background: var(--tianshu-primary-soft-bg); font-weight: 600; padding: 8px 12px; overflow-wrap: anywhere; }
.absent, .field-options, .narrow-label { color: var(--tianshu-text-tertiary); font-size: 12px; }
.field-options { margin-top: 4px; }
.cache-key { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 4px 6px; max-width: 100%; vertical-align: middle; }
.cache-label, .cache-join { color: var(--tianshu-text-tertiary); }
.cache-key-path { padding: 0 6px; max-width: 100%; font: inherit; border-radius: 4px; overflow-wrap: anywhere; background: var(--tianshu-primary-soft-bg); color: var(--tianshu-primary-text); }
del.cache-key-path { color: var(--tianshu-danger-text); background: var(--tianshu-danger-border); }
ins.cache-key-path { color: var(--tianshu-success-text); background: var(--tianshu-success-border); text-underline-offset: 3px; }
.cache-error { color: var(--tianshu-warning-text); }
.narrow-label { display: none; }
.entry.scripting { display: block; }
.field-diff { grid-column: 2 / -1; min-width: 0; }
@container version-preview (min-width: 920px) {
  .compact { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); }
  .compact .entry { grid-template-columns: minmax(150px, 34%) minmax(0,1fr); }
  .compact .cell { align-content: center; }
  .compact .entry:nth-child(2):not(.timeline-preview + .entry) { border-top: none; }
  .compact .entry:nth-child(even of .entry) { border-inline-start: 1px solid var(--tianshu-border-subtle); }
  .compact .entry:last-child:nth-child(odd of .entry) { grid-column: 1 / -1; grid-template-columns: minmax(150px,17%) minmax(0,1fr); }
}
@container version-preview (max-width: 740px) {
  .entry, .comparing .entry { grid-template-columns: minmax(0,1fr); }
  .comparing .entry-header { display: none; }
  .field-diff { grid-column: 1 / -1; }
  .narrow-label { display: block; margin-bottom: 6px; }
  .cell { border-inline-start: 0; }
}
</style>
